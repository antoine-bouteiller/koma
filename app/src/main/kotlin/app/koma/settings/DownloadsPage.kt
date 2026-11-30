package app.koma.settings

import app.koma.data.ChapterDownloadProgress
import app.koma.data.DownloadEntry
import app.koma.data.DownloadKey
import app.koma.data.DownloadSettings
import app.koma.data.DownloadStatus

/** A chapter in the queue, named from what the queue stored, not from any title's listing. */
data class QueuedDownload(val key: DownloadKey, val title: String, val chapter: String) {
    val tag: String
        get() = "queue-${key.source}-${key.mangaUrl}-${key.chapterUrl}"
}

data class ActiveDownload(
    val download: QueuedDownload,
    /** Cancel names this transfer, so it never stops a later one; null while it is unknown. */
    val attempt: String?,
    val progress: String,
    /** From 0 to 1; null before the page list is known. */
    val fraction: Float?,
)

data class WaitingDownload(
    val download: QueuedDownload,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
)

/** What the Downloads page shows: the settings, and the queue grouped by state. */
data class DownloadsPage(
    val settings: DownloadSettings,
    val active: ActiveDownload?,
    val waiting: List<WaitingDownload>,
    val failed: List<QueuedDownload>,
) {
    val empty: Boolean
        get() = active == null && waiting.isEmpty() && failed.isEmpty()
}

fun downloadsPage(
    settings: DownloadSettings,
    entries: List<DownloadEntry>,
    progress: ChapterDownloadProgress?,
): DownloadsPage {
    val waiting = entries.filter { it.status == DownloadStatus.Waiting }
    val active = entries.firstOrNull { it.status == DownloadStatus.Downloading }
    val current = progress?.takeIf { active != null && it.request.key == active.request.key }
    return DownloadsPage(
        settings = settings,
        active =
            active?.let {
                val total = current?.totalPages
                ActiveDownload(
                    it.queued(),
                    current?.attempt,
                    if (current == null || total == null) "Preparing"
                    else "${current.storedPages} of $total pages",
                    if (current == null || total == null) null
                    else current.storedPages / total.toFloat(),
                )
            },
        waiting =
            waiting.mapIndexed { index, entry ->
                WaitingDownload(entry.queued(), index > 0, index < waiting.lastIndex)
            },
        failed = entries.filter { it.status == DownloadStatus.Failed }.map { it.queued() },
    )
}

internal data class DownloadedTitle(val title: String, val chapters: List<QueuedDownload>)

internal fun downloadedTitles(entries: List<DownloadEntry>): List<DownloadedTitle> =
    entries
        .asSequence()
        .filter { it.status == DownloadStatus.Downloaded }
        .map { it.queued() }
        .groupBy { it.key.source to it.key.mangaUrl }
        .values
        .map { DownloadedTitle(it.first().title, it) }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })

private fun DownloadEntry.queued() = QueuedDownload(request.key, request.title, request.chapterName)
