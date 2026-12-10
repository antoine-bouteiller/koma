---
title: Koma sources
kind: umbrella
status: amended
author: Antoine Bouteiller
date: 2026-11-29
module:
  - app/src/main/kotlin/app/koma/source/
  - app/src/main/kotlin/eu/kanade/tachiyomi/source/
  - app/src/main/kotlin/eu/kanade/tachiyomi/network/
  - app/src/main/kotlin/keiyoushi/
  - app/src/main/kotlin/app/koma/data/SourceRepository.kt
  - app/src/main/kotlin/app/koma/data/LibraryUpdater.kt
  - app/src/main/kotlin/app/koma/data/AutoUpdate.kt
  - app/src/main/kotlin/app/koma/LibraryUpdateWorker.kt
  - app/src/main/kotlin/app/koma/library/
  - app/src/main/kotlin/app/koma/updates/
  - app/src/main/kotlin/app/koma/data/Store.kt
  - app/src/main/kotlin/app/koma/data/Http.kt
  - app/src/main/kotlin/app/koma/title/
  - app/src/main/kotlin/app/koma/AppContainer.kt
  - app/src/main/kotlin/app/koma/KomaApplication.kt
  - app/src/main/sqldelight/
  - app/build.gradle.kts
  - gradle/libs.versions.toml
  - treefmt.nix
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/reader.spec.md
---

# Koma sources

## Why

Sources only supply chapters and pages, through Mihon's extension API, so Mihon's extensions can
supply them. A source manga exists only as the content behind a backend media
(`doc/architecture/specs/app.spec.md` `[PI-1]`): Koma finds it for the title the user opens, and
proves the match before binding it.

- `[G-2]` Read chapters from Atsumaru, found for a backend title without a manual search.
- `[G-8]` Keep sources behind Mihon's extension API, so another source can be added without
  touching the UI.
- `[NG-3.1]` Mihon interoperability beyond the source API in v1: installing extension APKs,
  extension repositories, and backups.

## Design

| Decision | Choice | Rationale |
| --- | --- | --- |
| `[KD-11.1]` Title to source binding | On first read, try the user's ordered preferred sources. A source with a `Finder` binds only what its finder answers. A source without one is searched with every backend title variant and binds on an exact normalized title match. When no source binds, the title screen shows ranked search candidates from every source. The binding is editable from the title screen when Koma lists more than one source. `[CT-19.2]` gives the algorithm. | A backend id proves the match, so a same-titled novel or edition never binds. Title matching stays for sources without ids. Finders live in Koma, so copied extensions stay as upstream ships them. |
| `[KD-18.2]` Sources | Mihon's extension API, at the version keiyoushi's extensions build against. Koma ships the `eu.kanade.tachiyomi.source` and `eu.kanade.tachiyomi.network` packages, and the keiyoushi helper packages a copied extension imports (`[CT-18]`). v1 copies the extensions it uses from `keiyoushi/extensions-source` into `app/src/main/kotlin/eu/kanade/tachiyomi/extension/`, and lists them in `app/src/main/kotlin/app/koma/source/Sources.kt`. v1 lists Atsumaru only. | A copied extension builds with few or no edits and stays comparable with upstream. The same API can later load installed extension APKs (`[NG-3.1]`). Atsumaru's JSON API answers plain HTTPS with no Cloudflare challenge, and its 33,632 series (2026-11-18) cover the titles the user reads. |
| ~~`[KD-32]` Chapter store~~ | ~~A source manga's chapter list is stored on its first load, and the title screen shows the stored list. Only a library update (`[CT-22.2]`) or a pull on the title screen fetches it again. A library update refetches the titles filed `Reading` or `Rereading`, and fetches any other title's list only until one is stored.~~ | ~~Mihon's model: opening a title costs no source request, and the titles being read stay current. Titles the user does not follow cost one request in total. `LibraryUpdater` holds no screen state, so a periodic job can run it unchanged.~~ |
| `[KD-32.1]` Chapter store | A source manga's chapter list is stored on its first load, and the title screen shows the stored list. Only a library update (`[CT-22.3]`) or a pull on the title screen fetches it again; the pull first refreshes the title's backend data (`doc/architecture/specs/app.spec.md` `[CT-13]`). A library update refetches the titles filed `Reading` or `Rereading`, and fetches any other title's list only until one is stored. | Mihon's model: opening a title costs no source request, and the titles being read stay current. Titles the user does not follow cost one request in total. A title pull refreshes the title fully, backend and source; stored details stop being permanent. `LibraryUpdater` holds no screen state, so a periodic job can run it unchanged. |
| ~~`[KD-33]` Unread badge~~ | ~~Each Library cover shows how many chapters its title screen shows unread (`doc/architecture/specs/reader.spec.md` `[CT-5.1]`): chapters of hidden scanlators are left out, and an unnumbered chapter counts. A title with none unread, or without a stored chapter list, shows no badge. The count is derived from the stored chapters and the library entry's progress, never stored. Only the Library shows it.~~ | ~~Mihon's model: the library tells which titles have chapters to read without opening them. Deriving the count follows `[KD-13]`, so it follows progress edited elsewhere and the next library update.~~ |
| `[KD-33.1]` Unread badge | Each Library cover shows how many chapters its title screen shows unread (`doc/architecture/specs/reader.spec.md` `[CT-5.2]`): chapters of hidden scanlators are left out, and an unnumbered chapter counts. A title with none unread, or without a stored chapter list, shows no badge. The count is derived from the stored chapters and the title's overlay progress by one SQL aggregate, `LibraryRepository.badges` (`doc/architecture/specs/app.spec.md` `[CT-10.6]`), never stored. Only the Library shows it. | Mihon's model: the library tells which titles have chapters to read without opening them. Deriving the count follows `[KD-13]`, so it follows progress edited elsewhere and the next library update. |
| ~~`[KD-34]` Unmatched titles~~ | ~~A title no source binds is stored as unmatched, and storing a binding clears it. A library update still searches it each time (`[C-15]`), and notifies the titles it found no source for once it ends. Each unmatched Library cover shows a red error badge in place of its unread count. A failed request marks nothing.~~ | ~~Mihon's model: a library update reports the titles it could not update. The badge tells which titles need a binding picked on their title screen without opening each one.~~ |
| `[KD-34.1]` Unmatched titles | A title no source binds is stored as a binding with no source manga, and storing a binding replaces it. A library update still searches it each time (`[C-15]`), and notifies the titles it found no source for once it ends. Each unmatched Library cover shows a red error badge in place of its unread count. A failed request marks nothing. | Mihon's model: a library update reports the titles it could not update. The badge tells which titles need a binding picked on their title screen without opening each one. |
| `[KD-45]` Hiatus badge | A Library cover whose title's stored details say `Publication.Hiatus`, and that shows no unread count and no unmatched badge, shows a yellow badge with a pause icon in their place. Details are those last fetched (`doc/architecture/specs/app.spec.md` `[CT-13]`); a title without stored details shows none. | A fully read title on hiatus is not waiting on a library update, so the user knows not to expect new chapters soon. |
| ~~`[KD-35]` New chapters~~ | ~~A refetch that lists chapters the stored list lacked stores each as found, at the time it found it; a manga's first fetch finds none. The Updates tab lists the found chapters of library titles, without hidden scanlators', and tapping one opens its title. A library update then notifies the chapters it found, by title; a title screen's pull notifies nothing. Sign-out forgets the found chapters.~~ | ~~Mihon's model: the Updates tab gathers what each update brought, and a notification tells of it without opening the app. A first fetch lists a title's whole history, which is not news. The user pulling a title already sees its new chapters.~~ |
| `[KD-35.1]` New chapters | A refetch that lists chapters the stored list lacked stores each as found (`chapter.found_at`), at the time it found it; a manga's first fetch finds none. The Updates tab lists, page by page, the found chapters of library titles, without hidden scanlators', and tapping one opens its title. A library update then notifies the chapters it found, by title; a title screen's pull notifies nothing. Sign-out forgets the found chapters. | Mihon's model: the Updates tab gathers what each update brought, and a notification tells of it without opening the app. A first fetch lists a title's whole history, which is not news. The user pulling a title already sees its new chapters. |
| `[KD-36]` Outdated part chapters | A chapter whose number is not whole, as 126.1, is hidden once the stored list holds a chapter of a later whole number, as 127 or 127.5, whatever its scanlator. While none does, as with 126.1 and 126.2 the latest, it shows. The title screen, the unread badge, the Updates tab and the new-chapters notification leave hidden ones out. | Sources often list a hiatus or delay notice as a part chapter, which a later chapter makes stale. Hiding it everywhere keeps the badge and the Updates tab equal to what the title screen shows. |
| ~~`[KD-37]` Automatic updates~~ | ~~The Settings tab's Library page sets "Automatic updates": an interval, Off by default, and the restrictions Wi-Fi only (on by default), while charging, and battery not low. Set, the library update (`[CT-22.2]`) runs every interval as a WorkManager periodic work whose constraints are the restrictions and a network connection; a run due while one fails waits until all hold. Each run is what a pull runs: it syncs the library and the newer reads, then updates the chapters once the library synced. A pull ignores the restrictions.~~ | ~~Mihon's model: the library stays current without opening the app, on the user's terms. WorkManager defers a due run until its constraints hold rather than skipping it.~~ |
| `[KD-37.1]` Automatic updates | The Settings tab's Library page sets "Automatic updates": an interval, Off by default, and the restrictions Wi-Fi only (on by default), while charging, and battery not low. Set, the library update (`[CT-22.3]`) runs every interval as a WorkManager periodic work whose constraints are the restrictions and a network connection; a run due while one fails waits until all hold. Each run is what a pull runs: it flushes queued writes, syncs the library and the newer reads, then updates the chapters once the library synced. A pull ignores the restrictions. | Mihon's model: the library stays current without opening the app, on the user's terms. WorkManager defers a due run until its constraints hold rather than skipping it. |
| `[KD-28]` Source runtime | Koma has no KSP processor and no Mihon app around the extension. It writes by hand what keiyoushi's build generates (`[CT-18]`), and registers in Injekt what Mihon's app provides: the `Application`, a `NetworkHelper` over `AppContainer.http`, and a `Json`. | The copied `KeiSource` and helpers read these through Injekt and check the client's interceptors by class name, so they run unchanged. |

| Leaf | Module |
| --- | --- |
| `doc/architecture/specs/sources/atsumaru.spec.md` | `app/src/main/kotlin/eu/kanade/tachiyomi/extension/en/atsumaru/`, `app/src/main/kotlin/app/koma/source/atsumaru/` |

## Outcome

- `[SO-10]` The title screen, binding and the reader run unchanged against any source built on
  Mihon's extension API. — demonstrated by `[VC-17.1]`
- `[SO-13]` A title binds without a prompt to a source without a finder when that source answers
  one of the title's variants, whatever its case, accents and punctuation. — demonstrated by
  `[VC-19]`
- ~~`[SO-14]` A title opens with the chapters last stored for it, without a source request. A library
  update fetches the chapters of every title being read, and those of other titles once. A launch
  over a synced library sends no library or chapter request. — demonstrated by `[VC-20]`,
  `[VC-21]`~~
- `[SO-14.1]` A title opens with the chapters last stored for it, without a source request. A
  library update fetches the chapters of every title being read, and those of other titles once. A
  launch over a synced library sends no library or chapter request. A title pull refreshes that
  title's backend data and its source chapters, and a chapter keeps its id and saved page across a
  refetch that reorders the list. — demonstrated by `[VC-20]`, `[VC-21]`, `[VC-29]`, `[VC-31]`
- `[SO-15]` The library's refresh indicator shows only while the library syncs. A notification
  shows from the start of the update: the sync, then each title whose chapters it fetches, by name
  and position. — demonstrated by `[VC-22]`
- `[SO-16]` A Library cover shows how many of its title's chapters are unread, and the count
  follows the user's progress and scanlator filter. — demonstrated by `[VC-23]`
- `[SO-17]` A library update notifies the titles it found no source for, and their Library covers
  show an error badge until a source binds them. — demonstrated by `[VC-24]`
- ~~`[SO-18]` A library update notifies the chapters it adds to a title's stored list, and the
  Updates tab lists them by the day they were found. A title's first fetch adds none.~~
- ~~`[SO-18.1]` A library update notifies the chapters it adds to a title's stored list, and the
  Updates tab lists them by the day they were found, under how long ago the library's chapters last
  updated. A title's first fetch adds none. — demonstrated by `[VC-25.1]`, `[VC-26]`~~
- `[SO-18.2]` A library update notifies the chapters it adds to a title's stored list, and the
  Updates tab lists them, loaded page by page, by the day they were found, under how long ago the
  library's chapters last updated. A title's first fetch adds none. — demonstrated by `[VC-25.1]`,
  `[VC-26]`, `[VC-30]`
- `[SO-19]` A part chapter, as 126.1, shows only while no later whole chapter is listed: then the
  title screen, the unread badge, the Updates tab and the notification leave it out.
  — demonstrated by `[VC-27]`
- `[SO-20]` The user picks from the Library how often its chapters update on their own and what the
  device must offer first; the choice outlives a restart. — demonstrated by `[VC-28]`
- `[SO-23]` A Library cover of a title on hiatus with nothing left to read shows a pause badge;
  once a chapter is unread again, the count replaces it. — demonstrated by `[VC-42]`

## Contracts

### [CT-2.3] Sources

Kind: api · Anchor: `app/src/main/kotlin/app/koma/source/`

```kotlin
// Mihon's API, eu.kanade.tachiyomi.source: the members Koma calls.
interface Source {
    val id: Long
    val name: String
    suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage
    suspend fun getMangaUpdate(
        manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean,
    ): SMangaUpdate
    suspend fun getPageList(chapter: SChapter): List<Page>
}
interface CatalogueSource : Source {
    val lang: String
}
abstract class HttpSource : CatalogueSource {
    open val client: OkHttpClient
    open suspend fun getImageUrl(page: Page): String
    suspend fun getImage(page: Page): Response    // Koma's: imageRequest(page) on client, 2xx only
}

// Koma, app/src/main/kotlin/app/koma/source/
/** Proves that a source manga is a backend media. */
fun interface Finder {
    suspend fun find(details: MediaDetails): SManga?
}
class CatalogSource(val source: HttpSource, val finder: Finder? = null)
fun sources(): List<CatalogSource>     // Sources.kt: fresh instances on each call
```

`SManga.url` and `SChapter.url` are the source's keys and opaque to the core; a binding stores
`Source.id` and `SManga.url`. Chapters are `getMangaUpdate(SManga.create().apply { url =
binding.mangaUrl; title = binding.title }, emptyList(), fetchDetails = false, fetchChapters =
true).chapters`. Koma never calls the deprecated Rx members, and never calls `getFilterList()`:
`KeiSource` answers it by fetching filters in the background. Koma passes `FilterList()` unless a
finder knows the source's filters. `find` answers a manga only when the source proves it is that
media, for example by a backend id; `null` means unproven (`[KD-11.1]`). A source never writes to
the backend or the store.

A source member may throw any `Exception`, not only `IOException`: Mihon's `HttpException`, which
`awaitSuccess` throws on a non-2xx answer, is an `IllegalStateException`. Callers treat every
exception but `CancellationException` as a failed request. A `KeiSource` throws
`IllegalStateException` when `getMangaUpdate` runs twice at once for one `SManga.url`, so callers
run at most one chapter load per binding.

`sources()` builds new instances because a source resolves its `NetworkHelper` from Injekt once,
on its first request: a process-wide list would keep the first container's client. `AppContainer`
takes the list as a constructor parameter, a seam: `KomaApplication` passes `sources()`, and tests
pass `sources()` or their own.

### [CT-18] Source runtime

Kind: boundary · Anchor: `app/src/main/kotlin/eu/kanade/tachiyomi/`

Koma's copies, all under `app/src/main/kotlin/`:

| Package | Holds | From |
| --- | --- | --- |
| `eu.kanade.tachiyomi.source`, `.model`, `.online` | `Source`, `CatalogueSource`, `ConfigurableSource`, `HttpSource`, and the models `Filter`, `FilterList`, `MangasPage`, `Page`, `SChapter`, `SChapterImpl`, `SManga`, `SMangaImpl`, `SMangaUpdate`, `UpdateStrategy` | Signatures from `keiyoushi/extensions-lib` `42255ee5fa` (`library/src/main/java/`), which are stubs; bodies from `mihonapp/mihon` `f8e30a8` (`source-api/src/main/kotlin/`) |
| `eu.kanade.tachiyomi.network` | `NetworkHelper`, `HttpException`, `Call.await`, `Call.awaitSuccess`, `GET`, `POST` | Signatures from extensions-lib; bodies from Mihon `core/common/src/main/kotlin/` |
| `eu.kanade.tachiyomi.network.interceptor` | `UncaughtExceptionInterceptor`, `UserAgentInterceptor`, `CloudflareInterceptor` | Mihon `core/common/`, except `CloudflareInterceptor`, which passes requests through (`[C-3.1]`) |
| `keiyoushi.annotation`, `.network`, `.source`, `.utils` | `annotation/Source.kt`; `network/{BaseUrlFetchInterceptor,BrowserHeaders,BrowserRequests,CacheControlInterceptor,Deflate,OkHttp,RateLimit}.kt`; `source/{FetchableBaseUrl,KeiSource,SMangaUpdate}.kt`; `utils/{Collections,Context,Date,Json,JsonElement,Markdown,Preferences}.kt` | `keiyoushi/extensions-source` `7f91c9d` (`core/src/main/kotlin/keiyoushi/`), unchanged |

The `eu.kanade.tachiyomi` copies declare exactly extensions-lib's public members and fill each
body from Mihon. They drop Rx, Mihon's deprecated request and parse helpers, page progress, and
Compose's `@Stable`. Where extensions-lib makes a member abstract and Mihon gives it an Rx
default, Koma's stays abstract. `getImageUrl` throws `UnsupportedOperationException` unless a
source overrides it. The members below keep this shape, because `KeiSource` relies on them:

```kotlin
abstract class HttpSource : CatalogueSource {
    protected val network: NetworkHelper by injectLazy()
    override val id: Long by lazy { generateId(name, lang, versionId) }   // overridable
    val headers: Headers by lazy { headersBuilder().build() }   // KeiSource sets headers$delegate
    open val client: OkHttpClient get() = network.client
    protected open fun headersBuilder() = Headers.Builder().add("User-Agent", USER_AGENT)
    protected open fun imageRequest(page: Page): Request = GET(page.imageUrl!!, headers)
}

class NetworkHelper(http: OkHttpClient) {
    // http.newBuilder(), then UncaughtExceptionInterceptor, UserAgentInterceptor { USER_AGENT },
    // CloudflareInterceptor, in that order
    val client: OkHttpClient
}

// Mihon's default_user_agent preference default
const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"
```

`NetworkHelper` takes `AppContainer.http` where extensions-lib's takes a `Context`, since no
extension constructs one. `KeiSource` builds its client from `network.client` and fails its first
request unless that client holds interceptors whose simple names are `UncaughtExceptionInterceptor`,
`UserAgentInterceptor` and `CloudflareInterceptor`. It also fails on a network interceptor named
`IgnoreGzipInterceptor` or a `BrotliInterceptor`. `httpClient()` in
`app/src/main/kotlin/app/koma/data/Http.kt` sets `User-Agent: koma` only on a request that has none,
so a source's own `User-Agent` reaches the site.

`AppContainer`'s `init` registers, before any source request:

```kotlin
val application = context.applicationContext as Application
val network = NetworkHelper(http)
val json = Json { ignoreUnknownKeys = true; explicitNulls = false }   // Mihon's
Injekt.addFactory<Application> { application }
Injekt.addFactory { network }
Injekt.addFactory { json }
```

Each registration is an `addFactory` answering the container's instance, never `addSingleton`:
Injekt keeps the first instance a singleton resolves for the whole process, so a later container's
registration would not take effect. `keiyoushi.utils.applicationContext` and `jsonInstance` are
top-level values read once per process, which tests share across containers.

Each copied extension's `@Source` class is abstract. Koma replaces the subclass keiyoushi's KSP
processor generates with one written by hand in `app/src/main/kotlin/app/koma/source/<name>/`. It
overrides `name`, `lang`, `id` and `baseUrl` with getters holding the values of the extension's
`build.gradle.kts` `source {}` block. `id` is the first 8 bytes of
`MD5("${name.lowercase()}/$lang/$versionId")` read big-endian, with the sign bit cleared.
`keiyoushi.annotation.Source` keeps its `SOURCE` retention, and no processor reads it.

Libraries added to `gradle/libs.versions.toml` and `app/build.gradle.kts` (`implementation`), at
Mihon's versions (`doc/architecture/specs/app.spec.md` `[C-1.1]`):

| Library | Version | Needed by |
| --- | --- | --- |
| `uy.kohesive.injekt:injekt-core` | `1.16.1` | `HttpSource`, `keiyoushi.utils` |
| `androidx.preference:preference-ktx` | `1.2.1` | `ConfigurableSource`, the copied extensions' preference screens |
| `org.jsoup:jsoup` | `1.24.1` | `keiyoushi.utils.Markdown` |
| `com.squareup.okhttp3:okhttp-brotli`, `okhttp-zstd` | Koma's `okhttp` | `KeiSource`'s `CompressionInterceptor`, its filter cache |
| `com.squareup.zstd:zstd-kmp-okio` | `0.4.0`, the one `okhttp-zstd` resolves | `KeiSource`'s filter cache, which imports it while `okhttp-zstd` keeps it off the compile classpath |
| `org.jetbrains.kotlinx:kotlinx-serialization-json-okio` | Koma's `kotlinx-serialization` | `keiyoushi.utils.Json`, `KeiSource` |

`treefmt.nix` excludes `app/src/main/kotlin/eu/kanade/tachiyomi/**` and
`app/src/main/kotlin/keiyoushi/**`, so `nix fmt` leaves copied code as upstream wrote it.

### ~~[CT-19.1] Source repository~~

~~The repository bound a title through an `unmatched` row and a `chapter_update` row, and stored chapters by position.~~

### [CT-19.2] Source repository

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/SourceRepository.kt`

```kotlin
package app.koma.data

data class Binding(val source: Long, val mangaUrl: String, val title: String)
data class Candidate(val source: Long, val sourceName: String, val manga: SManga)

class SourceRepository(store: Store, sources: List<CatalogSource>, clock: Clock) {
    fun binding(ref: MediaRef): Flow<Binding?>                 // from the store
    suspend fun resolve(details: MediaDetails): Binding?       // stored, else bound now, else null
    suspend fun candidates(details: MediaDetails): List<Candidate>
    suspend fun bind(ref: MediaRef, candidate: Candidate)      // replaces any binding
    suspend fun chapters(binding: Binding, refresh: Boolean = false): List<SChapter>?
                                                               // stored unless refresh; null when
                                                               // sources() lacks it
    suspend fun newChapters(binding: Binding, refresh: Boolean): List<SChapter>?
                                                               // loads as chapters does; answers
                                                               // what the fetch found
    fun listed(binding: Binding): Boolean                      // its chapter list is stored
    fun excludedScanlators(ref: MediaRef): Flow<Set<String>>   // from the store
    suspend fun showScanlator(ref: MediaRef, scanlator: String, shown: Boolean)
    fun source(id: Long): HttpSource?                          // null when sources() lacks it
    val count: Int                                             // how many sources Koma lists
}
```

`AppContainer` builds one from its `sources` and `clock`. The title screen calls `resolve` when it
first loads a title's chapter list, and `[CT-22.3]` calls it for a library title without a binding. On `null` it lists `candidates`, and picking one calls `bind`. When Koma
lists more than one source, the binding action on a bound title also lists `candidates`; with one
source, the title screen offers no binding action.

The title screen's header offers a scanlator filter while the bound chapters name a scanlator. It
lists them, and hides the chapters of each one the user unchecks, through `showScanlator`. A
chapter that names no scanlator always shows. The title screen leaves out outdated part chapters
(`[KD-36]`). Under each chapter's name, its upload day precedes its scanlator, as `<day> • <scanlator>`:
Today, Yesterday or "N days ago" up to a week back, else a medium date (`formatRecentDay` in
`app.koma.ui`). A chapter whose source gives no upload date shows only its scanlator.

`resolve(details)`:

1. A stored `binding` row with a manga for `details.media.ref` answers it.
2. Sources are tried in `preferred_source` order, then the sources it lacks in `sources()` order.
3. A source with a finder binds `finder.find(details)`. A source without one searches each variant
   in turn, `getSearchManga(1, variant, FilterList())`, and binds the first hit whose normalized
   title equals a normalized variant.
4. The first manga bound is stored as a `source_manga` row `(source.id, manga.url, manga.title)`,
   upserted, with a `binding` row pointing at it, and answered. When no source binds one, `resolve`
   stores a `binding` row with no manga for the media and answers `null`. Storing a binding,
   through `resolve` or `bind`, replaces that row.

A failed request ends `resolve` with its exception and stores nothing, so the next opening retries.

```kotlin
// app/src/main/kotlin/app/koma/source/Titles.kt, shared with the finders
fun variants(details: MediaDetails): List<String> =
    (listOf(details.media.title) + details.titles).distinct()

fun normalize(title: String): String =
    Normalizer.normalize(title, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
```

`candidates` is each source's `getSearchManga(1, details.media.title, FilterList()).mangas`, in
the order step 2 gives, and each source's hits in the order it answers them. A source whose search
fails is left out.

`chapters` answers the list `[CT-13.2]` stores for `(source, mangaUrl)`, by `position`. Without
one (`listed_at` null), or with `refresh`, it runs `[CT-2.3]`'s chapter load and stores its
answer: existing chapters keep their ids, changed fields are updated, and chapters no longer listed
are deleted (`[C-16]`). The first successful fetch sets `listed_at`, even for an empty list. An
identical refetch writes neither chapters nor the listing marker. A failed load stores nothing. It holds a lock per `(source, mangaUrl)` for the whole call, so two loads of
one binding, such as a title opened during a library update, run in turn instead of failing, and
the second reads what the first stored.

A fetch that replaces a stored list sets `found_at` to `clock.millis()` on each chapter whose
`url` the stored list lacked. A fetch with no stored list, the manga's first, sets none. `newChapters` answers the chapters a fetch stored as found, and none when it read the
stored list.

### ~~[CT-13.1] Source store~~

~~`binding`, `preferred_source`, `chapter`, `chapter_list`, `excluded_scanlator`, `unmatched` and `chapter_update` were keyed by source and manga url, through additive migrations `6.sqm` to `10.sqm`.~~

### [CT-13.2] Source store

Kind: schema · Anchor: `app/src/main/sqldelight/app/koma/data/db/Binding.sq`

```sql
-- Public: kept across sign-outs, except chapter.found_at.
CREATE TABLE source_manga (
  id INTEGER PRIMARY KEY,
  source INTEGER NOT NULL, url TEXT NOT NULL, title TEXT NOT NULL,
  listed_at INTEGER,                          -- non-null once a list has been stored, even if empty
  UNIQUE (source, url)
);
CREATE TABLE chapter (
  id INTEGER PRIMARY KEY,
  manga INTEGER NOT NULL REFERENCES source_manga (id) ON DELETE CASCADE,
  url TEXT NOT NULL, name TEXT NOT NULL, scanlator TEXT,
  number REAL,                                -- chapterNumber(); null when the source gives none
  uploaded INTEGER NOT NULL,
  position INTEGER NOT NULL,                  -- the source's order, 0 first
  outdated INTEGER NOT NULL,                  -- withoutOutdatedParts hides it
  found_at INTEGER,                           -- user data: first listed by a refetch
  UNIQUE (manga, url)
);
CREATE INDEX chapter_order ON chapter (manga, position);
CREATE INDEX chapter_found ON chapter (found_at DESC) WHERE found_at IS NOT NULL;
CREATE TABLE binding (
  backend TEXT NOT NULL, media_id TEXT NOT NULL,
  manga INTEGER REFERENCES source_manga (id), -- null: no source bound on the last search
  PRIMARY KEY (backend, media_id)
);
CREATE TABLE preferred_source (source INTEGER PRIMARY KEY, position INTEGER NOT NULL);
CREATE TABLE excluded_scanlator (
  backend TEXT NOT NULL, media_id TEXT NOT NULL, scanlator TEXT NOT NULL,
  PRIMARY KEY (backend, media_id, scanlator)
);
```

`source` is Mihon's `Source.id`. The tables belong to schema version 1 of `koma.db`
(`doc/architecture/specs/app.spec.md` `[CT-4.6]`), and their queries live in `Binding.sq`,
`Chapter.sq` and `ExcludedScanlator.sq`. Sign-out leaves them in place; `Store.clearUserData` only
sets every `chapter.found_at` to null (`[KD-35.1]`). v1 writes no `preferred_source` row, so
sources are tried in `sources()` order.

`chapter` holds a source manga's chapters with `SChapter`'s `url`, `name`, `scanlator`,
`chapter_number` and `date_upload`, and a local `id` that survives refetches, so the reader's saved
page and later downloads can reference it. A refetch upserts by `(manga, url)`, updates `position`,
and deletes the chapters no longer listed. `number` holds `chapterNumber()`'s decimal-string value
(`doc/architecture/specs/reader.spec.md` `[CT-5.2]`), so SQL compares it to progress exactly.
`outdated` is recomputed for the whole list on every refetch (`[KD-36]`). A `source_manga` whose
`listed_at` is set has its list stored, so a manga with no chapters is not fetched again.
The driver enables `foreign_keys` on open: deleting a `source_manga` deletes its chapters, and
`title_activity.chapter` is set null when its chapter goes, so a saved page never points at a
reused id.

`excluded_scanlator` holds the scanlators whose chapters a title hides. It is keyed by title, so a
binding change keeps it. A `binding` with no `manga` means no source bound the media on its last
search (`[KD-34.1]`). `chapter.found_at` holds the first finding of a chapter by a refetch
(epoch ms, `[KD-35.1]`).

### ~~[CT-22] Library update~~

~~`LibraryUpdater.update()` synced the library, then updated its titles' chapters, and the library
screen showed its refresh indicator until it returned.~~

### ~~[CT-22.1] Library update~~

~~`updateChapters` answered only the titles no source bound, as a `List<String>`.~~

### ~~[CT-22.2] Library update~~

~~`LibraryUpdater.refresh` announced Sync, synced the library and the newer reads, then updated the chapters, and `LibraryRepository.unmatched` read the `unmatched` rows.~~

### [CT-22.3] Library update

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/LibraryUpdater.kt`,
`app/src/main/kotlin/app/koma/LibraryUpdateWorker.kt`

```kotlin
package app.koma.data

/** What a library update is doing. */
sealed interface UpdateStep {
    data object Sync : UpdateStep    // flushing queued writes, syncing the library and the newer reads
}

/** The library title a chapter update is on: the [position]th of [total], counted from 1. */
data class ChapterUpdate(val title: String, val position: Int, val total: Int) : UpdateStep

/** The chapters an update found on [title], by their source's names, in its order. */
data class FoundChapters(val title: String, val chapters: List<String>)

/** What an update reports, in library order: the titles no source bound, and the chapters found. */
data class UpdateReport(val unmatched: List<String>, val found: List<FoundChapters>)

class LibraryUpdater(
    store: Store, library: LibraryRepository, history: HistoryRepository,
    media: MediaRepository, sources: SourceRepository, clock: Clock,
) {
    val syncing: StateFlow<Boolean>      // sync() runs
    val syncFailed: StateFlow<Boolean>   // the last sync() failed
    suspend fun sync(): Boolean          // library.flush(), library.sync(), then history.syncNewer(); false when the library failed
    suspend fun refresh(onStep: suspend (UpdateStep) -> Unit = {}): UpdateReport  // announces Sync, sync(), then updateChapters() once it succeeds
    suspend fun updateChapters(onTitle: suspend (ChapterUpdate) -> Unit = {}): UpdateReport
}

// AppContainer seam: KomaApplication enqueues LibraryUpdateWorker, which runs refresh.
val startLibraryUpdate: () -> Unit
```

`AppContainer` builds the updater as `updater`. Its library sync includes media identity repair
(`doc/architecture/specs/app.spec.md` `[CT-11.1]`), so the chapter update reads rewritten bindings.
It flushes the queued writes first, so the feed already carries the user's writes
(`doc/architecture/specs/app.spec.md` `[KD-31.2]`); a flush that stops on an `IOException` does not
fail the update, and its rows stay queued.
`updateChapters()`:

1. Ends when Koma lists no source.
2. Takes each title of the stored `Library.items` in turn, and stops at a sign-out
   (`Store.generation`), reporting nothing then. It leaves out novels and the titles it would
   neither fetch nor search: a title not filed `Reading` or `Rereading` whose binding's list is
   stored. The announced `total` counts only the titles it takes. It announces the title to `onTitle`, then loads
   its chapters: the title's stored binding, else `resolve(media.loadDetails(ref))`, gives its
   source manga; a title no source binds is skipped and reported unmatched. It then calls
   `newChapters(binding, refresh = status in { Reading, Rereading })`, and reports the chapters it
   answers, without those of the title's hidden scanlators nor outdated part chapters (`[KD-36]`)
   of its stored list. A title with none is left out of
   `found`.
3. A failed request skips its title. Titles load one at a time.

`LibraryUpdateWorker` is a WorkManager `CoroutineWorker`, enqueued as the unique expedited work
`library-update` with `ExistingWorkPolicy.KEEP`, so a start while an update runs does nothing; out
of expedited quota, it runs as regular work. It runs `refresh` on `KomaApplication`'s container,
and each step replaces its foreground notification (`dataSync`, low-importance channel "Library
updates"): during the sync, "Syncing library", "Getting your changes from <`Backend.name`>" and an
indeterminate progress bar; then, per title, "Checking for new chapters (position/total)", the
title, and a progress bar. The notification ends with the work. When Android refuses the
foreground service, the update runs without a notification.

When the report holds found chapters, the worker then posts a notification on the
default-importance channel "New chapters": "N new chapters", the titles, and once expanded one line
per title, `<title>: <chapter>, <chapter>`. When it holds unmatched titles, it posts a notification
on the default-importance channel "Titles without a source": "No source found for N titles", and
the titles, one per line once expanded. Tapping either opens the app. Each update replaces the last
one's. Neither posts without `POST_NOTIFICATIONS`, which `MainActivity` asks for at launch on
Android 13 and later until it is granted.

`LibraryRepository.badges` (`doc/architecture/specs/app.spec.md` `[CT-10.6]`) flags per Library
title whether no source binds it (`Badge.unmatched`: a `binding` row with no manga). A Library
cover whose title it flags shows a badge in `colorScheme.error` with the error icon, tagged
`unmatched-<id>`, instead of its unread count.

`Badge.hiatus` is true when the title's stored `media.details` hold `Publication.Hiatus`; the
aggregate matches the compact JSON `"publication":"Hiatus"` rather than decoding each title's
details. A cover that shows neither the unmatched badge nor an unread count shows, for a flagged
title, a badge in amber `0xFFFFB300` with the pause icon, tagged `hiatus-<id>` (`[KD-45]`).

The library screen calls `startLibraryUpdate()` as `doc/architecture/specs/app.spec.md` `[KD-31.2]`
says. It shows its refresh indicator while `syncing`, and its failed state while the library was
never synced and `syncFailed`. The periodic work (`[CT-24]`) runs the same worker.

### [CT-24] Automatic updates

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/AutoUpdate.kt`,
`app/src/main/kotlin/app/koma/LibraryUpdateWorker.kt`, `app/src/main/kotlin/app/koma/settings/`

```kotlin
package app.koma.data

enum class UpdateInterval(val hours: Long) { Off(0), Every6Hours(6), Every12Hours(12), Daily(24), Every2Days(48), Weekly(168) }

data class AutoUpdate(
    val interval: UpdateInterval = UpdateInterval.Off,
    val wifiOnly: Boolean = true,
    val charging: Boolean = false,
    val batteryNotLow: Boolean = false,
)

class AutoUpdatePreferences(store: PreferenceStore, schedule: (AutoUpdate) -> Unit) {
    val settings: StateFlow<AutoUpdate>
    fun update(change: (AutoUpdate) -> AutoUpdate)   // stores, then calls schedule
}

// AppContainer seam, built into `autoUpdate`: KomaApplication calls LibraryUpdateWorker.schedule.
scheduleLibraryUpdate: (AutoUpdate) -> Unit
```

`LibraryUpdateWorker.schedule` cancels the unique periodic work `library-update-periodic` when the
interval is `Off`. Otherwise it enqueues it with `ExistingPeriodicWorkPolicy.UPDATE` and the
interval a 10-minute flex, so the first run comes an interval after turning it on and a change of
restrictions keeps the next run's time. Its constraints: `NetworkType.UNMETERED` when `wifiOnly`,
else `CONNECTED`, then `requiresCharging` and `requiresBatteryNotLow`. Either work skips its run
while the other's runs in the process.

The Settings tab's row "Library", tagged `settings-library`, opens the Library page, laid out as
the other settings pages. Its section "Automatic updates" holds a group tagged `auto-update` of one
selectable row per interval, tagged `auto-update-<interval name, lowercase>`. Its section
"Restrictions" holds the switch rows `auto-update-wifi`, `auto-update-charging` and
`auto-update-battery`, disabled while the interval is `Off`.

### ~~[CT-23] Updates tab~~

~~The Updates tab listed the found chapters without saying when the library's chapters last
updated.~~

### ~~[CT-23.1] Updates tab~~

~~`newChapters` read every `chapter_update` row into a `List`.~~

### [CT-23.2] Updates tab

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/LibraryRepository.kt`,
`app/src/main/kotlin/app/koma/updates/`

```kotlin
package app.koma.data

/** A chapter a refetch found on [media]: its source's [url] and [name], found at [foundAt] (epoch ms). */
data class NewChapter(val media: Media, val url: String, val name: String, val foundAt: Long)

// LibraryRepository: offset-paged from SQLite (doc/architecture/specs/app.spec.md [CT-10.6])
fun newChapters(): Flow<PagingData<NewChapter>>

// LibraryUpdater
val lastUpdated: Flow<Instant?>  // null before the first chapter update ends
```

`newChapters` pages the stored `chapter` rows with a `found_at`, of the backend's library titles
bound to their manga, without media the backend no longer answers nor the
title's hidden scanlators, nor outdated part chapters (`[KD-36]`): newest found first, then by title, each title's in its source's order.

`updateChapters()` stores when it went through every title as the `meta` row
`chapters_updated_at` (epoch ms), unless a sign-out came first; `lastUpdated` reads it. Ending
without a source, or at a sign-out, stores nothing, and a sign-out forgets it with the other `meta`
rows.

Signed in, the Updates tab's list first shows, once `lastUpdated` holds a time, "Library last
updated: <`formatAgo`>" in `bodySmall`, tagged `updates-last-updated`. `formatAgo` in `app.koma.ui`
says "Just now" under a minute, "N minutes ago" or "N hours ago" under a day, and else
`formatRecentDay`. The list then shows the chapters under a header per day found (`formatDay`, which moves from
`app.koma.history` to `app.koma.ui` as both features use it), each row the title's cover, its title
and the chapter's name. The list is tagged `updates`, a header `updates-day-<yyyy-mm-dd>` and a row
`update-<media id>:<chapter url>`. Tapping a row opens the title on the Updates tab's back stack.
With none, and signed out, the tab shows "No new chapters", tagged `empty-updates`.

## Acceptance

Source tests stub each source's API with `FakeNetwork`, through the client sources share
(`[CT-2.3]`). `FakeNetwork` matches a stub by URL prefix, and OkHttp encodes a space in a query as
`%20`.

- ~~`[VC-17]` Given a test `HttpSource` with ids and titles that Atsumaru could not produce, when the
  title-screen, binding and reader tests run against it, then they show the stub's values.
  — demonstrates `[SO-10]`~~
- `[VC-17.1]` Given a test `HttpSource` with ids and titles that Atsumaru could not produce, when the
  title-screen and binding tests run against it, then they show the stub's values. The reader
  source boundary is also exercised by `SourcePageFetcherTest` with a test source and by
  `doc/architecture/specs/reader.spec.md` `[VC-3]` with Atsumaru.
  — demonstrates `[SO-10]`
- `[VC-19]` Given media `Solo Leveling` with variant `Na Honjaman Level Up`, and a test source
  without a finder whose search answers `Solo Leveling: Ragnarok` for the first variant and
  `NA HONJAMAN — LÉVEL UP!` for the second, when the title is first read, then it binds to
  `NA HONJAMAN — LÉVEL UP!`; when the second search answers nothing, nothing binds and the title
  screen lists `Solo Leveling: Ragnarok` as a candidate. — demonstrates `[SO-13]`

- `[VC-20]` Given a bound title whose chapters a library update stored, when the app restarts and
  the title opens again, then it lists them and the source received one chapter request; when the
  title is pulled down, then the source receives a second request and the title lists its answer.
  — demonstrates `[SO-14]`
- `[VC-21]` Given a library with a `reading` and a `completed` title on a test source, when the
  library first opens, then each title's chapters are fetched once, and a restart fetches neither
  the library nor a chapter list. When the completed title's first fetch fails, each pull fetches
  the reading title's chapters again, and the completed title's until one fetch succeeds.
  — demonstrates `[SO-14]`
- `[VC-22]` Given the library of `[VC-21]`, when the library first opens, then each title's chapter
  request goes out after the background update announced that title, with its position out of 2;
  a pull then announces the sync while the library request is in flight, then only the reading
  title, as 1 of 1. — demonstrates `[SO-15]`
- `[VC-23]` Given the library of `[VC-21]` with progress 1.1 on the reading title, whose chapters
  are 1, 1.1, 2 by Team Z, 2 by Team Y and one without a number, and progress 1 on the completed
  title, whose only chapter is 1, when the library opens, then the reading title's cover shows 3
  and the completed title's shows no badge; when Team Z is hidden on the title screen, it shows 2;
  when a pull brings progress 2, it shows 1. — demonstrates `[SO-16]`
- `[VC-24]` Given the library of `[VC-21]`, when the Pluto search fails, then the update reports no
  title and no cover shows an error badge; when a pull's search answers only `Pluto 2`, then the
  update reports `Pluto` and its cover shows the error badge; when a later pull's search answers
  `Pluto`, then the badge goes and the update reports no title. — demonstrates `[SO-17]`

- ~~`[VC-25]` Given the library of `[VC-21]`, when the library first opens, then the update reports
  no chapter; when a pull's list for the reading title adds Chapters 3 and 2, then it reports
  `Solo Leveling: Chapter 3, Chapter 2`, a second pull reports none, and the Updates tab lists both
  under one day, newest first, and tapping one opens Solo Leveling. When a pull on the title
  screen adds Chapter 2 instead, the Updates tab lists it and no update reports it.
  — demonstrates `[SO-18]`~~
- `[VC-25.1]` Given the library of `[VC-21]`, when the library first opens, then the update reports
  no chapter; when a pull's list for the reading title adds Chapters 3 and 2, then it reports
  `Solo Leveling: Chapter 3, Chapter 2`, a second pull reports none, and the Updates tab shows
  "Library last updated: Just now", then lists both under one day, newest first, and tapping one
  opens Solo Leveling. When a pull on the title screen adds Chapter 2 instead, the Updates tab
  lists it and no update reports it. `formatAgo` answers "Just now", "1 minute ago", "23 hours
  ago", then "Yesterday" across a day's bounds. — demonstrates `[SO-18.1]`
- `[VC-26]` Given the library of `[VC-21]` whose reading title's chapters are by Team Z, hidden on
  its title screen, when a pull adds a Team Z chapter, then the update reports none and the Updates
  tab shows "No new chapters". — demonstrates `[SO-18.1]`
- `[VC-27]` Given the library of `[VC-21]` whose reading title lists chapters 1.1 and 1, when the
  library opens, then its cover shows 2; when a pull lists 3, 2.5, 2, 1.1 and 1, then the cover
  shows 3, the update reports `Solo Leveling: Chapter 3, Chapter 2`, and the Updates tab lists
  chapters 3 and 2 only. Given chapters 126.2, 126.1 and 126, the title screen lists all three;
  given 127.5, 127, 126.1 and one without a number, it leaves out 126.1. — demonstrates `[SO-19]`

- `[VC-28]` Given a signed-in library, when the automatic update sheet opens, then Off is selected,
  the restrictions are disabled with only Wi-Fi checked, and nothing is scheduled; when Daily is
  picked, then charging checked and Wi-Fi unchecked, then each change schedules the settings it
  leaves; after a restart the sheet shows Daily with charging only; when Off is picked, then Off
  is scheduled and the restrictions are disabled. Given the library of `[VC-21]`, when the feed
  files the completed title `reading` and a scheduled run follows, then both titles' chapters are
  refetched; when the feed fails, the run fetches no chapters. — demonstrates `[SO-20]`

- `[VC-29]` Given stored details titled "Old", when the title is pulled and the stub answers "New"
  with one more source chapter, then the screen shows "New" and the chapter, and the requests are
  exactly the title's replacement lookup, details, entry, collections and the source chapter list.
  Given a queued write for the title, its `PATCH` precedes them. — demonstrates `[SO-14.1]`
- `[VC-30]` Given 1,000 stored found chapters, the Updates `PagingData`'s first snapshot
  (`asSnapshot`) holds fewer than 100 of them, and the Updates tab shows the newest day's header
  and chapters first. — demonstrates `[SO-18.2]`
- `[VC-31]` Given chapter 5 left on its second page, when a refetch lists chapter 6 first, then
  chapter 5 keeps its id and its row still says "Page 2". When a refetch drops chapter 5, its saved
  page goes with it. — demonstrates `[SO-14.1]`
- `[VC-42]` Given the library of `[VC-21]` with progress 1 on the reading title, whose MangaBaka
  status is `hiatus` and whose only chapter is 1, when the library opens, then its cover shows the
  pause badge and no count; when a pull lists chapter 2, it shows 1 and no pause badge.
  — demonstrates `[SO-23]`

## Caveats

- `[C-3.1]` A source behind a Cloudflare challenge, such as Asura Scans or Weeb Central, can pass it
  in a WebView, as Mihon's extensions do. v1's `CloudflareInterceptor` only satisfies `KeiSource`'s
  check.
- `[C-12]` Koma's copy of Mihon's source API follows the `extensions-lib` commit that keiyoushi's
  `gradle/libs.versions.toml` pins (`tachiyomi-lib-v16`, `42255ee5fa` on 2026-11-25). An extension
  copied from a later upstream may need that copy and the `keiyoushi` copy updated first, from the
  same `extensions-source` commit. Copied code keeps its Apache 2.0 headers, and lint treats its
  warnings as errors like Koma's own.
- `[C-15]` A library title no source binds is searched again on every library update, and notified
  again after each one, so a source that later lists it binds it without a prompt.
- `[C-16]` A chapter the source stops listing is deleted with its saved page. The downloads work
  decides whether a downloaded chapter outlives its listing.
