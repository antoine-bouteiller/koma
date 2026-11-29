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
import kotlinx.coroutines.launch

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

    init {
        load()
    }

    fun choose(mode: ReadingMode) {
        screen.value = screen.value.copy(mode = mode)
        writes.launch { reader.setMode(session.ref, mode) }
    }

    /**
     * Pages past the chapter's end or start: the next chapter's first page, or the previous's last.
     */
    fun cross(forward: Boolean): Boolean = go(forward, if (forward) 0 else Int.MAX_VALUE)

    /** Opens the next or previous chapter where the user left it. */
    fun skip(forward: Boolean) {
        go(forward, null)
    }

    private fun go(forward: Boolean, page: Int?): Boolean {
        val next = screen.value.chapter?.neighbor(forward) ?: return false
        openingPage = page
        screen.value = ReaderState(next.url, mode = screen.value.mode)
        load()
        return true
    }

    fun load() {
        if (loading?.isActive == true) return
        screen.value = screen.value.copy(loading = true, failed = false)
        loading =
            viewModelScope.launch(container.work) {
                try {
                    val mode = screen.value.mode ?: reader.mode(session.ref)
                    val chapter = reader.open(session.ref, screen.value.url)
                    val pages = reader.pages(chapter)
                    val position =
                        if (pages.isEmpty()) 0
                        else
                            (openingPage
                                    ?: reader.position(
                                        session,
                                        chapter.source.id,
                                        chapter.chapter.url,
                                    )
                                    ?: 0)
                                .coerceIn(pages.indices)
                    screen.value =
                        ReaderState(
                            chapter.chapter.url,
                            mode,
                            chapter,
                            pages,
                            page = position,
                            loading = false,
                        )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    screen.value = screen.value.copy(loading = false, failed = true)
                }
            }
    }

    fun shown(chapter: ReaderChapter, page: Int) {
        if (
            chapter !== screen.value.chapter ||
                page != screen.value.pages.lastIndex ||
                !finished.add(chapter)
        )
            return
        val before = positionTail
        // Finish outlives the screen; only prior local positions are awaited, never its network
        // flush.
        writes.launch {
            before?.join()
            reader.finish(
                session,
                chapter.source.id,
                chapter.chapter.url,
                chapter.chapter.chapter_number,
            )
        }
    }

    fun visible(page: Int) {
        val chapter = screen.value.chapter ?: return
        screen.value = screen.value.copy(page = page)
        val before = positionTail
        positionTail = writes.launch {
            before?.join()
            if (chapter !in finished)
                reader.savePosition(session, chapter.source.id, chapter.chapter.url, page)
        }
    }
}

/** The chapter read after this one when [forward], else before; reading runs up the shown list. */
fun ReaderChapter.neighbor(forward: Boolean): SChapter? {
    val index = shownChapters.indexOfFirst { it.url == chapter.url }
    return shownChapters.getOrNull(index + if (forward) -1 else 1)
}
