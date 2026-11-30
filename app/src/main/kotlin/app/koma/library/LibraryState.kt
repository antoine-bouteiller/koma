package app.koma.library

import app.koma.data.Badge
import app.koma.data.Kind
import app.koma.data.Library
import app.koma.data.ListStatus
import app.koma.data.MediaRef

/**
 * [unread] counts the chapters its title screen shows unread. [unmatched] when no source bound it
 * on its last search. [next] is the URL of its next chapter to read, if any. [hiatus] when its
 * publication is on hiatus.
 */
data class Manga(
    val ref: MediaRef,
    val title: String,
    val cover: String,
    val unread: Int = 0,
    val unmatched: Boolean = false,
    val next: String? = null,
    val hiatus: Boolean = false,
)

/** A tab of the library, in [Library.items]' order. */
data class Shelf(val id: String, val title: String, val items: List<Manga>)

private class ShelfRule(val id: String, val title: String, val statuses: Set<ListStatus>)

private val SHELVES =
    listOf(
        ShelfRule("reading", "Reading", setOf(ListStatus.Reading, ListStatus.Rereading)),
        ShelfRule("later", "Later", setOf(ListStatus.Planning, ListStatus.Paused)),
        ShelfRule("archived", "Archived", setOf(ListStatus.Completed, ListStatus.Dropped)),
    )

/** Each shelf of [library], in its order, without novels. */
fun shelves(library: Library, badges: Map<MediaRef, Badge>): List<Shelf> {
    val shown = library.items.filter { it.media.kind != Kind.Novel }
    return SHELVES.map { rule ->
        Shelf(
            rule.id,
            rule.title,
            shown
                .filter { it.status in rule.statuses }
                .map {
                    val badge = badges[it.media.ref]
                    Manga(
                        it.media.ref,
                        it.media.title,
                        it.media.cover,
                        badge?.unread ?: 0,
                        badge?.unmatched ?: false,
                        badge?.next,
                        badge?.hiatus ?: false,
                    )
                },
        )
    }
}

/** The library screen once signed in. */
sealed interface LibraryState {
    /** Never synced, and the last sync failed. */
    data object Failed : LibraryState

    /** Never synced. */
    data object Loading : LibraryState

    data class Shelves(val shelves: List<Shelf>, val refreshing: Boolean) : LibraryState
}

fun libraryState(
    library: Library,
    badges: Map<MediaRef, Badge>,
    syncing: Boolean,
    failed: Boolean,
): LibraryState =
    when {
        !library.synced && failed -> LibraryState.Failed
        !library.synced -> LibraryState.Loading
        else -> LibraryState.Shelves(shelves(library, badges), refreshing = syncing)
    }

/** An empty shelf's title and what will show up there. */
fun emptyShelf(id: String, backend: String): Pair<String, String> =
    when (id) {
        "later" -> "Nothing for later" to "Your planned and paused titles show up here."
        "archived" -> "Nothing archived" to "Your completed and dropped titles show up here."
        else -> "Your library is empty" to "The titles you track on $backend show up here."
    }
