package app.koma.history

import app.koma.data.Read
import java.time.Instant
import java.time.LocalDate
import kotlin.math.floor

internal sealed interface HistoryItem {
    data class Day(val date: LocalDate, val at: Instant) : HistoryItem

    data class Chapters(val read: Read, val date: LocalDate, val at: Instant) : HistoryItem
}

private fun number(chapter: Double): String =
    if (chapter == floor(chapter)) chapter.toLong().toString() else chapter.toString()

internal fun chapterLabel(from: Double?, to: Double): String =
    if (to - (from ?: 0.0) <= 1) "Ch. ${number(to)}"
    else "Ch. ${floor(from ?: 0.0).toLong() + 1}–${number(to)}"
