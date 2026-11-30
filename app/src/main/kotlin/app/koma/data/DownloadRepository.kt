package app.koma.data

import app.koma.data.db.Download
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink

/** Source identity is independent of the title's current binding and of its tracker. */
data class DownloadKey(val source: Long, val mangaUrl: String, val chapterUrl: String) {
    constructor(
        binding: Binding,
        chapterUrl: String,
    ) : this(binding.source, binding.mangaUrl, chapterUrl)
}

data class DownloadRequest(
    val key: DownloadKey,
    val title: String,
    val chapterName: String,
    val chapterNumber: Double? = null,
    val scanlator: String? = null,
    val uploaded: Long = 0,
) {
    constructor(
        binding: Binding,
        chapter: SChapter,
        title: String = binding.title,
    ) : this(
        DownloadKey(binding, chapter.url),
        title,
        chapter.name,
        chapterNumber(chapter.chapter_number),
        chapter.scanlator,
        chapter.date_upload,
    )
}

enum class DownloadStatus {
    NotDownloaded,
    Waiting,
    Downloading,
    Failed,
    Downloaded,
}

data class DownloadEntry(val request: DownloadRequest, val status: DownloadStatus)

data class ChapterDownloadProgress(
    val attempt: String,
    val request: DownloadRequest,
    val storedPages: Int = 0,
    val totalPages: Int? = null,
)

class DownloadRepository(
    private val store: Store,
    directory: File,
    private val source: (Long) -> HttpSource?,
    private val schedule: () -> Unit,
) {
    private val files = DownloadFiles(directory)
    private val worker = Mutex()
    // Orders publication and removal against acquiring a reader lease, and protects the active job.
    private val lifecycle = Mutex()
    private var prepared = false
    private var activeJob: Job? = null
    private val progress = MutableStateFlow<ChapterDownloadProgress?>(null)
    val activeProgress = progress.asStateFlow()

    /** Stored entries in queue order; non-waiting entries can be grouped separately by callers. */
    fun entries(): Flow<List<DownloadEntry>> =
        store
            .watch({ listOf(downloadQueries.allEntries()) }) {
                downloadQueries.allEntries().executeAsList().map {
                    DownloadEntry(it.request, it.state)
                }
            }
            .distinctUntilChanged()

    fun status(key: DownloadKey): Flow<DownloadStatus> =
        store
            .watch({
                listOf(downloadQueries.entry(key.source, key.mangaUrl, key.chapterUrl))
            }) {
                download(key)?.state ?: DownloadStatus.NotDownloaded
            }
            .distinctUntilChanged()

    fun settings(): Flow<DownloadSettings> =
        store
            .watch({ listOf(downloadQueries.settings()) }) { downloadSettings() }
            .distinctUntilChanged()

    /** Applies [change] to the stored settings in one transaction. */
    suspend fun updateSettings(change: (DownloadSettings) -> DownloadSettings) {
        store.write { putDownloadSettings(change(downloadSettings())) }
    }

    suspend fun enqueue(requests: List<DownloadRequest>) {
        if (store.write { enqueueInTransaction(this, requests, retryFailed = true) }) requestWork()
    }

    /** Adds automatic requests in the caller's transaction; request work only after commit. */
    internal fun enqueueInTransaction(
        db: KomaDatabase,
        requests: List<DownloadRequest>,
        retryFailed: Boolean = false,
    ): Boolean =
        with(db) {
            var added = false
            for (request in requests) {
                val existing = download(request.key)
                if (existing != null) {
                    if (!retryFailed || existing.state != DownloadStatus.Failed) continue
                    downloadQueries.remove(existing.id)
                }
                append(request)
                added = true
            }
            added
        }

    suspend fun retry(key: DownloadKey) {
        val queued = store.write {
            val row =
                download(key)?.takeIf { it.state == DownloadStatus.Failed } ?: return@write false
            enqueueInTransaction(this, listOf(row.request), retryFailed = true)
        }
        if (queued) requestWork()
    }

    /**
     * Moves a waiting chapter before another waiting chapter, or to the end when [before] is null.
     */
    suspend fun moveBefore(key: DownloadKey, before: DownloadKey?) = store.write {
        if (key == before) return@write
        val waiting = downloadQueries.waiting().executeAsList()
        val moved = waiting.firstOrNull { it.key == key } ?: return@write
        val order = waiting.toMutableList().apply { remove(moved) }
        val target = if (before == null) order.size else order.indexOfFirst { it.key == before }
        if (target == -1) return@write
        order.add(target, moved)
        order.forEachIndexed { index, row ->
            val position = waiting[index].position
            if (row.position != position) downloadQueries.move(position, row.id)
        }
    }

    suspend fun remove(key: DownloadKey) = remove(key, onlyAttempt = null)

    /** Cancel buttons scoped to a transfer must not affect a replacement attempt. */
    suspend fun cancelAttempt(attempt: String) {
        val current = progress.value?.takeIf { it.attempt == attempt } ?: return
        remove(current.request.key, onlyAttempt = attempt)
    }

    private suspend fun remove(key: DownloadKey, onlyAttempt: String?) = lifecycle.withLock {
        val removed =
            store.write {
                val row = download(key) ?: return@write null
                if (
                    onlyAttempt != null &&
                        (row.attempt != onlyAttempt || row.state != DownloadStatus.Downloading)
                ) {
                    return@write null
                }
                downloadQueries.remove(row.id)
                row
            } ?: return@withLock
        if (removed.state == DownloadStatus.Downloaded) files.discard(checkNotNull(removed.attempt))
        if (
            removed.state == DownloadStatus.Downloading &&
                progress.value?.attempt == removed.attempt
        ) {
            progress.value = null
            activeJob?.cancel()
        }
    }

    /** Hides only a complete copy, returning its files to discard after the caller commits. */
    internal fun removeDownloadedInTransaction(db: KomaDatabase, key: DownloadKey): String? =
        with(db) {
            val row = download(key)?.takeIf { it.state == DownloadStatus.Downloaded } ?: return null
            downloadQueries.remove(row.id)
            checkNotNull(row.attempt)
        }

    internal suspend fun discardRemovedCopy(attempt: String) = lifecycle.withLock {
        // A reader that looked up the old row can finish taking its lease first.
        files.discard(attempt)
    }

    internal suspend fun localPages(key: DownloadKey): DownloadFiles.Lease? = lifecycle.withLock {
        val row = store.read { download(key) } ?: return@withLock null
        if (row.state != DownloadStatus.Downloaded) return@withLock null
        files.lease(checkNotNull(row.attempt), checkNotNull(row.page_count).toInt())
    }

    fun requestWork() = schedule()

    internal suspend fun reconcileOnLaunch() {
        prepare()
        if (store.read { downloadQueries.firstWaiting().executeAsOneOrNull() } != null)
            requestWork()
    }

    private suspend fun prepare() = lifecycle.withLock {
        if (!prepared) {
            val published = store.write {
                downloadQueries.restore()
                downloadQueries.published().executeAsList().toSet()
            }
            files.cleanUnpublished(published)
            prepared = true
        }
    }

    internal suspend fun drain(connected: () -> Boolean = { true }): Boolean = worker.withLock {
        prepare()
        while (connected()) {
            when (runNext(connected)) {
                DrainStep.Empty -> return@withLock true
                DrainStep.Interrupted -> return@withLock false
                DrainStep.Continue -> currentCoroutineContext().ensureActive()
            }
        }
        false
    }

    private enum class DrainStep {
        Empty,
        Interrupted,
        Continue,
    }

    private suspend fun runNext(connected: () -> Boolean): DrainStep = supervisorScope {
        val attempt = UUID.randomUUID().toString()
        val (row, transfer) =
            lifecycle.withLock {
                val next =
                    store.write {
                        downloadQueries.firstWaiting().executeAsOneOrNull()?.also {
                            downloadQueries.claim(attempt, it.id)
                        }
                    } ?: return@supervisorScope DrainStep.Empty
                val report = ChapterDownloadProgress(attempt, next.request)
                val transfer = async(start = CoroutineStart.LAZY) { fetch(report) }
                activeJob = transfer
                progress.value = report
                next to transfer
            }
        var published = false
        try {
            val pages =
                try {
                    transfer.await()
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    // The request can fail before WorkManager notices the lost network.
                    if (!connected()) return@supervisorScope DrainStep.Interrupted
                    null
                }
            lifecycle.withLock {
                if (pages == null) files.discard(attempt)
                val context = currentCoroutineContext()
                published = store.write {
                    context.ensureActive()
                    val current = download(row.key)
                    if (
                        current?.attempt != attempt || current.state != DownloadStatus.Downloading
                    ) {
                        return@write false
                    }
                    if (pages == null) downloadQueries.fail(row.id, attempt)
                    else downloadQueries.advance(pages.toLong(), row.id, attempt)
                    pages != null
                }
            }
        } finally {
            withContext(NonCancellable) {
                transfer.cancelAndJoin()
                lifecycle.withLock {
                    if (!published) files.discard(attempt)
                    if (progress.value?.attempt == attempt) progress.value = null
                    activeJob = null
                    store.write { downloadQueries.restore() }
                }
            }
        }
        DrainStep.Continue
    }

    private suspend fun fetch(report: ChapterDownloadProgress): Int {
        val request = report.request
        val source = source(request.key.source) ?: throw IOException("Source unavailable.")
        val chapter =
            SChapter.create().apply {
                url = request.key.chapterUrl
                name = request.chapterName
                chapter_number = request.chapterNumber?.toFloat() ?: -1f
                scanlator = request.scanlator
                date_upload = request.uploaded
            }
        val pages = source.getPageList(chapter)
        if (pages.isEmpty()) throw IOException("Chapter has no pages.")
        val directory = files.stage(report.attempt)
        progressFor(report.copy(totalPages = pages.size))
        pages.forEachIndexed { index, page ->
            currentCoroutineContext().ensureActive()
            source.withMihonImage(page) { response ->
                directory.resolve(index.toString()).sink().buffer().use { output ->
                    if (output.writeAll(response.body.source()) == 0L)
                        throw IOException("Page is empty.")
                }
            }
            progressFor(report.copy(storedPages = index + 1, totalPages = pages.size))
        }
        return pages.size
    }

    private suspend fun progressFor(report: ChapterDownloadProgress) = lifecycle.withLock {
        if (progress.value?.attempt == report.attempt) progress.value = report
    }
}

private fun KomaDatabase.download(key: DownloadKey): Download? =
    downloadQueries.entry(key.source, key.mangaUrl, key.chapterUrl).executeAsOneOrNull()

private fun KomaDatabase.append(request: DownloadRequest) =
    with(request) {
        downloadQueries.append(
            key.source,
            key.mangaUrl,
            key.chapterUrl,
            title,
            chapterName,
            chapterNumber,
            scanlator,
            uploaded,
        )
    }

private val Download.state: DownloadStatus
    get() = DownloadStatus.valueOf(status)
private val Download.key: DownloadKey
    get() = DownloadKey(source, manga_url, chapter_url)

private val Download.request: DownloadRequest
    get() =
        DownloadRequest(
            key,
            title,
            chapter_name,
            chapter_number,
            scanlator,
            uploaded,
        )
