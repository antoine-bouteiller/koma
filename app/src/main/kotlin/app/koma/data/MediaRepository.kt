package app.koma.data

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.encodeToString

internal fun KomaDatabase.upsert(media: Media) {
    if (canonical(media.ref) != media.ref) return
    mediaQueries.upsert(
        media.ref.backend.name,
        media.ref.id,
        media.title,
        media.cover,
        media.kind.name,
        media.score,
        if (media.adult) 1 else 0,
        if (media.longStrip) 1 else 0,
    )
}

internal fun mediaOf(
    backend: String,
    id: String,
    title: String,
    cover: String,
    kind: String,
    score: Double?,
    adult: Long,
    longStrip: Long,
) =
    Media(
        MediaRef(BackendId.valueOf(backend), id),
        title,
        cover,
        Kind.entries.find { it.name == kind } ?: Kind.Other,
        score,
        adult != 0L,
        longStrip != 0L,
    )

/** A sampled cover's ARGB seed; null when the cover has no suitable color. */
data class CoverColors(val cover: String, val seed: Int?)

/** Public media data: stored across sign-outs, looked up once. */
class MediaRepository(private val store: Store, private val backend: Backend) {
    /** Null until stored. */
    fun media(ref: MediaRef): Flow<Media?> {
        val query = { db: KomaDatabase ->
            val target = db.canonical(ref)
            db.mediaQueries.one(target.backend.name, target.id) {
                backend,
                id,
                title,
                cover,
                kind,
                score,
                adult,
                longStrip,
                _,
                _,
                _,
                _,
                _ ->
                mediaOf(backend, id, title, cover, kind, score, adult, longStrip)
            }
        }
        return store.watch({
            listOf(query(this), mediaReplacementQueries.survivor(ref.backend.name, ref.id))
        }) {
            query(this).executeAsOneOrNull()
        }
    }

    /** The backend's details of [ref], null until fetched. Only [refresh] fetches them again. */
    fun details(ref: MediaRef): Flow<MediaDetails?> {
        val query = { db: KomaDatabase ->
            val target = db.canonical(ref)
            db.mediaQueries.details(target.backend.name, target.id)
        }
        return store.watch({
            listOf(query(this), mediaReplacementQueries.survivor(ref.backend.name, ref.id))
        }) {
            query(this).executeAsOneOrNull()?.details?.let(::decodeDetails)
        }
    }

    /** Fetches and stores the details of [ref], unless they are stored. */
    suspend fun loadDetails(ref: MediaRef): MediaDetails {
        val target = store.read { canonical(ref) }
        store
            .read { storedDetails(target) }
            ?.let {
                return it
            }
        val details = backend.details(target)
        val current = store.write {
            val current = canonical(target)
            if (current == target) {
                if (mediaQueries.one(target.backend.name, target.id).executeAsOneOrNull() == null)
                    upsert(details.media.copy(ref = target))
                mediaQueries.putDetails(
                    json.encodeToString(details),
                    target.backend.name,
                    target.id,
                )
            }
            current
        }
        return if (current == target) details else loadDetails(current)
    }

    /** Null until this title's cover has been sampled successfully. */
    fun coverColors(ref: MediaRef): CoverColors? = store.read {
        val target = canonical(ref)
        mediaQueries.colors(target.backend.name, target.id).executeAsOneOrNull()?.let { row ->
            row.color_cover?.let { CoverColors(it, row.color_seed?.toInt()) }
        }
    }

    suspend fun cacheCoverColors(ref: MediaRef, colors: CoverColors) {
        store.write {
            val target = canonical(ref)
            if (target != ref && storedDetails(target)?.media?.cover != colors.cover) return@write
            mediaQueries.cacheColors(
                colors.cover,
                colors.seed?.toLong(),
                target.backend.name,
                target.id,
            )
        }
    }

    /** Looks up the refs not stored yet. Those the backend does not answer are marked gone. */
    suspend fun cache(refs: Collection<MediaRef>) {
        val missing = store.read {
            val known = mediaQueries.ids(backend.id.name).executeAsList().toSet()
            refs
                .map { canonical(it) }
                .filter { it.backend == backend.id && it.id !in known }
                .distinct()
        }
        if (missing.isEmpty()) return
        val found = backend.media(missing).associateBy { it.ref }
        store.write {
            for (ref in missing) {
                val media = found[ref]
                if (media != null) upsert(media)
                else {
                    upsert(Media(ref, "", "", Kind.Other, null, false, false))
                    mediaQueries.markGone(ref.backend.name, ref.id)
                }
            }
        }
    }

    /**
     * Asks the backend again for [ref]'s details, library entry and reading direction (a long strip
     * has none) and stores them together, or nothing when any request fails. A replaced title is
     * merged into its survivor only once the survivor's own requests have answered, whatever the
     * old title's did.
     */
    suspend fun refresh(ref: MediaRef) = refresh(ref, store.generation, emptyList())

    private suspend fun refresh(ref: MediaRef, generation: Int, merged: List<MediaRef>) {
        val target = store.read { canonical(ref) }
        val longStrip = store.read {
            mediaQueries.one(target.backend.name, target.id).executeAsOneOrNull()?.long_strip ==
                1L || storedDetails(target)?.media?.longStrip == true
        }
        // A request failing must not hide a replacement: only its own await throws.
        val fetched = supervisorScope {
            val replacement = async { backend.replacements(listOf(target))[target] }
            val details = async { backend.details(target) }
            val entry = async { backend.entry(target) }
            val direction = async {
                // The collection lookup needs the title's current original language.
                if (longStrip || details.await().media.longStrip) null
                else backend.readingDirection(target)
            }
            val survivor = replacement.await()?.takeIf { it != target }
            if (survivor != null) {
                details.cancel()
                entry.cancel()
                direction.cancel()
                Fetched(survivor, null, null, null)
            } else Fetched(null, details.await(), entry.await(), direction.await())
        }
        fetched.survivor?.let {
            return refresh(it, generation, merged + target)
        }
        val fresh = checkNotNull(fetched.details)
        val current = store.write {
            val current = canonical(target)
            if (current != target) return@write current
            merged.filter { it != target }.forEach { replaceMedia(it, target) }
            upsert(fresh.media.copy(ref = target))
            mediaQueries.putDetails(json.encodeToString(fresh), target.backend.name, target.id)
            if (!longStrip && !fresh.media.longStrip)
                mediaQueries.setDirection(
                    fetched.direction?.name ?: "Unknown",
                    target.backend.name,
                    target.id,
                )
            if (generation == store.generation) storeEntry(target, fetched.entry)
            target
        }
        if (current != target) refresh(current, generation, merged)
    }
}

private class Fetched(
    val survivor: MediaRef?,
    val details: MediaDetails?,
    val entry: ListEntry?,
    val direction: ReadingDirection?,
)

private fun KomaDatabase.storedDetails(target: MediaRef): MediaDetails? =
    mediaQueries
        .details(target.backend.name, target.id)
        .executeAsOneOrNull()
        ?.details
        ?.let(::decodeDetails)

private fun decodeDetails(text: String): MediaDetails? =
    try {
        json.decodeFromString<MediaDetails>(text)
    } catch (_: IllegalArgumentException) {
        null
    }
