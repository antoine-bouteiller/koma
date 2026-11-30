package app.koma.data

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import app.cash.sqldelight.paging3.QueryPagingSource
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.Flow

/**
 * The unread count, next chapter URL, last match result, and whether the stored details say on
 * hiatus, of a title in the library.
 */
data class Badge(val unread: Int, val next: String?, val unmatched: Boolean, val hiatus: Boolean)

/** A chapter a refetch found on [media], at [foundAt] (epoch ms). */
data class NewChapter(val media: Media, val url: String, val name: String, val foundAt: Long)

internal class LibraryChapters(
    private val store: Store,
    private val backend: BackendId,
    private val work: CoroutineContext,
) {
    val badges: Flow<Map<MediaRef, Badge>> =
        store.watch({ listOf(chapterQueries.badges(backend.name)) }) {
            chapterQueries.badges(backend.name).executeAsList().associate { row ->
                MediaRef(backend, row.media_id) to
                    Badge(row.unread.toInt(), row.next_url, row.unmatched, row.hiatus)
            }
        }

    fun newChapters(): Flow<PagingData<NewChapter>> =
        Pager(
                PagingConfig(
                    pageSize = 20,
                    initialLoadSize = 20,
                    enablePlaceholders = false,
                    maxSize = 100,
                )
            ) {
                val chapters = store.read { chapterQueries }
                QueryPagingSource(
                    countQuery = chapters.countUpdates(backend.name),
                    transacter = chapters,
                    context = work,
                    queryProvider = { limit, offset ->
                        chapters.updates(backend.name, limit, offset) {
                            foundAt,
                            url,
                            name,
                            backend,
                            id,
                            title,
                            cover,
                            kind,
                            score,
                            adult,
                            longStrip ->
                            NewChapter(
                                mediaOf(backend, id, title, cover, kind, score, adult, longStrip),
                                url,
                                name,
                                foundAt,
                            )
                        }
                    },
                )
            }
            .flow
}
