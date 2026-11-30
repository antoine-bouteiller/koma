package app.koma.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.koma.AppContainer
import app.koma.data.MediaRef
import app.koma.data.ReaderChapter
import app.koma.data.ReadingMode
import eu.kanade.tachiyomi.source.model.SChapter
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReaderViewModel(private val container: AppContainer, ref: MediaRef, chapterUrl: String) :
    ViewModel() {
    private val reader = container.reader
    private val session = reader.begin(ref)
    private val screen = MutableStateFlow(ReaderState(chapterUrl))
    val state = screen.asStateFlow()
    val title =
        container.media
            .media(ref)
            .map { it?.title.orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")
    private val writes = CoroutineScope(SupervisorJob() + container.work)
    private var positionTail: Job? = null
    private val finished = ConcurrentHashMap.newKeySet<ReaderChapter>()
    private var openingPage: Int? = null
    private var loading: Job? = null
    private var following: Job? = null

    init {
        load()
    }

    override fun onCleared() {
        session.close()
    }

    fun choose(mode: ReadingMode) {
        screen.value = screen.value.copy(mode = mode)
        writes.launch { reader.setMode(session.ref, mode) }
    }

    /** Pages back past the first chapter shown, to the previous chapter's last page. */
    fun crossBack(): Boolean =
        go(screen.value.chapters.firstOrNull()?.chapter, false, Int.MAX_VALUE)

    /** Opens the next or previous chapter where the user left it. */
    fun skip(forward: Boolean) {
        go(screen.value.chapter, forward, null)
    }

    private fun go(from: ReaderChapter?, forward: Boolean, page: Int?): Boolean {
        val next = from?.neighbor(forward) ?: return false
        openingPage = page
        following?.cancel()
        screen.value = ReaderState(next.url, mode = screen.value.mode)
        load()
        return true
    }

    fun load() {
        if (loading?.isActive == true) return
        screen.value = screen.value.copy(loading = true, failed = false)
        loading = viewModelScope.launch {
            try {
                screen.value =
                    withContext(container.work) {
                        val chapter = reader.open(session.ref, screen.value.url)
                        val pages = reader.pages(chapter, session)
                        val mode =
                            screen.value.mode
                                ?: reader.mode(
                                    session.ref,
                                    offline = pages.firstOrNull()?.localFile != null,
                                )
                        val position =
                            if (pages.isEmpty()) 0
                            else
                                (openingPage ?: reader.position(session, chapter) ?: 0).coerceIn(
                                    pages.indices
                                )
                        ReaderState(
                            chapter.chapter.url,
                            mode,
                            listOf(LoadedChapter(chapter, pages)),
                            page = position,
                            loading = false,
                        )
                    }
                preload()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                screen.value = screen.value.copy(loading = false, failed = true)
            }
        }
    }

    /** Retries loading the chapter after the last shown. */
    fun retryFollowing() {
        screen.update { it.copy(followingFailed = false) }
        preload()
    }

    /**
     * Loads the chapter after the last shown while no page follows the current chapter, so reading
     * runs on into it without a pause.
     */
    private fun preload() {
        val state = screen.value
        if (following?.isActive == true || state.followingFailed || state.pages.isEmpty()) return
        if (state.chapters.drop(state.current + 1).any { it.pages.isNotEmpty() }) return
        val last = state.chapters.last()
        val next = last.chapter.neighbor(true) ?: return
        following = viewModelScope.launch {
            val chapter = last.chapter.copy(chapter = next)
            try {
                val pages = withContext(container.work) { reader.pages(chapter, session) }
                screen.update {
                    if (it.chapters.lastOrNull() !== last) it
                    else it.copy(chapters = it.chapters + LoadedChapter(chapter, pages))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                screen.update {
                    if (it.chapters.lastOrNull() !== last) it else it.copy(followingFailed = true)
                }
            }
            following = null
            // A chapter without pages leaves nothing to read after the current one.
            preload()
        }
    }

    fun shown(chapter: LoadedChapter, page: Int) {
        if (
            !session.isOpen ||
                chapter !in screen.value.chapters ||
                page != chapter.pages.lastIndex ||
                !finished.add(chapter.chapter)
        )
            return
        val before = positionTail
        // Finish outlives the screen; only prior local positions are awaited, never its network
        // flush.
        writes.launch {
            before?.join()
            reader.finish(session, chapter.chapter, recordedWhileOpen = true)
        }
    }

    /** Page [page] of the [index]th chapter shown is the one read. */
    fun visible(index: Int, page: Int) {
        val chapter = screen.value.chapters.getOrNull(index)?.chapter ?: return
        screen.update { it.copy(url = chapter.chapter.url, current = index, page = page) }
        preload()
        val before = positionTail
        positionTail = writes.launch {
            before?.join()
            if (chapter !in finished) reader.savePosition(session, chapter, page)
        }
    }
}

/** The chapter read after this one when [forward], else before; reading runs up the shown list. */
fun ReaderChapter.neighbor(forward: Boolean): SChapter? {
    val index = shownChapters.indexOfFirst { it.url == chapter.url }
    return shownChapters.getOrNull(index + if (forward) -1 else 1)
}
