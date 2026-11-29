package app.koma.updates

import androidx.paging.PagingData
import androidx.paging.insertSeparators
import androidx.paging.map
import app.koma.data.MediaRef
import app.koma.data.NewChapter
import app.koma.ui.formatDay
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal sealed interface UpdatesItem {
    val id: String

    data class Day(override val id: String, val at: Instant) : UpdatesItem

    data class Chapter(
        override val id: String,
        val ref: MediaRef,
        val title: String,
        val cover: String,
        val chapter: String,
        val foundAt: Instant,
    ) : UpdatesItem
}

internal data class UpdatesTime(val now: Instant, val zone: ZoneId, val lastUpdated: String?) {
    fun label(day: UpdatesItem.Day): String = formatDay(day.at, now, zone, Locale.getDefault())
}

/** Day headers follow the same boundaries when chapters on that day span multiple pages. */
internal fun PagingData<NewChapter>.withDayHeaders(zone: ZoneId): PagingData<UpdatesItem> =
    map {
            UpdatesItem.Chapter(
                id = "${it.media.ref.id}:${it.url}",
                ref = it.media.ref,
                title = it.media.title,
                cover = it.media.cover,
                chapter = it.name,
                foundAt = Instant.ofEpochMilli(it.foundAt),
            )
        }
        .insertSeparators { before, after ->
            if (after == null) return@insertSeparators null
            val day = after.foundAt.atZone(zone).toLocalDate()
            if (before?.foundAt?.atZone(zone)?.toLocalDate() == day) null
            else UpdatesItem.Day("day-$day", after.foundAt)
        }
