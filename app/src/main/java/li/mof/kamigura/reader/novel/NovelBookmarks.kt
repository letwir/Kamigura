package li.mof.kamigura.reader.novel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import li.mof.kamigura.CreatePersonalToCDto
import li.mof.kamigura.KavitaApi
import li.mof.kamigura.KavitaSession
import li.mof.kamigura.PersonalToCDto
import li.mof.kamigura.download.OfflineNovelBookmarksStore
import retrofit2.HttpException

internal data class NovelBookmarkContext(val anchor: String, val title: String, val visible: Set<Int>)

internal data class NovelBookmarkState(
    val items: List<PersonalToCDto> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val message: String? = null,
    val error: String? = null
) {
    val busy get() = loading || saving
}

internal fun novelBookmarkSubtitle(item: PersonalToCDto): String =
    item.chapterTitle?.takeIf { it.isNotBlank() }?.let { "Chapter $it, Page ${item.pageNumber + 1}" }
        ?: "Page ${item.pageNumber + 1}"

internal fun novelBookmarkTitle(base: String, page: Int, items: List<PersonalToCDto>): String {
    val title = base.trim().ifEmpty { "Page ${page + 1}" }
    val existing = items.filter { it.pageNumber == page }.map { it.title }.toSet()
    if (title !in existing) return title
    var suffix = 2
    while ("$title ($suffix)" in existing) suffix++
    return "$title ($suffix)"
}

internal class NovelBookmarks(
    private val api: KavitaApi?,
    private val chapterId: Int,
    private val volumeId: Int,
    private val seriesId: Int,
    private val libraryId: Int,
    private val pages: Int,
    private val offlineStore: OfflineNovelBookmarksStore? = null,
    private val offlineSession: KavitaSession? = null,
    private val allowRemoteSync: Boolean = true,
    private val syncScope: CoroutineScope? = null
) {
    var state by mutableStateOf(NovelBookmarkState())
        private set

    private val useOfflineStore get() = offlineStore != null && offlineSession != null

    private suspend fun syncOfflineIfAllowed() {
        val store = offlineStore ?: return
        val session = offlineSession ?: return
        val remote = api ?: return
        if (!allowRemoteSync) return
        try {
            store.syncChapter(session, remote, chapterId, serverPageMapVerified = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Fall back to local offline journal when unreachable or remote sync fails.
        }
    }

    private suspend fun readItems(): List<PersonalToCDto> {
        val raw = if (useOfflineStore) {
            offlineStore!!.list(offlineSession!!, chapterId)
        } else {
            val remote = api ?: throw IllegalStateException("Bookmarks require a connection.")
            remote.personalTableOfContents(chapterId)
        }
        return raw.filter { it.chapterId == chapterId && it.pageNumber in 0 until pages }
    }

    private suspend fun syncAndRefreshOffline() {
        syncOfflineIfAllowed()
        try {
            state = state.copy(items = readItems(), loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep already-published local items if post-sync read fails.
        }
    }

    suspend fun refresh() {
        if (state.busy) return
        state = state.copy(loading = true, error = null, message = null)
        if (useOfflineStore) {
            try {
                state = state.copy(items = readItems(), loaded = true, loading = false)
            } catch (cancelled: CancellationException) {
                state = state.copy(loading = false)
                throw cancelled
            } catch (error: Exception) {
                state = state.copy(loading = false, loaded = false,
                    error = failure("load", error))
                return
            }
            syncAndRefreshOffline()
            return
        }
        try {
            state = state.copy(items = readItems(), loaded = true, loading = false)
        } catch (cancelled: CancellationException) {
            state = state.copy(loading = false)
            throw cancelled
        } catch (error: Exception) {
            state = state.copy(loading = false, loaded = false,
                error = failure("load", error))
        }
    }

    suspend fun toggle(page: Int, context: NovelBookmarkContext) {
        if (!state.loaded || state.busy || page !in 0 until pages) return
        val visible = state.items.filter { it.id in context.visible && it.pageNumber == page }
        mutate(if (visible.isEmpty()) "save" else "remove") {
            if (visible.isNotEmpty()) {
                for (item in visible) delete(item)
            } else {
                create(page, context)
            }
            if (visible.isEmpty()) "Page ${page + 1} bookmarked." else "Bookmarks removed from page ${page + 1}."
        }
    }

    suspend fun remove(item: PersonalToCDto) {
        if (!state.loaded || state.busy || item !in state.items) return
        mutate("remove") { delete(item); "Bookmark removed." }
    }

    private suspend fun delete(item: PersonalToCDto) {
        if (useOfflineStore) {
            offlineStore!!.delete(offlineSession!!, item)
            return
        }
        val remote = api ?: throw IllegalStateException("Bookmarks require a connection.")
        remote.deletePersonalToC(chapterId, item.pageNumber, item.title)
    }

    private suspend fun create(page: Int, context: NovelBookmarkContext) {
        var title = novelBookmarkTitle(context.title, page, state.items)
        if (useOfflineStore) {
            offlineStore!!.create(offlineSession!!, CreatePersonalToCDto(chapterId, volumeId, seriesId, libraryId,
                page, title, context.anchor))
            return
        }
        val remote = api ?: throw IllegalStateException("Bookmarks require a connection.")
        repeat(3) { attempt ->
            try {
                remote.createPersonalToC(CreatePersonalToCDto(chapterId, volumeId, seriesId, libraryId,
                    page, title, context.anchor))
                return
            } catch (error: HttpException) {
                // Retry only a confirmed duplicate, never an uncertain write or an unrelated 400.
                if (error.code() != 400 || attempt == 2) throw error
                val items = readItems()
                if (items.none { it.pageNumber == page && it.title == title }) throw error
                state = state.copy(items = items)
                title = novelBookmarkTitle(context.title, page, items)
            }
        }
    }

    private suspend fun mutate(action: String, operation: suspend () -> String) {
        state = state.copy(saving = true, error = null, message = null)
        if (useOfflineStore) {
            try {
                val message = operation()
                state = state.copy(items = readItems(), loaded = true, saving = false, message = message)
            } catch (cancelled: CancellationException) {
                state = state.copy(saving = false, loaded = false)
                throw cancelled
            } catch (error: Exception) {
                state = state.copy(saving = false, loaded = false, error = failure(action, error))
                return
            }
            val backgroundScope = syncScope
            if (backgroundScope != null) {
                backgroundScope.launch { syncAndRefreshOffline() }
            } else {
                syncAndRefreshOffline()
            }
            return
        }
        try {
            val message = operation()
            state = state.copy(message = message)
            state = state.copy(items = readItems(), loaded = true, saving = false)
        } catch (cancelled: CancellationException) {
            state = state.copy(saving = false, loaded = false)
            throw cancelled
        } catch (error: Exception) {
            state = state.copy(saving = false, loaded = false, error = failure(action, error))
        }
    }

    private fun failure(action: String, error: Exception): String {
        val reason = error.novelRequestFailureReason(explainDamagedContents = action == "save")
        return "Could not $action bookmarks. $reason Refresh to check status."
    }
}
