package li.mof.kamigura.download

import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.mof.kamigura.CreatePersonalToCDto
import li.mof.kamigura.KavitaApi
import li.mof.kamigura.KavitaSession
import li.mof.kamigura.PersonalToCDto
import li.mof.kamigura.ProgressDto
import li.mof.kamigura.MarkChapterReadDto
import li.mof.kamigura.MarkVolumesReadDto
import li.mof.kamigura.reader.ReaderLocalProgress
import li.mof.kamigura.reader.ReaderProgressTarget
import li.mof.kamigura.reader.ReaderProgressWriter
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.HttpException
import retrofit2.Response

class OfflineNovelBookmarksStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val session = KavitaSession("https://books.example/Library", "Alice")
    private val key get() = canonicalAccountKey(session)
    private fun file(): File = File(temporary.newFolder(), "bookmarks.json")
    private fun dto(page: Int = 2, part: String = "anchor", title: String = "Title") =
        CreatePersonalToCDto(4, 3, 2, 1, page, title, part)

    private class Server {
        val items = mutableListOf<PersonalToCDto>()
        var requests = 0
        var creates = 0
        var deletes = 0
        var nextId = 1
        var beforeCreate: suspend () -> Unit = {}
        var afterCreate: suspend () -> Unit = {}
        var beforeList: suspend () -> Unit = {}
        var beforeDelete: suspend () -> Unit = {}
        var rejectTitleCollision = false
        private val unexpected = Proxy.newProxyInstance(KavitaApi::class.java.classLoader, arrayOf(KavitaApi::class.java)) {
            _, method, _ -> error("Unexpected API ${method.name}")
        } as KavitaApi
        val api = object : KavitaApi by unexpected {
            override suspend fun personalTableOfContents(chapterId: Int): List<PersonalToCDto> {
                requests++; beforeList(); return items.filter { it.chapterId == chapterId }
            }
            override suspend fun createPersonalToC(body: CreatePersonalToCDto) {
                requests++; creates++; beforeCreate()
                if (rejectTitleCollision && items.any { it.title == body.title }) throw HttpException(Response.error<Unit>(400, "conflict".toResponseBody()))
                items += PersonalToCDto(nextId++, body.chapterId, body.pageNumber, body.title, body.bookScrollId)
                afterCreate()
            }
            override suspend fun deletePersonalToC(chapterId: Int, pageNum: Int, title: String) {
                requests++; deletes++; beforeDelete()
                if (!items.removeAll { it.chapterId == chapterId && it.pageNumber == pageNum && it.title == title }) {
                    throw HttpException(Response.error<Unit>(404, "missing".toResponseBody()))
                }
            }
        }
    }

    @Test fun queuedCreateDeleteIsLocalDurableAndHasNegativeId() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file)
        val item = store.create(session, dto())
        assertTrue(item.id < 0)
        assertEquals(item, OfflineNovelBookmarksStore(file).list(session, 4).single())
        store.delete(session, item)
        assertTrue(OfflineNovelBookmarksStore(file).list(session, 4).isEmpty())
    }
    @Test fun unverifiedPageMappingPerformsNoNetworkRequests() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        store.create(session, dto())
        store.syncChapter(session, server.api, 4, false)
        store.syncPendingForAccount(session, server.api)
        assertEquals(0, server.requests)
        assertTrue(store.list(session, 4).single().id < 0)
    }
    @Test fun syncIsIdempotentAcrossStoreInstances() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        store.create(session, dto())
        store.syncChapter(session, server.api, 4, true)
        OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true)
        assertEquals(1, server.creates)
        assertTrue(store.list(session, 4).single().id > 0)
    }
    @Test fun failedUncertainCreateIsReconciledAgainstFreshServerList() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        server.afterCreate = { throw IOException("Response lost after commit") }
        store.create(session, dto())
        store.syncChapter(session, server.api, 4, true)
        server.afterCreate = {}
        OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true)
        assertEquals(1, server.creates); assertEquals(1, store.list(session, 4).size)
        assertTrue(store.list(session, 4).single().id > 0)
    }
    @Test fun localMutationsDoNotWaitForNetworkAndNewCreatesSurviveSettlement() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        store.create(session, dto())
        server.beforeCreate = { entered.complete(Unit); release.await() }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        entered.await()
        val second = withTimeout(2000) { store.create(session, dto(3, "other", "Other")) }
        assertTrue(withTimeout(2000) { store.list(session, 4) }.any { it.id == second.id })
        release.complete(Unit); sync.join()
        assertEquals(2, store.list(session, 4).size)
        assertTrue(store.list(session, 4).any { it.id == second.id })
    }
    @Test fun inFlightDeleteMasksAndCompensatesRemoteCreateImmediately() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        val local = store.create(session, dto())
        val committed = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        server.afterCreate = { committed.complete(Unit); release.await() }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        committed.await()
        withTimeout(2000) { store.delete(session, local) }
        assertTrue(store.list(session, 4).isEmpty())
        release.complete(Unit); sync.join()
        assertTrue(server.items.isEmpty()); assertTrue(store.list(session, 4).isEmpty())
        assertEquals(1, server.deletes)
    }
    @Test fun cancelRequestedSurvivesCrashAfterServerCommitAndBeforeSettlement() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        val local = store.create(session, dto())
        val committed = CompletableDeferred<Unit>()
        server.afterCreate = { committed.complete(Unit); CompletableDeferred<Unit>().await() }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        committed.await(); store.delete(session, local); sync.cancelAndJoin()
        assertTrue(OfflineNovelBookmarksStore(file).list(session, 4).isEmpty())
        server.afterCreate = {}
        OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true)
        assertEquals(1, server.creates); assertTrue(server.items.isEmpty())
        assertTrue(store.list(session, 4).isEmpty())
    }
    @Test fun persistedInFlightIsRetriedAfterCrashWithoutDuplicateCreate() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        store.create(session, dto())
        val entered = CompletableDeferred<Unit>()
        server.beforeCreate = { entered.complete(Unit); CompletableDeferred<Unit>().await() }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        entered.await(); sync.cancelAndJoin()
        server.beforeCreate = {}
        OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true)
        assertEquals(1, server.items.size)
        assertTrue(store.list(session, 4).single().id > 0)
    }
    @Test fun compensatingDeleteFailureStaysDurableAndMaskedUntilNextSync() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        val local = store.create(session, dto())
        val committed = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        server.afterCreate = { committed.complete(Unit); release.await() }
        server.beforeDelete = { throw IOException("offline") }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        committed.await(); store.delete(session, local); release.complete(Unit); sync.join()
        assertEquals(1, server.items.size)
        assertTrue(OfflineNovelBookmarksStore(file).list(session, 4).isEmpty())
        server.afterCreate = {}; server.beforeDelete = {}
        OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true)
        assertTrue(server.items.isEmpty()); assertTrue(store.list(session, 4).isEmpty())
    }
    @Test fun cancelRequestedNeverCreatesAndUncertainAbsenceKeepsMask() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        val local = store.create(session, dto())
        val entered = CompletableDeferred<Unit>()
        server.beforeCreate = { entered.complete(Unit); CompletableDeferred<Unit>().await() }
        val sync = launch { store.syncChapter(session, server.api, 4, true) }
        entered.await(); store.delete(session, local); sync.cancelAndJoin()
        server.beforeCreate = {}; server.beforeList = { throw IOException("No certainty") }
        store.syncChapter(session, server.api, 4, true)
        assertTrue(store.list(session, 4).isEmpty()); assertTrue(file.readText().contains("CancelRequested"))
        server.beforeList = {}
        store.syncChapter(session, server.api, 4, true)
        assertFalse(file.readText().contains("CancelRequested")); assertTrue(server.items.isEmpty())
    }
    @Test fun delete404IsIdempotentAndDoesNotReappearAfterFailedRefresh() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        store.create(session, dto()); store.syncChapter(session, server.api, 4, true)
        val item = store.list(session, 4).single(); store.delete(session, item)
        server.items.clear(); server.beforeList = { throw IOException("offline refresh") }
        store.syncChapter(session, server.api, 4, true)
        assertTrue(store.list(session, 4).isEmpty())
    }
    @Test fun existingServerLocationSkipsCreateEvenWithDifferentTitle() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        server.items += PersonalToCDto(9, 4, 2, "Server title", "anchor")
        store.create(session, dto()); store.syncChapter(session, server.api, 4, true)
        assertEquals(0, server.creates); assertEquals(9, store.list(session, 4).single().id)
    }
    @Test fun titleConflictOnlyDisambiguatesDifferentAnchorsAndSurvivesRetry() = runBlocking {
        val store = OfflineNovelBookmarksStore(file()); val server = Server()
        server.rejectTitleCollision = true
        server.items += PersonalToCDto(9, 4, 1, "Title", "different")
        store.create(session, dto()); store.syncChapter(session, server.api, 4, true)
        assertEquals(2, server.items.size)
        assertTrue(server.items.any { it.title.startsWith("Title [") })
        store.syncChapter(session, server.api, 4, true)
        assertEquals(2, server.creates)
    }
    @Test fun perChapterSyncMutexSerializesDifferentInstances() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        store.create(session, dto())
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        server.beforeCreate = { entered.complete(Unit); release.await() }
        val first = launch { store.syncChapter(session, server.api, 4, true) }
        entered.await()
        val second = launch { OfflineNovelBookmarksStore(file).syncChapter(session, server.api, 4, true) }
        release.complete(Unit); first.join(); second.join()
        assertEquals(1, server.creates); assertEquals(1, server.items.size)
    }
    @Test fun accountsAndChapterQueuesNeverCrossAndClearIsScoped() = runBlocking {
        val file = file(); val store = OfflineNovelBookmarksStore(file); val server = Server()
        val other = session.copy(username = "Bob")
        store.create(session, dto()); store.create(other, dto())
        store.syncPendingForAccount(session, server.api, setOf(4))
        assertTrue(store.list(session, 4).single().id > 0)
        assertTrue(store.list(other, 4).single().id < 0)
        store.clear(key, 4)
        assertTrue(store.list(session, 4).isEmpty()); assertEquals(1, store.list(other, 4).size)
        try { store.list("", 4); fail("Legacy account must be quarantined") } catch (_: IllegalArgumentException) { }
    }
    @Test fun corruptJournalIsNotSilentlyAdoptedOrOverwritten() = runBlocking {
        val file = file().also { it.writeText("not json") }; val store = OfflineNovelBookmarksStore(file)
        try { store.create(session, dto()); fail() } catch (_: kotlinx.serialization.SerializationException) { }
        assertEquals("not json", file.readText())
    }
    @Test fun progressAckRequiresMatchingRevisionAndIndependentEndpointSuccess() {
        val record = OfflineIssueRecord("key", 4, 1, 2, 3, "Series", "Chapter", 0, "",
            localPage = 2, localBookScrollId = "new", localProgressRevision = 8,
            progressPending = true, markReadPending = true, markUnreadPending = true)
        assertTrue(record.acknowledgeProgress(true, 7, false, false).progressPending)
        assertTrue(record.acknowledgeProgress(false, 8, true, false).progressPending)
        assertTrue(record.acknowledgeProgress(true, null, false, false).progressPending)
        val readOnly = record.acknowledgeProgress(false, 8, true, false)
        assertFalse(readOnly.markReadPending); assertTrue(readOnly.markUnreadPending)
        val progressOnly = record.acknowledgeProgress(true, 8, false, false)
        assertFalse(progressOnly.progressPending); assertTrue(progressOnly.markReadPending)
        val unreadOnly = record.acknowledgeProgress(false, 8, false, true)
        assertFalse(unreadOnly.markUnreadPending); assertTrue(unreadOnly.markReadPending)
    }
    @Test fun readerRemoteGateKeepsAllEndpointWritesLocalOnly() = runBlocking {
        var localWrites = 0; var remoteWrites = 0
        val unused = Proxy.newProxyInstance(KavitaApi::class.java.classLoader, arrayOf(KavitaApi::class.java)) { _, _, _ ->
            remoteWrites++; error("No remote calls allowed")
        } as KavitaApi
        val local = object : ReaderLocalProgress {
            override suspend fun record(session: KavitaSession, progress: ProgressDto, markRead: Boolean) { localWrites++ }
            override suspend fun reset(session: KavitaSession, chapterId: Int) { localWrites++ }
            override suspend fun synced(session: KavitaSession, progress: ProgressDto, markedRead: Boolean, markedUnread: Boolean) { error("No ACK allowed") }
        }
        val writer = ReaderProgressWriter(false, local, this, logFailure = { _, error -> throw error })
        val target = ReaderProgressTarget(key, ProgressDto(1, 2, 3, 4, 2, "anchor"), unused, session, allowRemoteSync = false)
        writer.recordLocal(target); writer.close(target)?.join(); writer.complete(target)?.join(); writer.reset(target)?.join()
        writer.syncPending(allowRemoteSync = false) { error("No queue sync allowed") }
        assertEquals(4, localWrites); assertEquals(0, remoteWrites)
    }
    @Test fun readerAcknowledgesMarkReadEvenWhenProgressEndpointFails() = runBlocking {
        val acks = mutableListOf<Pair<Boolean, Boolean>>()
        val server = Server()
        val api = object : KavitaApi by server.api {
            override suspend fun saveProgress(dto: ProgressDto) { throw IOException("progress failed") }
            override suspend fun markChapterRead(dto: MarkChapterReadDto) { }
            override suspend fun markChaptersUnread(dto: MarkVolumesReadDto) { }
        }
        val local = object : ReaderLocalProgress {
            override suspend fun record(session: KavitaSession, progress: ProgressDto, markRead: Boolean) { }
            override suspend fun recordRevision(session: KavitaSession, progress: ProgressDto, markRead: Boolean): Long = 42
            override suspend fun reset(session: KavitaSession, chapterId: Int) { }
            override suspend fun synced(session: KavitaSession, progress: ProgressDto, markedRead: Boolean, markedUnread: Boolean) { error("Use revision ACK") }
            override suspend fun synced(session: KavitaSession, progress: ProgressDto, progressSynced: Boolean, persistedRevision: Long?, markedRead: Boolean, markedUnread: Boolean) {
                assertEquals(42L, persistedRevision); acks += progressSynced to markedRead
            }
        }
        val writer = ReaderProgressWriter(false, local, this, logFailure = { _, _ -> })
        writer.complete(ReaderProgressTarget(key, ProgressDto(1, 2, 3, 4, 2), api, session))?.join()
        assertEquals(listOf(false to true), acks)
    }
}
