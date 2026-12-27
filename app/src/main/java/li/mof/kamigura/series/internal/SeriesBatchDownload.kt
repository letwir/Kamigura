package li.mof.kamigura.series.internal

import li.mof.kamigura.download.OfflineDownloadStatus
import li.mof.kamigura.download.OfflineIssueRecord
import li.mof.kamigura.download.isTransferActive

internal data class SeriesBatchDownloadPlan(
    val targets: List<ChapterCardItem>,
    val skippedReadyCount: Int,
    val skippedActiveCount: Int
)

internal fun planSeriesBatchDownload(
    chapterCards: List<ChapterCardItem>,
    existingRecords: List<OfflineIssueRecord>
): SeriesBatchDownloadPlan {
    val dedupedCards = chapterCards.distinctBy { it.chapter.id }
    val recordsByChapter = LinkedHashMap<Int, OfflineIssueRecord>(existingRecords.size)
    for (record in existingRecords) {
        val current = recordsByChapter[record.chapterId]
        val shouldReplace = when {
            current == null -> true
            current.status == OfflineDownloadStatus.Ready -> false
            record.status == OfflineDownloadStatus.Ready -> true
            current.status.isTransferActive -> false
            record.status.isTransferActive -> true
            else -> false
        }
        if (shouldReplace) {
            recordsByChapter[record.chapterId] = record
        }
    }

    val targets = mutableListOf<ChapterCardItem>()
    var skippedReadyCount = 0
    var skippedActiveCount = 0
    for (card in dedupedCards) {
        when (recordsByChapter[card.chapter.id]?.status) {
            OfflineDownloadStatus.Ready -> skippedReadyCount++
            OfflineDownloadStatus.Queued,
            OfflineDownloadStatus.Downloading -> skippedActiveCount++
            null,
            OfflineDownloadStatus.Failed,
            OfflineDownloadStatus.Unsupported,
            OfflineDownloadStatus.Removed -> targets += card
        }
    }
    return SeriesBatchDownloadPlan(
        targets = targets,
        skippedReadyCount = skippedReadyCount,
        skippedActiveCount = skippedActiveCount
    )
}

internal data class SeriesDownloadMenuSpec(
    val label: String,
    val enabled: Boolean
)

internal fun seriesDownloadMenuSpec(
    chapterCards: List<ChapterCardItem>,
    existingRecords: List<OfflineIssueRecord>,
    busy: Boolean
): SeriesDownloadMenuSpec {
    if (busy) return SeriesDownloadMenuSpec("Queueing downloads…", enabled = false)
    if (chapterCards.isEmpty()) return SeriesDownloadMenuSpec("Download all", enabled = false)
    val plan = planSeriesBatchDownload(chapterCards, existingRecords)
    return when {
        plan.targets.isEmpty() && plan.skippedActiveCount > 0 ->
            SeriesDownloadMenuSpec("Downloads in progress (${plan.skippedActiveCount})", enabled = false)
        plan.targets.isEmpty() ->
            SeriesDownloadMenuSpec("All downloaded (${plan.skippedReadyCount})", enabled = false)
        plan.skippedReadyCount > 0 || plan.skippedActiveCount > 0 ->
            SeriesDownloadMenuSpec("Download remaining (${plan.targets.size})", enabled = true)
        else ->
            SeriesDownloadMenuSpec("Download all (${plan.targets.size})", enabled = true)
    }
}

internal data class SeriesBatchDownloadResult(
    val queuedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val storageError: String? = null
)

internal fun SeriesBatchDownloadResult.toUserMessage(): String = when {
    storageError != null && queuedCount > 0 -> "Queued $queuedCount downloads; stopped ($storageError)"
    storageError != null -> storageError
    queuedCount == 0 && failedCount == 0 -> "All issues are already downloaded or queued"
    queuedCount > 0 && failedCount > 0 -> "Queued $queuedCount downloads ($failedCount failed)"
    queuedCount > 0 && skippedCount > 0 -> "Queued $queuedCount downloads ($skippedCount already saved or queued)"
    queuedCount == 1 -> "Queued 1 download"
    queuedCount > 1 -> "Queued $queuedCount downloads"
    else -> "Could not queue downloads"
}
