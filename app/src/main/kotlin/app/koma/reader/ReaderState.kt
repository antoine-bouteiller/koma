package app.koma.reader

import app.koma.data.ReaderChapter
import app.koma.data.ReaderPage
import app.koma.data.ReadingMode

data class ReaderState(
    val url: String,
    val mode: ReadingMode? = null,
    val chapter: ReaderChapter? = null,
    val pages: List<ReaderPage> = emptyList(),
    val page: Int = 0,
    val loading: Boolean = true,
    val failed: Boolean = false,
)
