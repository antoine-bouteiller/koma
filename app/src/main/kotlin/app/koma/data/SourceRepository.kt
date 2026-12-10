package app.koma.data

import app.koma.source.CatalogSource
import app.koma.source.normalize
import app.koma.source.variants
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The source manga behind a media: [source] is Mihon's `Source.id`. */
data class Binding(val source: Long, val mangaUrl: String, val title: String)

internal fun KomaDatabase.isCurrentBinding(target: MediaRef, binding: Binding): Boolean =
    bindingQueries.one(target.backend.name, target.id, ::Binding).executeAsOneOrNull()?.let {
        it.source == binding.source && it.mangaUrl == binding.mangaUrl
    } == true

internal fun KomaDatabase.shownChapters(
    target: MediaRef,
    chapters: List<SChapter>,
): List<SChapter> {
    val excluded =
        excludedScanlatorQueries.excluded(target.backend.name, target.id).executeAsList().toSet()
    return withoutOutdatedParts(chapters).filter { it.scanlator !in excluded }
}

internal fun KomaDatabase.storedChapters(binding: Binding): List<SChapter> =
    chapterQueries
        .stored(binding.source, binding.mangaUrl) { url, name, scanlator, number, uploaded ->
            SChapter.create().apply {
                this.url = url
                this.name = name
                this.scanlator = scanlator
                chapter_number = number?.toFloat() ?: -1f
                date_upload = uploaded
            }
        }
        .executeAsList()

/** A source manga the user may bind a media to. */
data class Candidate(val source: Long, val sourceName: String, val manga: SManga)

/**
 * Finds and keeps the source manga behind each media. Source members throw any exception on a
 * failed request.
 */
class SourceRepository(
    private val store: Store,
    private val sources: List<CatalogSource>,
    private val clock: Clock,
    private val downloads: DownloadRepository? = null,
) {
    // A source refuses a second chapter load of one manga while the first runs, even from another
    // screen: a title reopened as it closes asks again before the closing screen's load ends.
    private val loads = ConcurrentHashMap<Pair<Long, String>, Mutex>()

    /** Null until bound. */
    fun binding(ref: MediaRef): Flow<Binding?> {
        val query = { db: KomaDatabase ->
            val target = db.canonical(ref)
            db.bindingQueries.one(target.backend.name, target.id, ::Binding)
        }
        return store.watch({
            listOf(query(this), mediaReplacementQueries.survivor(ref.backend.name, ref.id))
        }) {
            query(this).executeAsOneOrNull()
        }
    }

    /**
     * The stored binding, else the first source manga a source proves or matches by title, which is
     * stored. Null when no source answers one, which marks the media unmatched until a binding is
     * stored; a failed request throws and stores nothing.
     */
    suspend fun resolve(details: MediaDetails): Binding? {
        val ref = details.media.ref
        store
            .read {
                val target = canonical(ref)
                bindingQueries.one(target.backend.name, target.id, ::Binding).executeAsOneOrNull()
            }
            ?.let {
                return it
            }
        for (catalog in ordered()) {
            val manga = find(catalog, details) ?: continue
            val binding = Binding(catalog.source.id, manga.url, manga.title)
            return store.write {
                val target = canonical(ref)
                bindingQueries.one(target.backend.name, target.id, ::Binding).executeAsOneOrNull()
                    ?: binding.also { put(target, it) }
            }
        }
        return store.write {
            val target = canonical(ref)
            bindingQueries
                .one(target.backend.name, target.id, ::Binding)
                .executeAsOneOrNull()
                .also {
                    if (it == null) bindingQueries.unmatch(target.backend.name, target.id)
                }
        }
    }

    /** Each source's search hits for the media's title; a source whose search fails is left out. */
    suspend fun candidates(details: MediaDetails): List<Candidate> =
        ordered().flatMap { catalog ->
            val source = catalog.source
            val hits =
                try {
                    source.getSearchManga(1, details.media.title, FilterList()).mangas
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            hits.map { Candidate(source.id, source.name, it) }
        }

    /** Replaces any binding of [ref]. */
    suspend fun bind(ref: MediaRef, candidate: Candidate) {
        val binding = Binding(candidate.source, candidate.manga.url, candidate.manga.title)
        store.write { put(ref, binding) }
    }

    /**
     * The chapters of [binding]'s manga: the stored ones, else fetched from the source and stored.
     * [refresh] fetches them even when stored. One load of a manga at a time. Null when Koma no
     * longer lists its source.
     */
    suspend fun chapters(binding: Binding, refresh: Boolean = false): List<SChapter>? =
        load(binding, refresh)?.chapters

    /**
     * Loads [binding]'s chapters as [chapters] does, and answers those the fetch found missing from
     * the stored list, which are stored as found: none when nothing was fetched, nor on the manga's
     * first fetch.
     */
    suspend fun newChapters(binding: Binding, refresh: Boolean): List<SChapter>? =
        newChapters(binding, refresh, store.generation)

    /** Use the generation of the library update, which may have suspended before this fetch. */
    internal suspend fun newChapters(
        binding: Binding,
        refresh: Boolean,
        generation: Int,
    ): List<SChapter>? = load(binding, refresh, generation)?.found

    internal suspend fun newChapters(
        ref: MediaRef,
        binding: Binding,
        refresh: Boolean,
        generation: Int,
    ): List<SChapter>? = load(binding, refresh, generation, ref)?.found

    internal suspend fun refreshChapters(
        ref: MediaRef,
        binding: Binding,
        generation: Int,
    ): List<SChapter>? = load(binding, refresh = true, generation, ref)?.chapters

    /** Whether [binding]'s chapter list is stored. */
    fun listed(binding: Binding): Boolean = store.read {
        chapterQueries.listed(binding.source, binding.mangaUrl).executeAsOne() > 0
    }

    /** The stored id for this chapter, null if the manga does not list it. */
    fun chapterId(binding: Binding, url: String): Long? = store.read {
        chapterQueries.idFor(binding.source, binding.mangaUrl, url).executeAsOneOrNull()
    }

    private class Loaded(val chapters: List<SChapter>, val found: List<SChapter>)

    private suspend fun load(
        binding: Binding,
        refresh: Boolean,
        generation: Int = store.generation,
        ref: MediaRef? = null,
    ): Loaded? {
        val source = source(binding.source) ?: return null
        val load = loads.computeIfAbsent(binding.source to binding.mangaUrl) { Mutex() }
        return load.withLock {
            if (!refresh)
                stored(binding)?.let {
                    return@withLock Loaded(it, emptyList())
                }
            val manga =
                SManga.create().apply {
                    url = binding.mangaUrl
                    title = binding.title
                }
            val chapters =
                source
                    .getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
                    .chapters
                    .distinctBy { it.url }
            val (changes, added) =
                store.write {
                    val current = generation == store.generation
                    val changes = put(binding, chapters, markFound = current)
                    val added =
                        current &&
                            ref != null &&
                            changes.found.isNotEmpty() &&
                            enqueueNewChapters(canonical(ref), binding, chapters, changes.found)
                    changes to (added || changes.queuedReplacement)
                }
            if (changes.removedCopies.isNotEmpty() || added) {
                withContext(NonCancellable) {
                    changes.removedCopies.forEach { downloads?.discardRemovedCopy(it) }
                    if (added) downloads?.requestWork()
                }
            }
            Loaded(chapters, changes.found)
        }
    }

    private fun KomaDatabase.enqueueNewChapters(
        target: MediaRef,
        binding: Binding,
        chapters: List<SChapter>,
        found: List<SChapter>,
    ): Boolean {
        val downloads = downloads ?: return false
        if (!downloadSettings().autoDownloadNew || !isCurrentBinding(target, binding)) return false
        if (libraryEntryQueries.entry(target.backend.name, target.id).executeAsOneOrNull() == null)
            return false
        val progress = storedProgress(target)
        val newUrls = found.mapTo(mutableSetOf()) { it.url }
        val requests =
            shownChapters(target, chapters)
                .asReversed()
                .filter {
                    it.url in newUrls && !isChapterRead(chapterNumber(it.chapter_number), progress)
                }
                .map { DownloadRequest(binding, it) }
        return downloads.enqueueInTransaction(this, requests)
    }

    private fun stored(binding: Binding): List<SChapter>? = store.read {
        if (listed(binding)) storedChapters(binding) else null
    }

    /** The scanlators whose chapters [ref]'s title hides. */
    fun excludedScanlators(ref: MediaRef): Flow<Set<String>> {
        val query = { db: KomaDatabase ->
            val target = db.canonical(ref)
            db.excludedScanlatorQueries.excluded(target.backend.name, target.id)
        }
        return store.watch({
            listOf(query(this), mediaReplacementQueries.survivor(ref.backend.name, ref.id))
        }) {
            query(this).executeAsList().toSet()
        }
    }

    /** Shows or hides the chapters of [scanlator] on [ref]'s title. */
    suspend fun showScanlator(ref: MediaRef, scanlator: String, shown: Boolean) = store.write {
        val target = canonical(ref)
        if (shown) excludedScanlatorQueries.show(target.backend.name, target.id, scanlator)
        else excludedScanlatorQueries.hide(target.backend.name, target.id, scanlator)
    }

    /** How many sources Koma lists. */
    val count: Int
        get() = sources.size

    /** Null when Koma no longer lists the source. */
    fun source(id: Long): HttpSource? = sources.firstOrNull { it.source.id == id }?.source

    /** The user's preferred sources first, then the others in the order Koma lists them. */
    private fun ordered(): List<CatalogSource> {
        val preferred = store.read { bindingQueries.preferred().executeAsList() }
        return sources.sortedBy { catalog ->
            preferred.indexOf(catalog.source.id).takeIf { it >= 0 } ?: preferred.size
        }
    }

    private suspend fun find(catalog: CatalogSource, details: MediaDetails): SManga? {
        catalog.finder?.let {
            return it.find(details)
        }
        val titles = variants(details)
        val wanted = titles.map(::normalize).toSet()
        for (variant in titles) {
            val hits = catalog.source.getSearchManga(1, variant, FilterList()).mangas
            hits
                .firstOrNull { normalize(it.title) in wanted }
                ?.let {
                    return it
                }
        }
        return null
    }

    private class ChapterChanges(
        val found: List<SChapter>,
        val queuedReplacement: Boolean,
        val removedCopies: List<String>,
    )

    /**
     * A new URL taking over a dropped chapter's row is not a discovery, nor is a chapter already
     * read or whose number the manga already lists.
     */
    private fun KomaDatabase.put(
        binding: Binding,
        chapters: List<SChapter>,
        markFound: Boolean,
    ): ChapterChanges {
        val manga = ensureManga(binding)
        val stored = chapterQueries.known(manga).executeAsList()
        val known = stored.associateByTo(mutableMapOf()) { it.url }
        // Sources relist a chapter under a new url when its scanlator changes.
        val dropped by lazy {
            val urls = chapters.mapTo(mutableSetOf()) { it.url }
            stored
                .filter { it.url !in urls && it.number != null }
                .groupByTo(mutableMapOf(), { it.number!! }, { it.url })
        }
        val shown = withoutOutdatedParts(chapters).mapTo(mutableSetOf()) { it.url }
        val wasListed = listed(binding)
        val now = clock.millis()
        // Chapters are public, but their discovery belongs to the account that started the fetch.
        val foundAt = now.takeIf { markFound && wasListed }
        val progress by lazy { chapterQueries.progress(manga).executeAsOne().progress }
        val numbers by lazy { stored.mapNotNullTo(mutableSetOf()) { it.number } }
        val found = mutableListOf<SChapter>()
        val removedCopies = mutableListOf<String>()
        val replacements = mutableListOf<DownloadRequest>()
        chapters.forEachIndexed { index, chapter ->
            val position = index.toLong()
            val outdated = if (chapter.url in shown) 0L else 1L
            val number = chapterNumber(chapter.chapter_number)
            val row =
                known.remove(chapter.url)
                    ?: number?.let { dropped[it]?.removeFirstOrNull() }?.let(known::remove)
            if (row != null) {
                if (row.url != chapter.url) {
                    chapterQueries.relink(chapter.url, manga, row.url)
                    val attempt =
                        downloads?.removeDownloadedInTransaction(
                            this,
                            DownloadKey(binding, row.url),
                        )
                    if (attempt != null) {
                        removedCopies += attempt
                        replacements += DownloadRequest(binding, chapter)
                    }
                }
                // SQLDelight notifies even when SQLite would change no rows.
                if (
                    row.name != chapter.name ||
                        row.scanlator != chapter.scanlator ||
                        row.number != number ||
                        row.uploaded != chapter.date_upload ||
                        row.position != position ||
                        row.outdated != outdated
                ) {
                    chapterQueries.revise(
                        chapter.name,
                        chapter.scanlator,
                        number,
                        chapter.date_upload,
                        position,
                        outdated,
                        manga,
                        chapter.url,
                    )
                }
            } else {
                val discovered =
                    foundAt != null &&
                        !isChapterRead(number, progress) &&
                        (number == null || numbers.add(number))
                chapterQueries.put(
                    chapter.name,
                    chapter.scanlator,
                    number,
                    chapter.date_upload,
                    position,
                    outdated,
                    manga,
                    chapter.url,
                    foundAt.takeIf { discovered },
                )
                if (discovered) found += chapter
            }
        }
        known.keys.forEach { chapterQueries.remove(manga, it) }
        if (!wasListed) chapterQueries.list(now, manga)
        val queuedReplacement =
            downloads?.enqueueInTransaction(this, replacements, retryFailed = true) == true
        return ChapterChanges(found, queuedReplacement, removedCopies)
    }

    private fun KomaDatabase.ensureManga(binding: Binding): Long =
        chapterQueries.mangaId(binding.source, binding.mangaUrl).executeAsOneOrNull()
            ?: run {
                chapterQueries.ensureManga(binding.source, binding.mangaUrl, binding.title)
                chapterQueries.mangaId(binding.source, binding.mangaUrl).executeAsOne()
            }

    private fun KomaDatabase.put(ref: MediaRef, binding: Binding) {
        val target = canonical(ref)
        val manga = ensureManga(binding)
        chapterQueries.renameManga(binding.title, manga)
        bindingQueries.put(target.backend.name, target.id, manga)
    }
}
