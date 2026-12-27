package li.mof.kamigura.download

import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Xml
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import li.mof.kamigura.FileDimensionDto
import li.mof.kamigura.KamiguraLog
import li.mof.kamigura.KavitaApi
import li.mof.kamigura.KavitaSession
import li.mof.kamigura.MarkChapterReadDto
import li.mof.kamigura.MarkVolumesReadDto
import li.mof.kamigura.ProgressDto
import li.mof.kamigura.normalizeKavitaBaseUrl
import li.mof.kamigura.runCatchingCancellable

private val Context.offlineIssueDataStore by preferencesDataStore("offline_issues")

/** Path case is significant; username is case-insensitive and URL authority normalization belongs to HttpUrl. */
fun canonicalAccountKey(session: KavitaSession): String {
    fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val normalized = normalizeKavitaBaseUrl(session.baseUrl)
    val identity = if (session.username.isNotBlank()) "user:${session.username.trim().lowercase(java.util.Locale.ROOT)}" else "key:${sha256(session.apiKey)}"
    val url = normalized.toHttpUrlOrNull()
        ?: return "v2:" + sha256("raw:${normalized.length}:$normalized${identity.length}:$identity")
    val authority = "${url.scheme.lowercase()}://${url.username.lowercase()}@${url.host.lowercase()}:${url.port}${url.encodedPath}"
    return "v2:" + sha256("${authority.length}:$authority${identity.length}:$identity")
}

internal class UnsupportedOfflineFormatException(
    message: String,
    val reason: String? = null
) : Exception(message)

class InsufficientOfflineStorageException(message: String) : Exception(message)

@Serializable
enum class OfflineDownloadStatus {
    Queued,
    Downloading,
    Ready,
    Failed,
    Unsupported,
    Removed
}

@Serializable
data class OfflineIssueRecord(
    val serverKey: String,
    val chapterId: Int,
    val libraryId: Int,
    val seriesId: Int,
    val volumeId: Int,
    val seriesName: String,
    val issueName: String,
    val downloadId: Long,
    val archivePath: String,
    val expectedPageCount: Int = 0,
    val pageCount: Int = 0,
    val status: OfflineDownloadStatus = OfflineDownloadStatus.Queued,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val errorMessage: String? = null,
    val localPage: Int = 0,
    val progressPending: Boolean = false,
    val markReadPending: Boolean = false,
    val markUnreadPending: Boolean = false,
    val coverPath: String = "",
    // Null denotes a legacy record; empty means the chapter has no displayable label.
    val menuIssueLabel: String? = null,
    val isNovelEpub: Boolean = false,
    val localBookScrollId: String? = null,
    val localProgressRevision: Long = 0L,
    val serverPageMapVerified: Boolean = false,
    val accountKey: String = ""
) {
    val progressFraction: Float?
        get() = totalBytes.takeIf { it > 0 }?.let {
            downloadedBytes.toFloat().div(it.toFloat()).coerceIn(0f, 1f)
        }
}

data class OfflineChapter(
    val record: OfflineIssueRecord,
    val pages: List<OfflinePage>,
    val dimensions: Map<Int, FileDimensionDto>,
    val coverPageIndex: Int = 0,
    val novelBook: OfflineNovelBook? = null
)

fun OfflineIssueRecord.localCoverFile(): File? =
    coverPath.takeIf { it.isNotBlank() }
        ?.let(::File)
        ?.takeIf { it.isFile && it.length() > 0 }

internal fun OfflineIssueRecord.acknowledgeProgress(progressSynced: Boolean, persistedRevision: Long?,
                                                   markedRead: Boolean, markedUnread: Boolean): OfflineIssueRecord = copy(
    progressPending = if (progressSynced && persistedRevision != null && localProgressRevision == persistedRevision) false else progressPending,
    markReadPending = if (markedRead) false else markReadPending,
    markUnreadPending = if (markedUnread) false else markUnreadPending
)

private fun OfflineIssueRecord.matches(key: String, chapterId: Int): Boolean =
    accountKey.isNotEmpty() && accountKey == key && this.chapterId == chapterId

sealed interface OfflinePage {
    val index: Int

    data class ArchiveEntry(
        val archivePath: String,
        val entryName: String,
        override val index: Int
    ) : OfflinePage

    data class PdfPage(
        val pdfPath: String,
        override val index: Int,
        val width: Int,
        val height: Int
    ) : OfflinePage
}

suspend fun decodeOfflinePage(
    page: OfflinePage,
    targetWidth: Int,
    targetHeight: Int
): Bitmap? = withContext(Dispatchers.IO) {
    when (page) {
        is OfflinePage.ArchiveEntry -> decodeArchivePage(page, targetWidth, targetHeight)
        is OfflinePage.PdfPage -> renderPdfPage(page) { width, height ->
            val requestedScale = maxOf(
                targetWidth.coerceAtLeast(1).toFloat() / width,
                targetHeight.coerceAtLeast(1).toFloat() / height,
                1f
            ) * 2f
            minOf(requestedScale, 4096f / width, 4096f / height).coerceAtLeast(1f)
        }
    }
}

class OfflineIssueRepository(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val recordsKey = stringPreferencesKey("records")
    private val json = Json { ignoreUnknownKeys = true }
    private val bookmarks by lazy { OfflineNovelBookmarksStore(appContext) }
    fun novelBookmarksStore(): OfflineNovelBookmarksStore = bookmarks

    fun observe(session: KavitaSession, chapterId: Int): Flow<OfflineIssueRecord?> {
        val key = sessionKey(session)
        return appContext.offlineIssueDataStore.data.map { preferences ->
            decode(preferences[recordsKey]).firstOrNull {
                it.matches(key, chapterId)
            }
        }
    }

    fun observeDownloaded(session: KavitaSession): Flow<List<OfflineIssueRecord>> {
        val key = sessionKey(session)
        return appContext.offlineIssueDataStore.data.map { preferences ->
            decode(preferences[recordsKey])
                .filter { it.accountKey == key && it.status == OfflineDownloadStatus.Ready }
                .sortedWith(compareBy<OfflineIssueRecord> { it.seriesName.lowercase() }
                    .thenBy { it.volumeId }
                    .thenBy { it.chapterId })
        }
    }

    fun observeDownloadQueue(session: KavitaSession): Flow<List<OfflineIssueRecord>> {
        val key = sessionKey(session)
        return appContext.offlineIssueDataStore.data.map { preferences ->
            downloadQueueRecords(decode(preferences[recordsKey]).filter { it.accountKey == key }, key)
        }
    }

    suspend fun enqueue(
        session: KavitaSession,
        libraryId: Int,
        seriesId: Int,
        volumeId: Int,
        chapterId: Int,
        seriesName: String,
        issueName: String,
        expectedBytes: Long? = null,
        expectedPageCount: Int? = null,
        menuIssueLabel: String? = null
    ): OfflineIssueRecord = withContext(Dispatchers.IO) {
        val key = sessionKey(session)
        chapterLock(key, chapterId).withLock {
            val previous = current(key, chapterId)
            previous?.let { existing ->
                if (existing.status in setOf(
                        OfflineDownloadStatus.Queued,
                        OfflineDownloadStatus.Downloading,
                        OfflineDownloadStatus.Ready
                    )) return@withLock existing
                if (existing.downloadId > 0) manager.remove(existing.downloadId)
                removeFiles(existing)
            }

            val root = normalizeKavitaBaseUrl(session.baseUrl)
            val url = "$root/api/Download/chapter?chapterId=$chapterId"
            val safeName = "$seriesName - $issueName"
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .take(120)
                .ifBlank { "issue-$chapterId" }
            val archive = archiveFile(key, chapterId)
            archive.delete()
            OfflinePageIndex.delete(archive)
            coverFile(key, chapterId).delete()
            expectedBytes?.takeIf { it > 0 }?.let { bytes ->
                val available = StatFs(archive.parentFile?.absolutePath ?: appContext.filesDir.absolutePath)
                    .availableBytes
                if (!hasEnoughOfflineStorage(bytes, available)) {
                    throw InsufficientOfflineStorageException(
                        "Not enough storage: ${formatBytes(bytes)} download, " +
                            "${formatBytes(available)} available"
                    )
                }
            }

            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(safeName)
                .setDescription("Kamigura issue download")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(
                    appContext,
                    Environment.DIRECTORY_DOWNLOADS,
                    archive.name
                )
            when {
                session.apiKey.isNotBlank() -> request.addRequestHeader("x-api-key", session.apiKey)
                session.jwt.isNotBlank() -> request.addRequestHeader("Authorization", "Bearer ${session.jwt}")
            }

            val downloadId = manager.enqueue(request)
            val record = OfflineIssueRecord(
                serverKey = key,
                accountKey = key,
                chapterId = chapterId,
                libraryId = libraryId,
                seriesId = seriesId,
                volumeId = volumeId,
                seriesName = seriesName,
                issueName = issueName,
                downloadId = downloadId,
                archivePath = archive.absolutePath,
                expectedPageCount = expectedPageCount?.coerceAtLeast(0) ?: 0,
                localPage = previous?.localPage ?: 0,
                isNovelEpub = previous?.isNovelEpub ?: false,
                localBookScrollId = previous?.localBookScrollId,
                localProgressRevision = previous?.localProgressRevision ?: 0L,
                serverPageMapVerified = false,
                progressPending = previous?.progressPending ?: false,
                markReadPending = previous?.markReadPending ?: false,
                markUnreadPending = previous?.markUnreadPending ?: false,
                menuIssueLabel = menuIssueLabel ?: previous?.menuIssueLabel
            )
            put(record)
            record
        }
    }

    private data class DownloadSnapshot(
        val status: Int,
        val downloaded: Long,
        val total: Long,
        val reason: Int
    )

    suspend fun reconcile(session: KavitaSession, chapterId: Int): OfflineIssueRecord? =
        withContext(Dispatchers.IO) {
            val key = sessionKey(session)
            chapterLock(key, chapterId).withLock {
                val record = current(key, chapterId) ?: return@withLock null
                if (record.status == OfflineDownloadStatus.Ready) return@withLock record
                // Failed transfers may no longer exist in DownloadManager; keep the failure visible.
                if (record.status == OfflineDownloadStatus.Failed) return@withLock record
                if (record.status == OfflineDownloadStatus.Unsupported) return@withLock record
                if (record.status == OfflineDownloadStatus.Removed) return@withLock record

                val snapshot = manager.query(DownloadManager.Query().setFilterById(record.downloadId)).use { cursor ->
                    if (!cursor.moveToFirst()) {
                        null
                    } else {
                        val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            .coerceAtLeast(0)
                        val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                            .coerceAtLeast(0)
                        val reason = if (status == DownloadManager.STATUS_FAILED) {
                            cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        } else {
                            0
                        }
                        DownloadSnapshot(
                            status = status,
                            downloaded = downloaded,
                            total = total,
                            reason = reason
                        )
                    }
                }
                if (snapshot == null) {
                    removeUnlocked(key, chapterId)
                    return@withLock null
                }
                when (snapshot.status) {
                    DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED -> update(record.copy(
                        status = OfflineDownloadStatus.Queued,
                        downloadedBytes = snapshot.downloaded,
                        totalBytes = snapshot.total,
                        errorMessage = null
                    ))
                    DownloadManager.STATUS_RUNNING -> update(record.copy(
                        status = OfflineDownloadStatus.Downloading,
                        downloadedBytes = snapshot.downloaded,
                        totalBytes = snapshot.total,
                        errorMessage = null
                    ))
                    DownloadManager.STATUS_SUCCESSFUL -> prepareDownloadedFile(
                        record.copy(downloadedBytes = snapshot.downloaded, totalBytes = snapshot.total)
                    )
                    DownloadManager.STATUS_FAILED -> {
                        manager.remove(record.downloadId)
                        removeFiles(record)
                        update(record.copy(
                            status = OfflineDownloadStatus.Failed,
                            downloadedBytes = snapshot.downloaded,
                            totalBytes = snapshot.total,
                            errorMessage = downloadFailureMessage(snapshot.reason)
                        ))
                    }
                    else -> record
                }
            }
        }

    suspend fun localChapter(session: KavitaSession, chapterId: Int): OfflineChapter? =
        withContext(Dispatchers.IO) {
            val reconciled = reconcile(session, chapterId) ?: return@withContext null
            if (reconciled.status != OfflineDownloadStatus.Ready) return@withContext null
            val archive = File(reconciled.archivePath)
            val chapter = OfflinePageIndex.read(archive, reconciled) ?: runCatchingCancellable {
                val stamp = OfflineArchiveStamp.read(archive)
                val context = currentCoroutineContext()
                inspectOfflineFile(archive, reconciled) { context.ensureActive() }.also { savePageIndex(archive, stamp, it) }
            }
                .onFailure { KamiguraLog.w("Could not inspect local offline chapter $chapterId.", it) }
                .getOrNull()
            if (chapter == null || chapter.pages.isEmpty()) {
                mutateRecord(sessionKey(session), chapterId) { current ->
                    if (current.status != OfflineDownloadStatus.Ready) {
                        current
                    } else {
                        current.copy(
                            status = OfflineDownloadStatus.Failed,
                            errorMessage = "Offline file is missing or unsupported"
                        )
                    }
                }
                return@withContext null
            }
            chapter
        }

    /** Positive online evidence only; no reset-to-true default on reopen. */
    suspend fun verifyNovelPageMap(session: KavitaSession, chapterId: Int, serverPages: Int): Boolean {
        val chapter = localChapter(session, chapterId) ?: return false
        val book = chapter.novelBook ?: return false
        if (serverPages <= 0 || serverPages != book.spinePaths.size) return false
        mutateRecord(sessionKey(session), chapterId) { it.copy(serverPageMapVerified = true) }
        val verified = chapter.copy(record = chapter.record.copy(serverPageMapVerified = true),
            novelBook = book.copy(serverPageMapVerified = true))
        val archive = File(book.archivePath)
        savePageIndex(archive, OfflineArchiveStamp.read(archive), verified)
        return true
    }

    suspend fun ensureLocalCovers(session: KavitaSession) = withContext(Dispatchers.IO) {
        val key = sessionKey(session)
        records()
            .filter { it.accountKey == key && it.status == OfflineDownloadStatus.Ready }
            .forEach { record ->
                if (record.localCoverFile() != null) return@forEach
                runCatchingCancellable {
                    val archive = File(record.archivePath)
                    val context = currentCoroutineContext()
                    val chapter = inspectOfflineFile(archive, record) { context.ensureActive() }
                    createLocalCover(record, chapter)
                }.onFailure {
                    KamiguraLog.w("Could not create local cover for chapter ${record.chapterId}.", it)
                }.getOrNull()?.let { cover ->
                    mutateRecord(key, record.chapterId) { current ->
                        if (current.status != OfflineDownloadStatus.Ready) {
                            current
                        } else {
                            current.copy(coverPath = cover.absolutePath)
                        }
                    }
                }
            }
    }

    suspend fun saveLocalProgress(
        session: KavitaSession,
        chapterId: Int,
        page: Int,
        markRead: Boolean = false,
        bookScrollId: String? = null
    ): Long {
        val key = sessionKey(session)
        var persistedRevision = -1L
        mutateRecord(key, chapterId) { record ->
            persistedRevision = Math.addExact(record.localProgressRevision, 1L)
            record.copy(
                localPage = page.coerceAtLeast(0),
                localBookScrollId = bookScrollId,
                localProgressRevision = persistedRevision,
                progressPending = true,
                markReadPending = record.markReadPending || markRead,
                markUnreadPending = if (markRead) false else record.markUnreadPending
            )
        }
        return persistedRevision
    }

    suspend fun markLocalUnread(session: KavitaSession, chapterId: Int) {
        val key = sessionKey(session)
        mutateRecord(key, chapterId) { record ->
            record.copy(
                localPage = 0,
                localBookScrollId = null,
                localProgressRevision = Math.addExact(record.localProgressRevision, 1L),
                progressPending = true,
                markReadPending = false,
                markUnreadPending = true
            )
        }
    }

    suspend fun markProgressSynced(
        session: KavitaSession,
        chapterId: Int,
        expectedPage: Int = -1,
        markedRead: Boolean = false,
        markedUnread: Boolean = false,
        progressSynced: Boolean = false,
        persistedRevision: Long? = null
    ) {
        val key = sessionKey(session)
        appContext.offlineIssueDataStore.edit { preferences ->
            val updated = decode(preferences[recordsKey]).mapNotNull { record ->
                if (!record.matches(key, chapterId)) return@mapNotNull record
                val next = record.acknowledgeProgress(progressSynced, persistedRevision, markedRead, markedUnread)
                next.takeUnless {
                    it.status == OfflineDownloadStatus.Removed &&
                        !it.progressPending &&
                        !it.markReadPending &&
                        !it.markUnreadPending
                }
            }
            preferences[recordsKey] = encode(updated)
        }
    }

    suspend fun syncPending(session: KavitaSession, api: KavitaApi) {
        val key = sessionKey(session)
        val pending = records().filter {
            val novelPending = it.isNovelEpub || it.localBookScrollId != null
            val inFlightDownload = it.status == OfflineDownloadStatus.Queued || it.status == OfflineDownloadStatus.Downloading
            it.accountKey == key &&
                (!novelPending || (it.serverPageMapVerified && !inFlightDownload)) &&
                (it.progressPending || it.markReadPending || it.markUnreadPending)
        }
        pending.forEach { record ->
            val progressSaved = runCatching {
                api.saveProgress(
                    ProgressDto(
                        libraryId = record.libraryId,
                        seriesId = record.seriesId,
                        volumeId = record.volumeId,
                        chapterId = record.chapterId,
                        pageNum = record.localPage,
                        bookScrollId = record.localBookScrollId
                    )
                )
            }.onFailure {
                KamiguraLog.w("Could not sync pending progress for chapter ${record.chapterId}.", it)
            }.isSuccess
            val readMarked = !record.markReadPending || runCatching {
                api.markChapterRead(
                    MarkChapterReadDto(
                        seriesId = record.seriesId,
                        chapterId = record.chapterId,
                        generateReadingSession = false
                    )
                )
            }.onFailure {
                KamiguraLog.w("Could not sync pending mark-read for chapter ${record.chapterId}.", it)
            }.isSuccess
            val unreadMarked = !record.markUnreadPending || runCatching {
                api.markChaptersUnread(
                    MarkVolumesReadDto(
                        seriesId = record.seriesId,
                        chapterIds = listOf(record.chapterId)
                    )
                )
            }.onFailure {
                KamiguraLog.w("Could not sync pending mark-unread for chapter ${record.chapterId}.", it)
            }.isSuccess
            if (
                progressSaved ||
                (record.markReadPending && readMarked) ||
                (record.markUnreadPending && unreadMarked)
            ) {
                markProgressSynced(
                    session = session,
                    chapterId = record.chapterId,
                    expectedPage = record.localPage,
                    progressSynced = progressSaved,
                    persistedRevision = record.localProgressRevision,
                    markedRead = record.markReadPending && readMarked,
                    markedUnread = record.markUnreadPending && unreadMarked
                )
            }
        }
        bookmarks.syncPendingForAccount(session, api, records().filter {
            it.accountKey == key && it.serverPageMapVerified && it.status != OfflineDownloadStatus.Removed
        }.map { it.chapterId }.toSet())
    }

    suspend fun remove(session: KavitaSession, chapterId: Int) = withContext(Dispatchers.IO) {
        val key = sessionKey(session)
        chapterLock(key, chapterId).withLock {
            removeUnlocked(key, chapterId)
        }
    }

    private suspend fun removeUnlocked(key: String, chapterId: Int) {
        bookmarks.clear(key, chapterId)
        val record = current(key, chapterId) ?: return
        if (record.downloadId > 0) manager.remove(record.downloadId)
        removeFiles(record)
        appContext.offlineIssueDataStore.edit { preferences ->
            preferences[recordsKey] = encode(decode(preferences[recordsKey]).mapNotNull {
                if (!it.matches(key, chapterId)) return@mapNotNull it
                if (it.progressPending || it.markReadPending || it.markUnreadPending) {
                    // Keep a tombstone only while remote progress still needs syncing after the archive has been deleted.
                    it.copy(
                        downloadId = 0,
                        archivePath = "",
                        coverPath = "",
                        pageCount = 0,
                        status = OfflineDownloadStatus.Removed,
                        downloadedBytes = 0,
                        totalBytes = 0,
                        errorMessage = null
                    )
                } else {
                    null
                }
            })
        }
    }

    private suspend fun prepareDownloadedFile(record: OfflineIssueRecord): OfflineIssueRecord {
        return prepareSemaphore.withPermit {
            runCatchingCancellable {
                val archive = File(record.archivePath)
                require(archive.isFile) { "Downloaded file was not found" }
                val stamp = OfflineArchiveStamp.read(archive)
                val context = currentCoroutineContext()
                val chapter = inspectOfflineFile(archive, record) { context.ensureActive() }
                require(chapter.pages.isNotEmpty()) { "This downloaded format is not supported for offline reading" }
                require(chapter.novelBook != null || record.expectedPageCount <= 0 || chapter.pages.size == record.expectedPageCount) {
                    "Downloaded file is incomplete (${chapter.pages.size}/${record.expectedPageCount} pages)"
                }
                val coverPath = runCatchingCancellable {
                    // Persist a small local cover so the Downloaded shelf still has artwork when Coil's online cache is gone.
                    createLocalCover(record, chapter)?.absolutePath
                }.onFailure {
                    KamiguraLog.w("Could not create local cover after download for chapter ${record.chapterId}.", it)
                }.getOrNull().orEmpty()
                savePageIndex(archive, stamp, chapter)
                update(record.copy(
                    status = OfflineDownloadStatus.Ready,
                    pageCount = chapter.pages.size,
                    isNovelEpub = chapter.novelBook != null,
                    serverPageMapVerified = chapter.novelBook?.serverPageMapVerified ?: true,
                    coverPath = coverPath,
                    errorMessage = null
                ))
            }.getOrElse { error ->
                val reason = (error as? UnsupportedOfflineFormatException)?.reason
                val reasonSuffix = if (reason != null) " [$reason]" else ""
                KamiguraLog.w("Could not prepare offline issue for chapter ${record.chapterId}$reasonSuffix.", error)
                update(record.copy(
                    status = if (error is UnsupportedOfflineFormatException) {
                        OfflineDownloadStatus.Unsupported
                    } else {
                        OfflineDownloadStatus.Failed
                    },
                    errorMessage = error.message ?: "Could not prepare offline issue"
                ))
            }
        }
    }

    private fun removeFiles(record: OfflineIssueRecord) {
        record.archivePath.takeIf { it.isNotBlank() }?.let(::File)?.let { archive ->
            archive.delete()
            OfflinePageIndex.delete(archive)
        }
        record.coverPath.takeIf { it.isNotBlank() }?.let(::File)?.delete()
        coverFile(record.accountKey, record.chapterId).delete()
    }

    private fun savePageIndex(archive: File, stamp: OfflineArchiveStamp?, chapter: OfflineChapter) {
        if (stamp == null) return
        runCatching { OfflinePageIndex.write(archive, stamp, chapter) }.onFailure {
            KamiguraLog.w("Could not save offline page index for chapter ${chapter.record.chapterId}.", it)
        }
    }

    private fun downloadDirectory(): File =
        appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir

    private fun archiveFile(key: String, chapterId: Int): File =
        File(downloadDirectory(), "kamigura-${key.replace(':', '-')}-$chapterId.zip")

    private fun coverFile(key: String, chapterId: Int): File =
        File(downloadDirectory(), "kamigura-${key.replace(':', '-')}-$chapterId-cover.jpg")

    private suspend fun createLocalCover(
        record: OfflineIssueRecord,
        chapter: OfflineChapter
    ): File? {
        val source = if (chapter.novelBook != null) {
            val cover = chapter.novelBook.coverEntryPath ?: return null
            val resource = OfflineNovelResourceProvider(chapter.novelBook).resource(cover)
            if (resource.mimeType == "image/svg+xml") return null
            BitmapFactory.decodeByteArray(resource.bytes, 0, resource.bytes.size) ?: return null
        } else {
            val page = chapter.pages.getOrNull(chapter.coverPageIndex) ?: chapter.pages.firstOrNull() ?: return null
            decodeOfflineCoverPage(page, CoverMaxWidth, CoverMaxHeight) ?: return null
        }
        var output: Bitmap? = null
        val target = coverFile(record.accountKey, record.chapterId)
        val temporary = File(target.parentFile, "${target.name}.tmp")
        return try {
            val scale = minOf(
                1f,
                CoverMaxWidth.toFloat() / source.width.coerceAtLeast(1),
                CoverMaxHeight.toFloat() / source.height.coerceAtLeast(1)
            )
            val width = (source.width * scale).toInt().coerceAtLeast(1)
            val height = (source.height * scale).toInt().coerceAtLeast(1)
            val coverBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            Canvas(coverBitmap).apply {
                drawColor(Color.WHITE)
                drawBitmap(
                    source,
                    null,
                    Rect(0, 0, width, height),
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
            }
            output = coverBitmap
            temporary.parentFile?.mkdirs()
            temporary.outputStream().buffered().use { stream ->
                check(coverBitmap.compress(Bitmap.CompressFormat.JPEG, CoverJpegQuality, stream)) {
                    "Could not encode offline cover"
                }
            }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            target.takeIf { it.isFile && it.length() > 0 }
        } finally {
            temporary.delete()
            output?.recycle()
            source.recycle()
        }
    }

    internal fun inspectOfflineFile(file: File, record: OfflineIssueRecord, ensureActive: () -> Unit = {}): OfflineChapter {
        ensureActive()
        require(file.isFile) { "Offline file is missing" }
        val signature = file.inputStream().buffered().use { input ->
            ByteArray(4).also { input.read(it) }
        }
        return when {
            signature.contentEquals(pdfSignature) -> inspectPdf(file, record)
            signature[0] == 0x50.toByte() && signature[1] == 0x4B.toByte() -> inspectArchive(file, record, ensureActive)
            else -> throw UnsupportedOfflineFormatException(
                "Offline reading currently supports CBZ/ZIP and PDF files"
            )
        }
    }

    private fun inspectArchive(file: File, record: OfflineIssueRecord, ensureActive: () -> Unit): OfflineChapter {
        ZipFile(file).use { zip ->
            val mimetypeEntry = zip.getEntry("mimetype")
            if (mimetypeEntry != null && !mimetypeEntry.isDirectory) {
                val value = readEntryBytesBounded(zip, mimetypeEntry, 64, ensureActive)
                    .toString(Charsets.UTF_8)
                    .trim()
                if (value == "application/epub+zip") {
                    val budget = EpubInspectionBudget(zip, ensureActive)
                    try {
                        return inspectImageEpub(zip, file, record, budget, ensureActive)
                    } catch (_: UnsupportedOfflineFormatException) {
                        val parsed = OfflineNovelEpub.inspect(zip, file, record.expectedPageCount, budget)
                        val book = parsed.copy(serverPageMapVerified = parsed.serverPageMapVerified || (record.isNovelEpub && record.serverPageMapVerified))
                        val novelRecord = record.copy(isNovelEpub = true, serverPageMapVerified = book.serverPageMapVerified)
                        return OfflineChapter(novelRecord, book.spinePaths.mapIndexed { index, path ->
                            OfflinePage.ArchiveEntry(file.absolutePath, path, index)
                        }, emptyMap(), novelBook = book)
                    }
                }
            }
            val names = HashSet<String>()
            val candidates = ArrayList<ZipEntry>()
            var entryCount = 0
            val zipEntries = zip.entries()
            while (zipEntries.hasMoreElements()) {
                ensureActive()
                if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                val entry = zipEntries.nextElement()
                if (++entryCount > MaxCbzEntries || !names.add(entry.name)) {
                    throw UnsupportedOfflineFormatException(
                        "Offline archive contains too many or duplicate entries",
                        "cbz-entry-limit"
                    )
                }
                if (!entry.isDirectory && entry.name.substringAfterLast('.', "").lowercase() in imageExtensions) {
                    candidates += entry
                }
            }
            candidates.sortWith { left, right -> compareNaturalFileNames(left.name, right.name) }
            var totalScannedBytes = 0L
            val entries = candidates.mapNotNull { entry ->
                ensureActive()
                if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.getInputStream(entry).use { raw ->
                    BoundedCancelableInputStream(raw, MaxArchiveImageEntryBytes.toLong(), ensureActive) { count ->
                        totalScannedBytes += count
                        if (totalScannedBytes > MaxImageArchiveTotalBytes) {
                            throw UnsupportedOfflineFormatException(
                                "Offline archive exceeds image scan limit",
                                "cbz-scan-limit"
                            )
                        }
                    }.use { bounded ->
                        BitmapFactory.decodeStream(bounded, null, options)
                        bounded.throwIfFailed()
                    }
                }
                if (options.outWidth <= 0 || options.outHeight <= 0) return@mapNotNull null
                val (width, height) = options.outWidth to options.outHeight
                Triple(entry, width, height)
            }
            val pages = entries.mapIndexed { index, entryInfo ->
                OfflinePage.ArchiveEntry(file.absolutePath, entryInfo.first.name, index)
            }
            val dimensions = entries.mapIndexed { index, (entry, width, height) ->
                index to FileDimensionDto(
                    width = width,
                    height = height,
                    pageNumber = index,
                    fileName = entry.name,
                    isWide = width > height
                )
            }.toMap()
            val coverPageIndex = comicInfoFrontCoverIndex(zip, ensureActive)
                ?.takeIf { it in pages.indices }
                ?: 0
            // ComicInfo front-cover metadata wins over filename order because fan-made archives often mix naming schemes.
            return OfflineChapter(record, pages, dimensions, coverPageIndex)
        }
    }

    private fun inspectImageEpub(
        zip: ZipFile,
        file: File,
        record: OfflineIssueRecord,
        budget: EpubInspectionBudget,
        ensureActive: () -> Unit
    ): OfflineChapter {
        val entries = offlineEpubImageEntries(zip, budget)
        var totalImageBytes = 0L
        val dimensions = entries.mapIndexed { index, name ->
            val zipEntry = zip.getEntry(name)
                ?: throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, "missing-epub-image:$name")
            val rawBytes = readEntryBytesBounded(zip, zipEntry, MaxArchiveImageEntryBytes, ensureActive) { count ->
                totalImageBytes += count
                if (totalImageBytes > MaxImageArchiveTotalBytes) {
                    throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, "image-archive-read-limit")
                }
            }
            val admitted = OfflineEpubImageAdmission.admit(rawBytes, name, EpubImagePixelBudget())
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(admitted, 0, admitted.size, options)
            val (width, height) = (options.outWidth to options.outHeight).takeIf { it.first > 0 && it.second > 0 }
                ?: throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, "invalid-epub-image:$name")
            index to FileDimensionDto(
                width = width,
                height = height,
                pageNumber = index,
                fileName = name,
                isWide = width > height
            )
        }.toMap()
        return OfflineChapter(
            record = record,
            pages = entries.mapIndexed { index, name -> OfflinePage.ArchiveEntry(file.absolutePath, name, index) },
            dimensions = dimensions,
            coverPageIndex = 0
        )
    }

    private fun comicInfoFrontCoverIndex(zip: ZipFile, ensureActive: () -> Unit): Int? {
        val comicInfo = zip.entries().asSequence().firstOrNull { entry ->
            !entry.isDirectory && entry.name.substringAfterLast('/')
                .equals("ComicInfo.xml", ignoreCase = true)
        } ?: return null
        val bytes = readEntryBytesBounded(zip, comicInfo, 4 * 1024 * 1024, ensureActive)
        return runCatching {
            val parser = Xml.newPullParser()
            bytes.inputStream().use { input ->
                parser.setInput(input, "UTF-8")
                while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (
                        parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG &&
                        parser.name.equals("Page", ignoreCase = true) &&
                        parser.getAttributeValue(null, "Type")
                            ?.equals("FrontCover", ignoreCase = true) == true
                    ) {
                        return@runCatching parser.getAttributeValue(null, "Image")?.toIntOrNull()
                    }
                    parser.next()
                }
                null
            }
        }.getOrNull()
    }

    private fun inspectPdf(file: File, record: OfflineIssueRecord): OfflineChapter {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val pages = ArrayList<OfflinePage>(renderer.pageCount)
                val dimensions = HashMap<Int, FileDimensionDto>(renderer.pageCount)
                repeat(renderer.pageCount) { index ->
                    renderer.openPage(index).use { page ->
                        pages += OfflinePage.PdfPage(
                            pdfPath = file.absolutePath,
                            index = index,
                            width = page.width,
                            height = page.height
                        )
                        dimensions[index] = FileDimensionDto(
                            width = page.width,
                            height = page.height,
                            pageNumber = index,
                            fileName = "page-$index.pdf",
                            isWide = page.width > page.height
                        )
                    }
                }
                return OfflineChapter(record, pages, dimensions)
            }
        }
    }

    private suspend fun current(key: String, chapterId: Int): OfflineIssueRecord? =
        records().firstOrNull { it.matches(key, chapterId) }

    private suspend fun records(): List<OfflineIssueRecord> {
        val preferences = appContext.offlineIssueDataStore.data.first()
        return decode(preferences[recordsKey])
    }

    private suspend fun put(record: OfflineIssueRecord) {
        require(record.accountKey.startsWith("v2:") && record.accountKey == record.serverKey) { "Legacy offline record is quarantined" }
        appContext.offlineIssueDataStore.edit { preferences ->
            val records = decode(preferences[recordsKey])
            val existing = records.firstOrNull {
                it.matches(record.accountKey, record.chapterId)
            }
            val latest = existing?.let {
                record.copy(
                    localPage = it.localPage,
                    localBookScrollId = it.localBookScrollId,
                    localProgressRevision = it.localProgressRevision,
                    progressPending = it.progressPending,
                    markReadPending = it.markReadPending,
                    markUnreadPending = it.markUnreadPending
                )
            } ?: record
            preferences[recordsKey] = encode(
                records.filterNot {
                    it.matches(record.accountKey, record.chapterId)
                } + latest
            )
        }
    }

    private suspend fun mutateRecord(
        key: String,
        chapterId: Int,
        transform: (OfflineIssueRecord) -> OfflineIssueRecord
    ) {
        appContext.offlineIssueDataStore.edit { preferences ->
            preferences[recordsKey] = encode(decode(preferences[recordsKey]).map { record ->
                if (record.matches(key, chapterId)) {
                    transform(record)
                } else {
                    record
                }
            })
        }
    }

    private suspend fun update(record: OfflineIssueRecord): OfflineIssueRecord {
        put(record)
        return record
    }

    private fun decode(value: String?): List<OfflineIssueRecord> {
        if (value.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(OfflineIssueRecord.serializer()), value)
        }.getOrDefault(emptyList())
    }

    private fun encode(records: List<OfflineIssueRecord>): String =
        json.encodeToString(ListSerializer(OfflineIssueRecord.serializer()), records)

    companion object {
        private val chapterMutexes = ConcurrentHashMap<String, Mutex>()
        private val prepareSemaphore = Semaphore(2)
        private fun chapterLock(accountKey: String, chapterId: Int): Mutex =
            chapterMutexes.computeIfAbsent("$accountKey:$chapterId") { Mutex() }

        private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif")
        private val pdfSignature = byteArrayOf(0x25, 0x50, 0x44, 0x46)
        private const val MaxCbzEntries = 4096
        private const val MaxArchiveImageEntryBytes = 24 * 1024 * 1024
        private const val MaxImageArchiveTotalBytes = 1024L * 1024L * 1024L
        private const val DownloadStorageReserveBytes = 128L * 1024L * 1024L
        private const val CoverMaxWidth = 600
        private const val CoverMaxHeight = 900
        private const val CoverJpegQuality = 88

        fun sessionKey(session: KavitaSession): String = canonicalAccountKey(session)

        internal fun hasEnoughOfflineStorage(
            expectedBytes: Long,
            availableBytes: Long,
            reserveBytes: Long = DownloadStorageReserveBytes
        ): Boolean = expectedBytes >= 0 &&
            reserveBytes >= 0 &&
            availableBytes >= reserveBytes &&
            expectedBytes <= availableBytes - reserveBytes

    }
}

private fun downloadFailureMessage(reason: Int): String = when (reason) {
    DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space"
    DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Download storage is unavailable"
    DownloadManager.ERROR_CANNOT_RESUME -> "Download could not be resumed"
    DownloadManager.ERROR_HTTP_DATA_ERROR -> "The server connection was interrupted"
    DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "The server rejected the download"
    else -> "Download failed ($reason)"
}

private fun formatBytes(bytes: Long): String {
    val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return if (gib >= 1.0) {
        "%.1f GB".format(gib)
    } else {
        "%.0f MB".format(bytes.toDouble() / (1024.0 * 1024.0))
    }
}

internal fun compareNaturalFileNames(left: String, right: String): Int {
    val leftParts = naturalPart.findAll(left.lowercase()).map { it.value }.toList()
    val rightParts = naturalPart.findAll(right.lowercase()).map { it.value }.toList()
    for (index in 0 until minOf(leftParts.size, rightParts.size)) {
        val a = leftParts[index]
        val b = rightParts[index]
        val comparison = if (a.firstOrNull()?.isDigit() == true && b.firstOrNull()?.isDigit() == true) {
            val normalizedA = a.trimStart('0').ifEmpty { "0" }
            val normalizedB = b.trimStart('0').ifEmpty { "0" }
            normalizedA.length.compareTo(normalizedB.length)
                .takeIf { it != 0 }
                ?: normalizedA.compareTo(normalizedB)
        } else {
            a.compareTo(b)
        }
        if (comparison != 0) return comparison
    }
    return leftParts.size.compareTo(rightParts.size)
}

private val naturalPart = Regex("\\d+|\\D+")

private fun decodeOfflineCoverPage(
    page: OfflinePage,
    targetWidth: Int,
    targetHeight: Int
): Bitmap? = when (page) {
    is OfflinePage.ArchiveEntry -> decodeArchivePage(page, targetWidth, targetHeight)
    is OfflinePage.PdfPage -> renderPdfPage(page) { width, height ->
        minOf(
            targetWidth.coerceAtLeast(1).toFloat() / width.coerceAtLeast(1),
            targetHeight.coerceAtLeast(1).toFloat() / height.coerceAtLeast(1)
        ).coerceAtLeast(0.01f)
    }
}

private fun ZipFile.imageBounds(entry: ZipEntry): Pair<Int, Int>? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    getInputStream(entry).use { BitmapFactory.decodeStream(it, null, options) }
    return if (options.outWidth > 0 && options.outHeight > 0) options.outWidth to options.outHeight else null
}

internal class BoundedCancelableInputStream(
    private val delegate: java.io.InputStream,
    private val maxBytes: Long,
    private val ensureActive: () -> Unit,
    private val onBytesRead: (Int) -> Unit = {}
) : java.io.FilterInputStream(delegate) {
    private var readBytes = 0L
    private var firstFailure: Throwable? = null

    fun throwIfFailed() {
        firstFailure?.let { throw it }
    }

    override fun read(): Int = captureFailure {
        checkActive()
        val value = delegate.read()
        if (value >= 0) {
            readBytes++
            if (readBytes > maxBytes) {
                throw UnsupportedOfflineFormatException("Archive entry exceeds size limit", "archive-entry-limit")
            }
            onBytesRead(1)
        }
        value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = captureFailure {
        checkActive()
        if (len == 0) return@captureFailure 0
        val remaining = maxBytes - readBytes
        val toRead = minOf(len.toLong(), remaining + 1).toInt()
        val count = delegate.read(b, off, toRead)
        if (count > 0) {
            readBytes += count
            if (readBytes > maxBytes) {
                throw UnsupportedOfflineFormatException("Archive entry exceeds size limit", "archive-entry-limit")
            }
            onBytesRead(count)
        }
        count
    }

    override fun skip(n: Long): Long = captureFailure {
        checkActive()
        if (n <= 0L) return@captureFailure 0L
        val remaining = maxBytes - readBytes
        val toSkip = minOf(n, remaining + 1)
        val skipped = delegate.skip(toSkip)
        if (skipped > 0L) {
            readBytes += skipped
            if (readBytes > maxBytes) {
                throw UnsupportedOfflineFormatException("Archive entry exceeds size limit", "archive-entry-limit")
            }
            onBytesRead(skipped.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        skipped
    }

    private inline fun <T> captureFailure(block: () -> T): T = try {
        block()
    } catch (failure: Throwable) {
        if (firstFailure == null) firstFailure = failure
        throw failure
    }

    private fun checkActive() {
        ensureActive()
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
    }
}

private fun readEntryBytesBounded(
    zip: ZipFile,
    entry: ZipEntry,
    limit: Int,
    ensureActive: () -> Unit,
    onBytesRead: (Int) -> Unit = {}
): ByteArray {
    if (entry.isDirectory) {
        throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, "archive-entry-directory")
    }
    return zip.getInputStream(entry).use { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            ensureActive()
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
            val count = input.read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
            if (count < 0) break
            if (output.size().toLong() + count > limit) {
                throw UnsupportedOfflineFormatException(UnsupportedOfflineEpubMessage, "archive-entry-limit")
            }
            onBytesRead(count)
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
}

private fun decodeArchivePage(
    page: OfflinePage.ArchiveEntry,
    targetWidth: Int,
    targetHeight: Int
): Bitmap? {
    val archive = File(page.archivePath)
    if (!archive.isFile) return null
    return ZipFile(archive).use { zip ->
        val entry = zip.getEntry(page.entryName) ?: return@use null
        val raw = readEntryBytesBounded(zip, entry, 24 * 1024 * 1024, {})
        val bytes = OfflineEpubImageAdmission.admit(raw, entry.name, EpubImagePixelBudget())
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val (width, height) = bounds.outWidth to bounds.outHeight
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(
                width = width,
                height = height,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}

private fun renderPdfPage(
    page: OfflinePage.PdfPage,
    scaleFor: (width: Int, height: Int) -> Float
): Bitmap? {
    val file = File(page.pdfPath)
    if (!file.isFile) return null
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { renderer ->
            if (page.index !in 0 until renderer.pageCount) return null
            renderer.openPage(page.index).use { pdfPage ->
                val scale = scaleFor(pdfPage.width, pdfPage.height)
                val bitmap = Bitmap.createBitmap(
                    (pdfPage.width * scale).toInt().coerceAtLeast(1),
                    (pdfPage.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                bitmap.eraseColor(Color.WHITE)
                pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bitmap
            }
        }
    }
}

private fun calculateInSampleSize(
    width: Int,
    height: Int,
    targetWidth: Int,
    targetHeight: Int
): Int {
    val requestedWidth = (targetWidth.coerceAtLeast(1) * 2).coerceAtMost(4096)
    val requestedHeight = (targetHeight.coerceAtLeast(1) * 2).coerceAtMost(4096)
    var sample = 1
    while (width / (sample * 2) >= requestedWidth && height / (sample * 2) >= requestedHeight) {
        sample *= 2
    }
    return sample
}
