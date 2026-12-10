---
title: Koma
status: amended
author: Antoine Bouteiller
date: 2026-11-29
module:
  - app/src/main/AndroidManifest.xml
  - app/src/main/res/
  - app/src/main/kotlin/app/koma/AppContainer.kt
  - app/src/main/kotlin/app/koma/KomaApplication.kt
  - app/src/main/kotlin/app/koma/MainActivity.kt
  - app/src/main/kotlin/app/koma/OutboxWorker.kt
  - app/src/main/kotlin/app/koma/SharedPreferenceStore.kt
  - app/src/main/kotlin/app/koma/auth/
  - app/src/main/kotlin/app/koma/data/AccountRepository.kt
  - app/src/main/kotlin/app/koma/data/HistoryRepository.kt
  - app/src/main/kotlin/app/koma/data/Http.kt
  - app/src/main/kotlin/app/koma/data/LibraryRepository.kt
  - app/src/main/kotlin/app/koma/data/MediaRepository.kt
  - app/src/main/kotlin/app/koma/data/MediaReplacement.kt
  - app/src/main/kotlin/app/koma/data/Store.kt
  - app/src/main/kotlin/app/koma/data/SourceRepository.kt
  - app/src/main/kotlin/app/koma/history/
  - app/src/main/kotlin/app/koma/library/
  - app/src/main/kotlin/app/koma/settings/
  - app/src/main/kotlin/app/koma/title/
  - app/src/main/kotlin/app/koma/ui/
  - app/src/main/sqldelight/
related:
  - doc/architecture/specs/backend/backend.spec.md
  - doc/architecture/specs/sources/sources.spec.md
  - doc/architecture/specs/reader.spec.md
  - doc/architecture/specs/offline-reader.spec.md
  - doc/architecture/specs/discover.spec.md
  - doc/architecture/specs/distribution.spec.md
---

# Koma

## Why

Mihon is a full reader, but its library is local and trackers are attached afterwards: finding
something to read happens elsewhere, and the tracker is a sync target bolted onto each entry. Koma
inverts that. Koma is a client of one backend, MangaBaka, and that backend is the product surface:
the account, the library and the reading history are MangaBaka's. Discovery comes from MangaBaka's
trending, top-rated and popular lists and its personalized recommendations for signed-in readers.
Koma shows MangaBaka's cross-site rating everywhere. Sources only supply chapters and pages,
through Mihon's extension API, so Mihon's extensions can supply them. v1 has one, Atsumaru, an
aggregator whose titles carry their MangaBaka id. Reading a chapter updates MangaBaka without a
manual step. Koma is a personal Android app in Kotlin and Jetpack Compose.

- `[NG-1]` iOS, macOS, web, Linux and Windows builds in v1. Android is the only shipped host.
- `[NG-2]` A local library or local-only titles. A title exists in the app only through the
  backend library or a backend query.
- `[NG-6]` Anime, light novels, or any non-image content.
- `[NG-7]` Migrating an existing AniList list. MangaBaka's own AniList import does that once,
  outside Koma.

## Design

- `[PI-1]` Backend first. Every screen starts from a backend media; a source manga exists only as
  the content behind a backend media.
- `[PI-2.2]` Platform-neutral core. Everything above the `Backend` interface and Mihon's source API
  is Kotlin that imports no `android.*`. It must not know which site a source reads or that the
  backend is MangaBaka.
- `[PI-4]` Repositories own the data. Screens and ViewModels read and write only through
  repositories. A ViewModel holds only its screen's status, such as a request in flight or failed,
  and builds state with pure functions.

| Decision | Choice | Rationale |
| --- | --- | --- |
| `[KD-1.1]` Framework | Native Android: Kotlin and Jetpack Compose in one Gradle module, `app/`, with SQLite through SQLDelight | Android is the only host (`[KD-2.1]`), and Gradle builds it with no Rust, Hermes or wasm toolchain. |
| `[KD-2.1]` Host | Android only (`[NG-1]`) | Scope choice for a personal app. Only the UI and the platform seams depend on Android (`[PI-2.2]`). |
| `[KD-8.1]` Library | The backend library grouped by status, cached in SQLite. Read whole once through `changes(null)`, then kept current with a stored cursor. A refused cursor (`ExpiredCursorException`) triggers one full read. A backend without a changes feed refuses every cursor. | `[NG-2]`. The feed carries removals, so the cache never keeps a deleted entry. One member serves backends with and without a feed. |
| ~~`[KD-31]` Library refresh~~ | ~~The library syncs, then updates its titles' chapters (`doc/architecture/specs/sources/sources.spec.md` `[CT-22]`), when the user pulls the Library down, when it first shows after a sign-in in this process, and while it was never synced. A launch over a synced library sends no request for it.~~ | ~~Mihon's model: a launch costs no request, and the user decides when the library and its chapters refresh. The first update after a sign-in fetches every title's chapters once.~~ |
| `[KD-41]` Library shelves | Three shelves, in order: Reading holds `Reading` and `Rereading`, Later holds `Planning` and `Paused`, and Archived holds `Completed` and `Dropped`. `Considering` shows on none. | Reading shows only the titles being read, whose chapters a library update refetches (`doc/architecture/specs/sources/sources.spec.md` `[KD-32]`). Titles the user means to start or resume wait apart from those finished or abandoned. |
| ~~`[KD-31.1]` Library refresh~~ | ~~The library starts the background library update (`doc/architecture/specs/sources/sources.spec.md` `[CT-22.2]`), which syncs the library and then updates its chapters, when the user pulls the Library down, when it first shows after a sign-in in this process, and while it was never synced. The Library shows its refresh indicator only during the sync, and a notification shows each step's progress from the start. A launch over a synced library sends no request for it.~~ | ~~Mihon's model: a launch costs no request, the user decides when the library and its chapters refresh, and a long chapter update neither holds the screen nor stops when the app leaves the foreground. The first update after a sign-in fetches every title's chapters once.~~ |
| `[KD-31.2]` Library refresh | The library starts the background library update (`doc/architecture/specs/sources/sources.spec.md` `[CT-22.3]`), which flushes the queued writes, syncs the library and the newer reads, and then updates its chapters, when the user pulls the Library down, when it first shows after a sign-in in this process, and while it was never synced. The Library shows its refresh indicator only during the sync, flush included, and a notification shows each step's progress from the start. A launch over a synced library sends no request for it. | Mihon's model: a launch costs no request, the user decides when the library and its chapters refresh, and a long chapter update neither holds the screen nor stops when the app leaves the foreground. The first update after a sign-in fetches every title's chapters once. Flushing first means the feed already carries the user's writes. |
| `[KD-21]` Repositories | `MediaRepository`, `LibraryRepository`, `HistoryRepository`, `AccountRepository` and `ReaderRepository` in `app.koma.data`, one instance each, built by `AppContainer` (`[CT-10.6]`). Library and history sync run inside them. | Android's data-layer guidance: one repository per kind of data, over the network and the database. Any screen reuses the same data. |
| `[KD-22]` Backend name in copy | UI strings that name the backend read `Backend.name`. | Replacing the backend touches no screen. |
| `[KD-23]` Rating | The title screen's status button splits once the library holds the title: its trailing half shows the user's rating and opens a gauge from 0 to 5 in half points. 0 clears the rating. | MangaBaka rates out of 100 and stores 0 as none. Half points keep a drag along the gauge's arc precise. |
| `[KD-24]` Navigation | Navigation 3. Each tab keeps its own back stack of `@Serializable` routes, restored after process death. Another tab's stack shows over the Library's, so back from its root opens the Library, and back from the Library's root leaves the app. Each screen draws its own floating header. | Popped screens drop their ViewModels and saved state, and predictive back works at any depth. A shared header would need its own copy of `NavDisplay`'s transition. |
| `[KD-32]` Merged media | Every library sync resolves the stored library's ids and the feed's ids before applying a page. A backend replacement rewrites local references atomically. The surviving id's singleton rows win conflicts, reading events keep their event ids, and excluded scanlators are combined. | A merge can happen without a library edit, so the changes feed and the public-data cache alone cannot detect it. |
| `[KD-25.2]` Title colors | The first opening waits for the details and the final cover's color sample before showing the title's content. Its header and content use the final Material "Content" scheme immediately, without easing. Celebi and `Score` choose the seed from a 96 px copy. The seed, including a successful grey result, is stored alongside the details and reused across openings and restarts. A grey or missing cover, a failed image load, Monochrome, or the Theme page's Cover colors switch turned off keeps the app's colors; True Black still applies. Failed image loads are not cached as grey. | Waiting prevents both partial content and a palette change after reveal. Storing the seed avoids decoding and quantizing the cover again. |
| `[KD-42]` Sign-out warning | While `pending_write` holds rows, Sign out opens a dialog saying how many titles have unsent changes that signing out loses, with Cancel and Sign out. Confirming signs out and drops them. With nothing queued, Sign out signs out at once. | Offline changes are routine (`doc/architecture/specs/reader.spec.md` `[KD-14.1]`), and sign-out is the one path that loses them. |
| `[KD-43]` History paging | History is a Paging 3 `RemoteMediator` over `history_row`, which stores runs: consecutive reads of one title on one local day. `REFRESH` fetches the first page that holds a read and replaces every stored backend run with it in one transaction, only once it arrived; a failed refresh leaves what is stored. `APPEND` continues from the stored cursor until a page stores a row or the feed ends. A page is merged into the run at the boundary it touches, at either end. Events that do not raise progress are never stored. Opening History over stored rows skips the initial refresh. Paging is `androidx.paging:paging-common` in repositories (no `android.*`, so `[PI-2.2]` holds), `paging-compose` in views, `paging-testing` in tests, and SQLDelight's `androidx-paging3-extensions` offset `QueryPagingSource`. | History's memory must not grow with the rows stored, and a refresh that only fetched newer events could never drop an event deleted on the backend. Merging needs neighbours across page boundaries, which Paging cannot see. SQLite on Android 8 to 10 lacks window functions, so the paged query is a plain ordered read with offset paging. Opening stays free of requests. |
| `[KD-44]` Local reads in History | Finishing an unread chapter extends the title's local run for today in `history_row` (`local = 1`, id `local:<media_id>:<day>`): `to_chapter` takes the chapter's number, and a new run's `from_chapter` is the progress the overlay showed before. Local runs never merge with the backend's. A newer-reads sync deletes a title's local runs whose `to_chapter` its ingested events reach, in the transaction that stores those events. A History refresh keeps local runs only while their title still has queued progress. A progress write the flush drops as covered or refused deletes the title's local runs (`doc/architecture/specs/reader.spec.md` `[CT-6.4]`). Local runs show like the backend's reads. | Offline reading shows in History at once. Swapping a local run for the backend's event in one transaction means a read never shows twice, nor vanishes between the two. |

```mermaid
flowchart TB
  V["Compose UI and ViewModels<br/>Discover · Library · History · Title · Reader · Settings"]
  subgraph core["Platform-neutral Kotlin (no android.*)"]
    R["Repositories<br/>media · library · history · account"]
    S["Sync<br/>read state · outbox · library feed"]
    B["Binding<br/>backend media ↔ source manga"]
    DB[("SQLite cache")]
  end
  T["Backend interface"] --> MB["MangaBakaBackend<br/>data/mangabaka/"]
  P["Mihon source API<br/>eu.kanade.tachiyomi.source"] --> AT["Atsumaru extension<br/>copied from keiyoushi"]
  AT -->|"HTTPS JSON"| API["atsu.moe API · cdn.atsu.moe images"]
  V --> R
  R --> S
  R --> B
  R --> DB
  core --> T
  core --> P
```

## Outcome

- `[SO-2]` The Library tab is the signed-in user's MangaBaka library, grouped by status, and follows
  edits and removals made elsewhere. — demonstrated by `[VC-1.2]`, `[VC-8]`
- `[SO-3.2]` A title opens with its details and final cover colors ready, reusing both after a
  restart. — demonstrated by `[VC-15.1]`
- ~~`[SO-8]` A user rates a library title from its screen, in half points from 0.5 to 5, or clears
  the rating. The rating is MangaBaka's and follows edits made elsewhere. — demonstrated by
  `[VC-14]`~~
- `[SO-8.1]` A user rates a library title from its screen, in half points from 0.5 to 5, or clears
  the rating, offline included. The rating is MangaBaka's: it follows edits made elsewhere, and a
  change made offline reaches MangaBaka once a network returns. — demonstrated by `[VC-14.1]`,
  `doc/architecture/specs/reader.spec.md` `[VC-37]`

- `[SO-9]` A library update follows merged ids for its titles without losing their reading history,
  source bindings or hidden scanlators. Existing title watches follow the surviving id.
  — demonstrated by `[VC-16]`, `[VC-17]`

- `[SO-10]` History loads page by page, fetching older pages from the backend as the user scrolls,
  and holds only the pages loaded. A History pull asks only for history, and a Library pull sends
  queued writes before reading the library. — demonstrated by `[VC-18]`, `[VC-19]`
- `[SO-11]` Signing out with changes still queued asks first. — demonstrated by
  `doc/architecture/specs/reader.spec.md` `[VC-31.2]`
- ~~`[SO-12]` An installed app discarded the prior store on upgrade.~~
- `[SO-12.1]` A fresh store starts empty and reads the full library once a session is available.
  — demonstrated by `[VC-20.2]`
- `[SO-12.2]` Upgrading from version 1 adds download storage without losing the existing store.
  — demonstrated by `[VC-21]`

## Contracts

### ~~[CT-4.5] Local store~~

~~The store grew through additive migrations: `media`, `media_details`, `library_entry`, `read_event` and `meta`, with Sources, the reader and Discover adding their tables.~~

### [CT-4.6] Local store

Kind: schema · Anchor: `app/src/main/sqldelight/app/koma/data/db/`

```sql
-- Public: kept across sign-outs.
CREATE TABLE media (
  backend TEXT NOT NULL, id TEXT NOT NULL,
  title TEXT NOT NULL, cover TEXT NOT NULL, kind TEXT NOT NULL, score REAL,
  adult INTEGER NOT NULL, long_strip INTEGER NOT NULL,
  gone INTEGER NOT NULL DEFAULT 0,            -- the backend no longer answers it
  details TEXT,                               -- MediaDetails JSON; null until fetched
  direction TEXT,                             -- 'Ltr', 'Rtl', 'Unknown'; null until asked
  color_cover TEXT, color_seed INTEGER,       -- null color_cover: unsampled
  PRIMARY KEY (backend, id)
);
CREATE TABLE media_redirect (
  backend TEXT NOT NULL, media_id TEXT NOT NULL, survivor_id TEXT NOT NULL,
  PRIMARY KEY (backend, media_id)
);

-- User data: cleared at sign-out.
CREATE TABLE library_entry (
  backend TEXT NOT NULL, media_id TEXT NOT NULL,
  status TEXT NOT NULL, progress REAL, score REAL, updated_at INTEGER NOT NULL,
  PRIMARY KEY (backend, media_id)
);
CREATE TABLE history_row (
  backend TEXT NOT NULL,
  id TEXT NOT NULL,                           -- the run's newest event id
  media_id TEXT NOT NULL,
  day TEXT NOT NULL,                          -- the run's local date at ingestion, ISO
  newest_at INTEGER NOT NULL, oldest_at INTEGER NOT NULL,
  from_chapter REAL, to_chapter REAL NOT NULL,
  local INTEGER NOT NULL DEFAULT 0,           -- [KD-44]: a read the backend has not recorded
  PRIMARY KEY (backend, id)
);
CREATE INDEX history_row_at ON history_row (newest_at DESC, id DESC);
CREATE INDEX history_row_local_media ON history_row (backend, media_id) WHERE local = 1;
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
```

The rest of the schema belongs to its owners: the source tables to
`doc/architecture/specs/sources/sources.spec.md` `[CT-13.2]`, `pending_write`, `title_activity`
and `reading_mode` to `doc/architecture/specs/reader.spec.md` `[CT-14.1]`, Discover's to
`doc/architecture/specs/discover.spec.md` `[CT-15.1]`, and the download tables to
`doc/architecture/specs/offline-reader.spec.md` `[CT-2]` and `[CT-3.2]`. Together they are version 6 of
`koma.db` (`[CT-12.2]`).

`status` and `kind` hold enum names. `media` absorbs the details, the reading direction and the
cover sample: `details` is the backend's JSON, a null `color_cover` means unsampled, otherwise
`color_seed` is the sampled ARGB, or null for a cover with no suitable color, and a cached sample
is used only for the same cover URL. `gone` marks media the backend no longer answers, which
screens leave out. `library_entry` holds only what the backend answered: it changes through
`changes()` or a read of `entry(ref)` after a title pull or a flush, and never takes a guessed
value; the user's unconfirmed intent lives in `pending_write`, and screens read the overlay of
both. `library_entry.score` is null when the user has not rated the media. `history_row` holds
runs (`[KD-43]`). `meta` holds `library_cursor`, `history_cursor`, `history_end`, `reads_seen_at`
(the newest event time ever ingested), History boundary checkpoints, and `chapters_updated_at`.
`Store.clearUserData` deletes the user tables and `meta`, and sets every `chapter.found_at` to
null. The driver enables `foreign_keys` on open; only source tables use them. Media-keyed tables
keep `replaceMedia` (`[CT-11.1]`), whose conflict rules a cascade cannot express. Queries stay on
the SQLite of Android 8: no upsert clause, no window functions. Identity repair (`[CT-11.1]`) is
the exception to the cache-lifetime and library-write rules.

### ~~[CT-10.4] Repositories~~

~~Repository media ids were used verbatim, and stored details were never invalidated.~~

### ~~[CT-10.5] Repositories~~

~~Repositories read and wrote the cache of `[CT-4.5]`: `setStatus` and `setScore` called the backend first, and `History` and `Library` held every row in memory.~~

### [CT-10.6] Repositories

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/`

```kotlin
package app.koma.data

data class CoverColors(val cover: String, val seed: Int?)

class MediaRepository(store: Store, backend: Backend) {
    fun media(ref: MediaRef): Flow<Media?>                         // from the store
    fun details(ref: MediaRef): Flow<MediaDetails?>               // from the store
    suspend fun loadDetails(ref: MediaRef): MediaDetails           // fetches unless stored
    suspend fun refresh(ref: MediaRef)                             // a title pull's backend part, [CT-13]
    fun coverColors(ref: MediaRef): CoverColors?                  // null until sampled successfully
    suspend fun cacheCoverColors(ref: MediaRef, colors: CoverColors)
    suspend fun cache(refs: Collection<MediaRef>)                  // looks up refs not stored yet
}

data class LibraryItem(val media: Media, val status: ListStatus, val updatedAt: Long)
data class Library(val synced: Boolean, val items: List<LibraryItem>)
data class TitleEntry(val entry: ListEntry, val pending: Boolean)
data class Badge(val unread: Int, val next: String?, val unmatched: Boolean, val hiatus: Boolean)  // next: chapter url

class LibraryRepository(store: Store, backend: Backend, media: MediaRepository, clock: Clock) {
    val library: Flow<Library>
    val badges: Flow<Map<MediaRef, Badge>>                      // one SQL aggregate
    val rejections: SharedFlow<MediaRef>
    fun synced(): Boolean                                       // the library was read once
    fun entry(ref: MediaRef): Flow<TitleEntry?>                 // overlay of library_entry and pending_write
    fun newChapters(): Flow<PagingData<NewChapter>>             // the Updates list
    suspend fun sync()
    suspend fun setStatus(ref: MediaRef, status: ListStatus)    // queues; never throws IOException
    suspend fun setScore(ref: MediaRef, score: Double)          // queues; 0 clears the rating
    suspend fun queueProgress(ref: MediaRef, progress: Double, generation: Int)
    suspend fun flush(only: MediaRef? = null)                   // OutboxWorker calls flush()
}

data class Read(
    val id: String, val media: Media, val at: Long, val from: Double?, val to: Double,
    val local: Boolean,
)

class HistoryRepository(store: Store, backend: Backend, media: MediaRepository) {
    fun history(): Flow<PagingData<Read>>                       // RemoteMediator over history_row, [KD-43]
    suspend fun syncNewer()                                     // [CT-13]
}

class AccountRepository(store: Store, backend: Backend) {
    val backendName: String
    val sessions: StateFlow<Session>
    val signIns: Int                 // successful sign-ins in this process
    val userName: StateFlow<String?> // null until loaded; empty when the account has none
    val pendingWrites: Flow<Int>     // titles with queued changes, [KD-42]
    suspend fun signIn(): SignInResult
    suspend fun signOut()
    suspend fun loadUserName()
}
```

`AppContainer` builds one of each from the `Backend` it is given, and exposes no `Store`, SQL or
`Backend` to features. Flows answer again after each store write. `Library.items` and `history()`
leave out media the backend no longer answers. `Library.items` lists media with a stored read
first, newest read first, then the others by their last update. A title's newest read is
`title_activity.read_at`, the newer of every backend read ever ingested for it and the reader's
stamp (`doc/architecture/specs/reader.spec.md` `[KD-42.1]`). `Read` stands for a run
(`[KD-43]`), and `at` is its newest time. History shows no other `Read` than events that raise
progress and local runs. Grouping into shelves and hiding `Kind.Novel` are the library feature's
pure functions. A day header comes from `insertSeparators` in the view model, from `newest_at` and
`found_at` in the current zone. A sync or write started before a sign-out drops what it fetched
(`Store.generation`).

`setStatus` and `setScore` only queue into `pending_write`, which the flush writes to the backend
(`doc/architecture/specs/reader.spec.md` `[CT-6.4]`); `entry(ref)` shows the queued value at once.
`LibraryRepository.unread`, `next`, `unmatched` and `effectiveProgress` fold into `badges` and the
overlay. `LibraryRepository.synced()` stays for `[KD-31.2]`'s never-synced start.
`signOut` clears user data, queued writes included (`[KD-42]` warns first), before ending the
session. `signIn` clears user data before a new session can become visible. `loadUserName` asks
once per session and drops a reply for a session that has ended. Koma calls it at launch, so a
session MangaBaka no longer accepts ends before a screen syncs; an offline launch keeps it.

Details of an unchanged media id, once stored, are fetched again only by a title pull
(`[CT-13]`); they are public and kept across sign-outs. Identity repair (`[CT-11.1]`)
invalidates the replaced id's details. Repository writes using that id resolve the stored
survivor. The title screen's refresh runs `flush(ref)`, then `MediaRepository.refresh(ref)` and
the chapter refetch, and shows its existing failure for each part that fails.
The title waits for details and cover sampling, then reveals its content only once the palette
also applies to the header. A failed details request reveals the cached name and a retry action.
A failed cover request reveals the details with the app's colors and retries sampling on a later
opening. A successful sample persists even when grey; theme settings still determine the palette.
Opening History over stored rows sends no request; with none, its first page loads. Newer events
wait for a pull to refresh, or for the library's sync.

### ~~[CT-11] Media replacement~~

~~`replaceMedia` rewrote `library_entry`, `media`, `media_details`, `read_event`, `binding`, `unmatched` and `excluded_scanlator`.~~

### [CT-11.1] Media replacement

Kind: invariant · Anchor: `app/src/main/kotlin/app/koma/data/MediaReplacement.kt#replaceMedia`

```kotlin
internal fun KomaDatabase.canonical(ref: MediaRef): MediaRef
internal fun KomaDatabase.replaceMedia(from: MediaRef, to: MediaRef)
```

`LibraryRepository.sync` checks the stored library and every page's refs through `Backend.replacements`
(`doc/architecture/specs/backend/backend.spec.md` `[CT-2]`), even when media is cached or the
feed is empty. It resolves ids before removals can hide them. The rewrite, page changes and cursor
commit together under the store's generation guard. A failed lookup leaves the page and its cursor
untouched for retry. A full read still replaces the library only after its last page arrives.

`replaceMedia` is the single inventory of tables storing a media id. Every future such table must
participate there. It covers `media`, `binding`, `excluded_scanlator`, `reading_mode`,
`library_entry`, `pending_write`, `title_activity` and `history_row`; the survivor's rows win,
`pending_write` fields coalesce, and `read_at` takes the max. The survivor's library status,
progress, score and timestamp win over an old entry, even when the old timestamp is newer. A feed
entry already using the surviving id wins over a redirected entry in the same page. Deleting an
old id does not delete its survivor.

The survivor's binding wins when both exist, and a binding to a source manga replaces one with
none. All history rows retain their ids, times and progress. Hidden scanlators form a union. Old
media, including its details and cover sample, is invalidated rather than presented as survivor
metadata. The survivor's card is fetched when absent, and its details are fetched on demand.
Existing survivor metadata remains cached.

`media_redirect` (`[CT-4.6]`) holds public identity data kept across sign-outs. Repository writes
resolve stored redirects inside their transaction, so an in-flight history fetch cannot recreate an
old id after repair. Automatic source matching retains a binding installed while its request was in
flight. Media, entry, details, binding and excluded-scanlator watches resolve the current survivor
on each read and watch redirect changes, so an open or restored title using the old ref follows
repair. Media fetched for an already redirected id does not overwrite survivor metadata.

### ~~[CT-12] Cut-over~~

~~Startup deleted the prior database before opening a new file.~~

### ~~[CT-12.1] Store startup~~

~~`AndroidSqliteDriver` created schema version 1 if `koma.db` was absent.~~

### [CT-12.2] Store startup

Kind: schema · Anchor: `app/src/main/kotlin/app/koma/KomaApplication.kt#openKomaDriver`,
`app/src/main/sqldelight/app/koma/data/db/1.sqm`, `app/src/main/sqldelight/app/koma/data/db/5.sqm`

`AndroidSqliteDriver` creates the current schema if `koma.db` is absent. Upgrades preserve existing
rows. The version 1 migration adds download storage. The version 5 migration indexes local history
by backend and title so reconciliation doesn't visit every run for the account. Startup
neither imports nor deletes another database. The secret store and `SharedPreferenceStore` are
separate. A signed-in launch over an empty store starts the library update with no cursor.

### [CT-13] Refresh scopes

Kind: boundary · Anchor: `null`

| Trigger | Requests, in order | Writes |
| --- | --- | --- |
| History pull | `readEvents(null, null, 50)`, skipping leading pages that hold no read, until a page holds one or the feed ends; `media` for unknown refs | Once that page arrived, or the feed ended: the backend runs of `history_row` replaced (none at the end of an empty feed), local runs kept per `[KD-44]`, `history_cursor`, `history_end`, `reads_seen_at`, `title_activity.read_at` raised. Before then, nothing, so a failure leaves stored history. |
| History scroll to the end | `readEvents(history_cursor, null, 50)`, same loop | rows merged at the oldest end |
| Library pull, its automatic starts, the periodic work | the outbox flush; the library sync (`changes`, their `replacements`, and missing `media`); the newer-reads sync; source chapters as `doc/architecture/specs/sources/sources.spec.md` `[KD-32.1]` says | the library as `[KD-8.1]` says, plus the newer-reads writes |
| Title pull | that title's flush; `replacements([ref])`, `details`, and `entry` in parallel; `readingDirection` after details; the bound manga's chapter list | `media` row, `library_entry` upserted or deleted, chapters, `found_at` |
| Chapter finished | `doc/architecture/specs/reader.spec.md` `[CT-6.4]`'s flush of that title | `[KD-44]`, then the backend's answer |

A title pull asks `readingDirection` only for a title that is not a long strip. The newer-reads sync
asks `readEvents(cursor, since = reads_seen_at, 250)` through every page and raises
`title_activity.read_at`. It merges the runs into the newest end of `history_row` only while
`history_cursor` is stored; otherwise History has never loaded and the sync runs History's refresh
instead. Without `reads_seen_at`, it runs History's refresh. No other trigger sends a request:
opening a tab or a title over stored data sends none.

## Acceptance

Tests run on the JVM under Robolectric. They stub MangaBaka's API and OAuth endpoints with
`FakeNetwork`, the test harness's OkHttp interceptor. The harness records image URLs and normally
returns image failures. Color tests supply bitmaps through its image-loader seam.

- `[VC-1.2]` Given a stub returning a library payload, when the Library tab opens, then its shelves
  match the stub's states, each lists titles with a stored read by their newest read and the others
  by their last update, and novels are left out. — demonstrates `[SO-2]`
- `[VC-8]` Given a synced library and a stored cursor, when the changes feed answers one upsert and
  one delete with `more: true` and then `more: false`, then Library shows the upsert, drops the
  deleted entry, issues no full library read, and stores the last cursor; when the stub refuses the
  cursor, one full read follows. — demonstrates `[SO-2]`
- ~~`[VC-14]` Given a library entry with `rating: 87`, when its title screen opens, then the status
  button's rating half shows `4.4`; when the gauge moves to 3.5 and the rating is saved, the stub
  receives `PATCH /v1/my/library/{id}` with `rating: 70` and the half shows `3.5`; when the gauge
  moves to 0 instead, the stub receives `rating: 0` and the half offers to rate; when the stub
  answers 500, the half keeps the rating it showed. — demonstrates `[SO-8]`~~
- `[VC-14.1]` Given a library entry with `rating: 87`, when its title screen opens, then the status
  button's rating half shows `4.4`; when the gauge moves to 3.5 and the rating is saved, the stub
  receives `PATCH /v1/my/library/{id}` with `rating: 70` and the half shows `3.5`; when the gauge
  moves to 0 instead, the stub receives `rating: 0` and the half offers to rate; when the stub
  is offline or answers 500, the half keeps the rating it showed and the write stays queued. — demonstrates `[SO-8.1]`
- ~~`[VC-15]` Given delayed details and then a delayed colored cover, when the title opens, only a
  loading indicator appears until both finish, and the first frame of its status button uses the
  final cover palette. Given successfully sampled colorful and grey covers, reopening each and
  restarting with unavailable images keeps its palette without waiting for sampling. A failed
  first sample does not prevent a later opening from using a successful sample.
  — demonstrates `[SO-3.2]`~~
- `[VC-15.1]` Given delayed details and then a delayed colored cover, when the title opens,
  nothing but a loading indicator, drawn after 150 ms, appears until both finish, and the first
  frame of its status button uses the final cover palette. Given successfully sampled colorful and
  grey covers, reopening each and restarting with unavailable images keeps its palette without
  waiting for sampling. A failed first sample does not prevent a later opening from using a
  successful sample. — demonstrates `[SO-3.2]`

- `[VC-16]` Given a cached library id replaced by the backend and an empty changes page, a library
  sync leaves only the surviving id in the library and local references. Without a survivor entry,
  it keeps the old entry's status, progress and score, including an upsert in the current page.
  With both entries, it keeps the survivor's
  values and binding, preserves all event ids, and combines hidden scanlators. Old details are
  invalidated. A lookup failure retains the page cursor for retry, a sign-out discards the repair,
  and a later history reply naming the old id stores the survivor instead.
  — demonstrates `[SO-9]`

- `[VC-17]` Given watches for an old title and cached survivor details, a library sync replaces
  their media, entry, details, binding and hidden scanlators with the survivor's values. Later
  writes on the survivor still update those watches. — demonstrates `[SO-9]`

- `[VC-18]` Given an events feed of three pages of 50 reads, when History opens, then only page 1
  is requested; scrolling to the end requests page 2 with page 1's cursor. When page 1's last read
  and page 2's first are one title on one day, they show as one row spanning both chapters. Given
  1,000 stored runs, the first snapshot (`asSnapshot`) holds fewer than 100 of them.
  — demonstrates `[SO-10]`
- `[VC-19]` Given stored history holding a read of event `e1`, when History is pulled and the events
  stub answers only `e2`, then History shows only `e2`'s read, and the stub received no library,
  changes or source request. When the events stub answers 500 instead, `e1`'s read stays. When the
  pull's first page holds only events that do not raise progress and its second holds `e2`, then
  History shows only `e2`'s read; when that second page answers 500, `e1`'s read stays. Given a
  queued write and a Library pull, the `PATCH` precedes `GET /v2/my/library/changes`. Given the
  events stub and a library update over a History that never loaded, opening History shows its
  first page without another request. — demonstrates `[SO-10]`
- ~~`[VC-20]` An upgrade removed the old database and read the library without a cursor.~~
- ~~`[VC-20.1]` A fresh installation created `koma.db` at `user_version` 1.~~
- `[VC-20.2]` Given no database and a stored session, launching creates `koma.db` at the current schema
  version, reads `changes` without a cursor, and shows the titles it returns. — demonstrates `[SO-12.1]`
- `[VC-21]` Given a version 1 `koma.db` with a stored sync cursor, launching upgrades it to the
  current version and leaves the cursor intact. The download queue starts empty and the settings default to off.
  — demonstrates `[SO-12.2]`

## Caveats

- `[C-2]` Library writes assume the backend moves a merged library entry to the surviving id or
  accepts writes through that id. MangaBaka's public guides do not establish this behavior, and
  authenticated qualification is pending. Entries keyed by an old id in later feed pages may be
  ignored in favor of a stored survivor entry. History-only ids outside the library are not
  checked by a library update.
- `[C-1.1]` Library versions follow Mihon's `gradle/libs.versions.toml`, so a set Mihon builds with
  is known to work together. Libraries Mihon does not use take their latest stable release.
- `[C-3]` A run merged under one time zone keeps its grouping after a zone change until the next
  History refresh; its day header follows the new zone.
- `[C-4]` Paging loads run on `AppContainer.work`, which tests set to the main dispatcher; Compose's
  idling must still wait for a mediator load, which the harness has not proven.
