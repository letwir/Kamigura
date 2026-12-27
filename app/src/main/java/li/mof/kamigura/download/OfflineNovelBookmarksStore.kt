package li.mof.kamigura.download

import android.content.Context
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import li.mof.kamigura.CreatePersonalToCDto
import li.mof.kamigura.KavitaApi
import li.mof.kamigura.KavitaSession
import li.mof.kamigura.PersonalToCDto
import retrofit2.HttpException

@Serializable
enum class PendingBookmarkCreateState { Queued, InFlight, CancelRequested }
@Serializable
data class PendingBookmarkCreate(
    val opId: String,
    val localId: Int,
    val bookmark: CreatePersonalToCDto,
    val state: PendingBookmarkCreateState = PendingBookmarkCreateState.Queued
)
@Serializable
data class PendingBookmarkDelete(
    val opId: String,
    val pageNumber: Int,
    val title: String,
    val bookScrollId: String? = null
)
@Serializable
private data class BookmarkChapterState(
    val accountKey: String,
    val chapterId: Int,
    val cachedServerItems: List<PersonalToCDto> = emptyList(),
    val pendingCreates: List<PendingBookmarkCreate> = emptyList(),
    val pendingDeletes: List<PendingBookmarkDelete> = emptyList(),
    val nextLocalId: Int = -1
)

/** Durable journal. The store lock is never held across any API call, even compensating deletes. */
class OfflineNovelBookmarksStore(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "offline-novel-bookmarks-v2.json"))

    private class Locks {
        val storeMutex = Mutex()
        val syncMutexes = ConcurrentHashMap<Pair<String, Int>, Mutex>()
        val changes = MutableStateFlow(0L)
    }
    companion object { private val locksByFile = ConcurrentHashMap<String, Locks>() }
    private val locks = locksByFile.getOrPut(file.canonicalPath) { Locks() }
    private val storeMutex get() = locks.storeMutex
    private val json = Json { ignoreUnknownKeys = true }

    private fun requireAccount(accountKey: String) { require(accountKey.startsWith("v2:") && accountKey.length == 67) }
    private fun load(): List<BookmarkChapterState> = if (!file.exists()) emptyList()
        else json.decodeFromString(file.readText()) // Corrupt journals must not silently lose pending operations.
    private fun save(states: List<BookmarkChapterState>) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        try {
            java.io.FileOutputStream(temporary).use {
                it.write(json.encodeToString(states).toByteArray())
                it.fd.sync()
            }
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            locks.changes.value += 1
        } finally { temporary.delete() }
    }
    private suspend fun state(accountKey: String, chapterId: Int): BookmarkChapterState = withContext(Dispatchers.IO) {
        requireAccount(accountKey)
        storeMutex.withLock { load().firstOrNull { it.accountKey == accountKey && it.chapterId == chapterId }
            ?: BookmarkChapterState(accountKey, chapterId) }
    }
    private suspend fun <T> edit(accountKey: String, chapterId: Int,
                                 transform: (BookmarkChapterState) -> Pair<BookmarkChapterState, T>): T = withContext(Dispatchers.IO) {
        requireAccount(accountKey)
        storeMutex.withLock {
            val all = load()
            val current = all.firstOrNull { it.accountKey == accountKey && it.chapterId == chapterId }
                ?: BookmarkChapterState(accountKey, chapterId)
            val (next, result) = transform(current)
            save(all.filterNot { it.accountKey == accountKey && it.chapterId == chapterId } + next)
            result
        }
    }
    private fun project(state: BookmarkChapterState): List<PersonalToCDto> {
        val hidden = state.pendingDeletes.map { it.pageNumber to it.bookScrollId }.toSet() +
            state.pendingCreates.filter { it.state == PendingBookmarkCreateState.CancelRequested }
                .map { it.bookmark.pageNumber to it.bookmark.bookScrollId }
        return state.cachedServerItems.filterNot { (it.pageNumber to it.bookScrollId) in hidden } +
            state.pendingCreates.filter { it.state != PendingBookmarkCreateState.CancelRequested }.map {
                PersonalToCDto(it.localId, state.chapterId, it.bookmark.pageNumber, it.bookmark.title,
                    it.bookmark.bookScrollId, it.bookmark.selectedText)
            }
    }
    suspend fun list(accountKey: String, chapterId: Int): List<PersonalToCDto> = project(state(accountKey, chapterId))
    suspend fun list(session: KavitaSession, chapterId: Int) = list(canonicalAccountKey(session), chapterId)
    fun observe(accountKey: String, chapterId: Int): Flow<List<PersonalToCDto>> = locks.changes.map { list(accountKey, chapterId) }

    suspend fun create(session: KavitaSession, bookmark: CreatePersonalToCDto): PersonalToCDto =
        create(canonicalAccountKey(session), bookmark)
    suspend fun create(accountKey: String, bookmark: CreatePersonalToCDto): PersonalToCDto = edit(accountKey, bookmark.chapterId) { state ->
        check(state.nextLocalId > Int.MIN_VALUE) { "Local bookmark IDs exhausted" }
        val pending = PendingBookmarkCreate(UUID.randomUUID().toString(), state.nextLocalId, bookmark)
        state.copy(pendingCreates = state.pendingCreates + pending, nextLocalId = state.nextLocalId - 1) to
            PersonalToCDto(pending.localId, bookmark.chapterId, bookmark.pageNumber, bookmark.title, bookmark.bookScrollId, bookmark.selectedText)
    }
    suspend fun delete(session: KavitaSession, item: PersonalToCDto) = delete(canonicalAccountKey(session), item)
    suspend fun delete(accountKey: String, item: PersonalToCDto) = edit(accountKey, item.chapterId) { state ->
        val pending = state.pendingCreates.firstOrNull { it.localId == item.id }
        val next = if (pending != null) state.copy(pendingCreates = state.pendingCreates.mapNotNull {
            if (it.opId != pending.opId) it else when (it.state) {
                PendingBookmarkCreateState.Queued -> null
                else -> it.copy(state = PendingBookmarkCreateState.CancelRequested)
            }
        }) else if (item.id >= 0 && state.pendingDeletes.none {
            it.pageNumber == item.pageNumber && it.bookScrollId == item.bookScrollId && it.title == item.title
        }) state.copy(pendingDeletes = state.pendingDeletes + PendingBookmarkDelete(
            UUID.randomUUID().toString(), item.pageNumber, item.title, item.bookScrollId)) else state
        next to Unit
    }
    suspend fun clear(accountKey: String, chapterId: Int) = withContext(Dispatchers.IO) {
        requireAccount(accountKey)
        // Removing the download must also wait for an already-running settlement.
        locks.syncMutexes.getOrPut(accountKey to chapterId) { Mutex() }.withLock {
            storeMutex.withLock { save(load().filterNot { it.accountKey == accountKey && it.chapterId == chapterId }) }
        }
    }

    suspend fun syncPendingForAccount(session: KavitaSession, api: KavitaApi, verifiedChapterIds: Set<Int> = emptySet()) {
        val key = canonicalAccountKey(session)
        val chapterIds = withContext(Dispatchers.IO) {
            storeMutex.withLock { load().filter { it.accountKey == key && it.chapterId in verifiedChapterIds }.map { it.chapterId } }
        }
        chapterIds.forEach { syncChapter(session, api, it, serverPageMapVerified = true) }
    }

    suspend fun syncChapter(session: KavitaSession, api: KavitaApi, chapterId: Int, serverPageMapVerified: Boolean) {
        if (!serverPageMapVerified) return
        val key = canonicalAccountKey(session)
        locks.syncMutexes.getOrPut(key to chapterId) { Mutex() }.withLock {
            val snapshot = edit(key, chapterId) { current ->
                val next = current.copy(pendingCreates = current.pendingCreates.map {
                    if (it.state == PendingBookmarkCreateState.Queued) it.copy(state = PendingBookmarkCreateState.InFlight) else it
                })
                next to next
            }
            val ackedDeletes = HashSet<String>()
            var networkFailed = false
            suspend fun attempt(block: suspend () -> Unit): Boolean = try { block(); true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { networkFailed = true; false }
            suspend fun deleteRemote(item: PendingBookmarkDelete): Boolean = attempt {
                try { api.deletePersonalToC(chapterId, item.pageNumber, item.title) }
                catch (error: HttpException) { if (error.code() != 404) throw error }
            }
            for (item in snapshot.pendingDeletes) if (deleteRemote(item)) ackedDeletes += item.opId
            var server = emptyList<PersonalToCDto>()
            val fetched = attempt { server = api.personalTableOfContents(chapterId) }
            fun List<PersonalToCDto>.containsBookmark(item: PendingBookmarkCreate): Boolean = any {
                it.pageNumber == item.bookmark.pageNumber && it.bookScrollId == item.bookmark.bookScrollId
            }
            if (fetched) for (item in snapshot.pendingCreates) {
                // Read the latest cancellation before each request, without holding the store lock for HTTP.
                val latest = state(key, chapterId).pendingCreates.firstOrNull { it.opId == item.opId } ?: continue
                if (latest.state == PendingBookmarkCreateState.CancelRequested || server.containsBookmark(item)) continue
                attempt {
                    try { api.createPersonalToC(item.bookmark) }
                    catch (error: HttpException) {
                        if (error.code() != 400) throw error
                        server = api.personalTableOfContents(chapterId)
                        if (!server.containsBookmark(item)) {
                            if (server.none { it.title == item.bookmark.title && it.bookScrollId != item.bookmark.bookScrollId }) throw error
                            // Stable suffix makes crash retries deterministic, not another random title.
                            api.createPersonalToC(item.bookmark.copy(title = "${item.bookmark.title} [${item.opId.take(8)}]"))
                        }
                    }
                }
            }
            var fresh = emptyList<PersonalToCDto>()
            val freshFetched = attempt { fresh = api.personalTableOfContents(chapterId) }
            val followups = edit(key, chapterId) { current ->
                val deletes = current.pendingDeletes.filterNot { it.opId in ackedDeletes }.toMutableList()
                val snapIds = snapshot.pendingCreates.map { it.opId }.toSet()
                val followup = mutableListOf<PendingBookmarkDelete>()
                val creates = current.pendingCreates.mapNotNull { item ->
                    if (item.opId !in snapIds || !freshFetched) return@mapNotNull item
                    val matches = fresh.filter { it.pageNumber == item.bookmark.pageNumber && it.bookScrollId == item.bookmark.bookScrollId }
                    when {
                        matches.isNotEmpty() && item.state == PendingBookmarkCreateState.CancelRequested -> {
                            matches.forEach { remote ->
                                val deletion = PendingBookmarkDelete(UUID.randomUUID().toString(), remote.pageNumber, remote.title, remote.bookScrollId)
                                if (deletes.none { it.pageNumber == deletion.pageNumber && it.title == deletion.title && it.bookScrollId == deletion.bookScrollId }) {
                                    deletes += deletion
                                    followup += deletion
                                }
                            }
                            null
                        }
                        matches.isNotEmpty() -> null // Reconcile uncertain/failed creates too.
                        item.state == PendingBookmarkCreateState.CancelRequested && !networkFailed -> null
                        else -> item
                    }
                }
                val cached = if (freshFetched) fresh else current.cachedServerItems.filterNot { cached ->
                    snapshot.pendingDeletes.any { it.opId in ackedDeletes && it.pageNumber == cached.pageNumber &&
                        it.bookScrollId == cached.bookScrollId && it.title == cached.title }
                }
                current.copy(cachedServerItems = cached,
                    pendingCreates = creates, pendingDeletes = deletes) to followup.toList()
            }
            // Durable pendingDeletes already exist before sending these compensating requests.
            for (item in followups) if (deleteRemote(item)) edit(key, chapterId) { current ->
                current.copy(pendingDeletes = current.pendingDeletes.filterNot { it.opId == item.opId },
                    cachedServerItems = current.cachedServerItems.filterNot {
                        it.pageNumber == item.pageNumber && it.title == item.title && it.bookScrollId == item.bookScrollId
                    }) to Unit
            }
        }
    }
}
