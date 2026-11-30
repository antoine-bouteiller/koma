package app.koma.data

/** Device settings for chapter downloads, kept across sign-outs. */
data class DownloadSettings(
    val autoDeleteOnRead: Boolean = false,
    val autoDownloadNew: Boolean = false,
    /** The shown unread chapters to queue after one is read; null leaves it off. */
    val autoDownloadNext: Int? = null,
) {
    init {
        require(autoDownloadNext == null || autoDownloadNext > 0) { "The count must be positive." }
    }
}

/** The stored settings; none stored means everything off. Read inside a transaction to decide. */
internal fun KomaDatabase.downloadSettings(): DownloadSettings =
    downloadQueries.settings().executeAsOneOrNull()?.let {
        DownloadSettings(
            autoDeleteOnRead = it.auto_delete_on_read == 1L,
            autoDownloadNew = it.auto_download_new == 1L,
            autoDownloadNext = it.auto_download_next?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
        )
    } ?: DownloadSettings()

internal fun KomaDatabase.putDownloadSettings(settings: DownloadSettings) =
    downloadQueries.putSettings(
        if (settings.autoDeleteOnRead) 1 else 0,
        if (settings.autoDownloadNew) 1 else 0,
        settings.autoDownloadNext?.toLong(),
    )
