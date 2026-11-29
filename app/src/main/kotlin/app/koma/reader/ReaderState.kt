package app.koma.reader

import app.koma.data.ReaderChapter
import app.koma.data.ReaderPage
import app.koma.data.ReadingMode

/** A chapter whose page list loaded. */
class LoadedChapter(val chapter: ReaderChapter, val pages: List<ReaderPage>)

data class ReaderState(
    val url: String,
    val mode: ReadingMode? = null,
    /** The chapters shown in a row since the reader opened the first, in reading order. */
    val chapters: List<LoadedChapter> = emptyList(),
    /** Which of [chapters] is being read. */
    val current: Int = 0,
    val page: Int = 0,
    val loading: Boolean = true,
    val failed: Boolean = false,
    /** The chapter after the last of [chapters] failed to load. */
    val followingFailed: Boolean = false,
) {
    val chapter: ReaderChapter?
        get() = chapters.getOrNull(current)?.chapter

    val pages: List<ReaderPage>
        get() = chapters.getOrNull(current)?.pages.orEmpty()
}
