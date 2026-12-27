package li.mof.kamigura.series

import li.mof.kamigura.ChapterDto
import li.mof.kamigura.VolumeDto
import li.mof.kamigura.download.OfflineDownloadStatus
import li.mof.kamigura.download.OfflineIssueRecord
import li.mof.kamigura.series.internal.ChapterCardItem
import li.mof.kamigura.series.internal.SeriesBatchDownloadResult
import li.mof.kamigura.series.internal.SeriesDownloadMenuSpec
import li.mof.kamigura.series.internal.planSeriesBatchDownload
import li.mof.kamigura.series.internal.seriesDownloadMenuSpec
import li.mof.kamigura.series.internal.toUserMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesBatchDownloadTest {
    private fun card(chapterId: Int, volumeId: Int = 1): ChapterCardItem {
        val chapter = ChapterDto(id = chapterId, title = "Issue $chapterId", pages = 10, volumeId = volumeId)
        val volume = VolumeDto(id = volumeId, name = "Vol $volumeId", chapters = listOf(chapter))
        return ChapterCardItem(volume = volume, chapter = chapter)
    }

    private fun record(chapterId: Int, status: OfflineDownloadStatus): OfflineIssueRecord =
        OfflineIssueRecord(
            serverKey = "v2:test",
            accountKey = "v2:test",
            chapterId = chapterId,
            libraryId = 1,
            seriesId = 10,
            volumeId = 1,
            seriesName = "Series",
            issueName = "Issue $chapterId",
            downloadId = chapterId.toLong(),
            archivePath = "/tmp/$chapterId.zip",
            status = status
        )

    @Test
    fun planSkipsReadyQueuedDownloadingIncludesRetryableAbsentAndDeduplicatesPreservingOrder() {
        val cards = listOf(
            card(1), // Ready -> skip
            card(2), // Queued -> skip
            card(3), // Downloading -> skip
            card(4), // Failed -> include
            card(5), // Unsupported -> include
            card(6), // Removed -> include
            card(7), // Absent -> include
            card(4), // Duplicate of Failed -> deduplicated
            card(1)  // Duplicate of Ready -> deduplicated
        )
        val records = listOf(
            record(1, OfflineDownloadStatus.Failed),
            record(1, OfflineDownloadStatus.Ready), // Ready wins over Failed
            record(2, OfflineDownloadStatus.Queued),
            record(3, OfflineDownloadStatus.Failed),
            record(3, OfflineDownloadStatus.Downloading), // Active wins over Failed
            record(4, OfflineDownloadStatus.Failed),
            record(5, OfflineDownloadStatus.Unsupported),
            record(6, OfflineDownloadStatus.Removed)
        )

        val plan = planSeriesBatchDownload(cards, records)

        assertEquals(listOf(4, 5, 6, 7), plan.targets.map { it.chapter.id })
        assertEquals(1, plan.skippedReadyCount)
        assertEquals(2, plan.skippedActiveCount)
    }

    @Test
    fun menuSpecHandlesEmptyAllRemainingPartialInProgressAllDownloadedAndBusyStates() {
        assertEquals(
            SeriesDownloadMenuSpec("Download all", enabled = false),
            seriesDownloadMenuSpec(emptyList(), emptyList(), busy = false)
        )

        val cards = listOf(card(1), card(2), card(3))
        assertEquals(
            SeriesDownloadMenuSpec("Download all (3)", enabled = true),
            seriesDownloadMenuSpec(cards, emptyList(), busy = false)
        )

        val partial = seriesDownloadMenuSpec(
            cards,
            listOf(record(1, OfflineDownloadStatus.Ready)),
            busy = false
        )
        assertEquals(SeriesDownloadMenuSpec("Download remaining (2)", enabled = true), partial)
        assertTrue(partial.enabled)

        val inProgressOnly = seriesDownloadMenuSpec(
            cards,
            listOf(
                record(1, OfflineDownloadStatus.Ready),
                record(2, OfflineDownloadStatus.Queued),
                record(3, OfflineDownloadStatus.Downloading)
            ),
            busy = false
        )
        assertEquals(SeriesDownloadMenuSpec("Downloads in progress (2)", enabled = false), inProgressOnly)
        assertFalse(inProgressOnly.enabled)

        val allDownloaded = seriesDownloadMenuSpec(
            cards,
            listOf(
                record(1, OfflineDownloadStatus.Ready),
                record(2, OfflineDownloadStatus.Ready),
                record(3, OfflineDownloadStatus.Ready)
            ),
            busy = false
        )
        assertEquals(SeriesDownloadMenuSpec("All downloaded (3)", enabled = false), allDownloaded)

        val busySpec = seriesDownloadMenuSpec(cards, emptyList(), busy = true)
        assertEquals(SeriesDownloadMenuSpec("Queueing downloads…", enabled = false), busySpec)
    }

    @Test
    fun batchDownloadResultMessagesCoverAllOutcomes() {
        assertEquals(
            "Queued 1 download",
            SeriesBatchDownloadResult(queuedCount = 1, skippedCount = 0, failedCount = 0).toUserMessage()
        )
        assertEquals(
            "Queued 4 downloads",
            SeriesBatchDownloadResult(queuedCount = 4, skippedCount = 0, failedCount = 0).toUserMessage()
        )
        assertEquals(
            "Queued 2 downloads (3 already saved or queued)",
            SeriesBatchDownloadResult(queuedCount = 2, skippedCount = 3, failedCount = 0).toUserMessage()
        )
        assertEquals(
            "Queued 2 downloads (1 failed)",
            SeriesBatchDownloadResult(queuedCount = 2, skippedCount = 1, failedCount = 1).toUserMessage()
        )
        assertEquals(
            "Queued 2 downloads; stopped (Not enough storage)",
            SeriesBatchDownloadResult(
                queuedCount = 2,
                skippedCount = 0,
                failedCount = 0,
                storageError = "Not enough storage"
            ).toUserMessage()
        )
        assertEquals(
            "Not enough storage",
            SeriesBatchDownloadResult(
                queuedCount = 0,
                skippedCount = 0,
                failedCount = 0,
                storageError = "Not enough storage"
            ).toUserMessage()
        )
        assertEquals(
            "All issues are already downloaded or queued",
            SeriesBatchDownloadResult(queuedCount = 0, skippedCount = 3, failedCount = 0).toUserMessage()
        )
        assertEquals(
            "Could not queue downloads",
            SeriesBatchDownloadResult(queuedCount = 0, skippedCount = 0, failedCount = 2).toUserMessage()
        )
    }
}
