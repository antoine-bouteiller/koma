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
    /** What the count field holds, which may not be a valid count. */
    val nextCount: String,
    val nextCountError: String?,
    val active: ActiveDownload?,
    val waiting: List<WaitingDownload>,
    val failed: List<QueuedDownload>,
    val downloaded: List<QueuedDownload>,
) {
    val empty: Boolean
        get() = active == null && waiting.isEmpty() && failed.isEmpty() && downloaded.isEmpty()
}

const val NEXT_COUNT_ERROR = "Enter a whole number from 1 to 2147483647, or leave it empty."

/** The count [text] enters: null for empty (off), else a positive number; fails when neither. */
fun nextCount(text: String): Result<Int?> {
    val entered = text.trim()
    if (entered.isEmpty()) return Result.success(null)
    val count = entered.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()
    return if (count != null && count > 0) Result.success(count)
    else Result.failure(IllegalArgumentException(NEXT_COUNT_ERROR))
}

fun downloadsPage(
    settings: DownloadSettings,
    entries: List<DownloadEntry>,
    progress: ChapterDownloadProgress?,
    draft: String?,
): DownloadsPage {
    fun DownloadEntry.queued() = QueuedDownload(request.key, request.title, request.chapterName)
    val waiting = entries.filter { it.status == DownloadStatus.Waiting }
    val active = entries.firstOrNull { it.status == DownloadStatus.Downloading }
    val current = progress?.takeIf { active != null && it.request.key == active.request.key }
    return DownloadsPage(
        settings = settings,
        nextCount = draft ?: settings.autoDownloadNext?.toString().orEmpty(),
        nextCountError = draft?.let { nextCount(it).exceptionOrNull()?.message },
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
        downloaded = entries.filter { it.status == DownloadStatus.Downloaded }.map { it.queued() },
    )
}
