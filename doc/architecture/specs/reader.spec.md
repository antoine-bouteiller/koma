---
title: Koma reader
status: amended
author: Antoine Bouteiller
date: 2026-11-29
module:
  - app/src/main/kotlin/app/koma/reader/
  - app/src/main/kotlin/app/koma/title/
  - app/src/main/kotlin/app/koma/library/
  - app/src/main/kotlin/app/koma/data/
  - app/src/main/sqldelight/
  - app/src/main/kotlin/app/koma/AppContainer.kt
  - app/src/main/kotlin/app/koma/KomaApplication.kt
  - app/src/main/kotlin/app/koma/OutboxWorker.kt
  - app/src/main/kotlin/app/koma/ui/KomaApp.kt
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/backend/backend.spec.md
  - doc/architecture/specs/sources/sources.spec.md
  - doc/architecture/specs/discover.spec.md
  - doc/architecture/specs/offline-reader.spec.md
---

# Koma reader

## Why

A bound title lists its source's chapters, and the reader shows their pages. Reading flows from one
chapter into the next, and the next chapter to read reopens where the user left it. Reading a chapter
updates the backend without a manual step, and the chapter list shows as read what the backend's
progress covers.

- `[G-3]` Mark chapters read automatically, in both directions, with the backend as the source of
  truth for progress.
- ~~`[NG-4]` Offline chapter downloads and background library updates with notifications.~~
- `[NG-4.1]` Offline chapter downloads.

This is the reader baseline, including the download seam in `[KD-43]`.
`doc/architecture/specs/offline-reader.spec.md` specifies the offline download extension.

## Design

- `[PI-3]` The backend owns progress. Local state may cache or queue progress, never contradict it.

| Decision | Choice | Rationale |
| --- | --- | --- |
| ~~`[KD-10]` Merged series~~ | ~~A series answering `state: merged` has its id replaced by `merged_with` in every local row that stores it~~ | ~~MangaBaka merges duplicate series; an old id stops receiving updates.~~ |
| `[KD-13]` Read state | Derived, never stored: see `[CT-5.2]` | `[PI-3]`. A stored flag would contradict the backend after an edit on mangabaka.org. |
| ~~`[KD-14]` Progress writes~~ | ~~Queued in a SQLite outbox that `LibraryRepository` owns, coalesced per media to the max, flushed right after each queueing and on every launch or foreground. Sign-out drops the queue.~~ | ~~Reading must not block on the network. Queued progress belongs to the account that read it, so the next account never receives it.~~ |
| `[KD-14.1]` Backend writes | Progress, status and rating changes are queued in `pending_write`, one row per title, which `LibraryRepository` owns (`[CT-14.1]`). One flusher behind one mutex runs in-process right after each queueing and on every resume. Each queueing also enqueues `OutboxWorker`, unique WorkManager work with a `CONNECTED` network constraint and exponential backoff, which runs the same flusher. A write the backend refuses is dropped and the stored entry is read again; any other `IOException` keeps the row (`[CT-6.4]`). Sign-out drops the queue, after warning (`doc/architecture/specs/app.spec.md` `[KD-42]`). | Reading must not block on the network, and an offline write must reach the backend after the process died: the in-process run gives the online case its immediate answer, WorkManager waits for a network without the app polling. Retrying a refused write never succeeds and would leave the title pending forever. Queued writes belong to the account that made them, so the next account never receives them. |
| ~~`[KD-15.2]` Page images~~ | ~~Coil loads each page through the source's `HttpSource.getImage(page)`, after `getImageUrl(page)` when the page has no `imageUrl`. The source's client, headers and interceptors apply. A strip page decodes at the strip's width in pixels, its height unbounded up to what Android draws (100 MiB). A paged page decodes at its own size, up to Coil's 4096 pixels, so zooming in keeps it sharp.~~ | ~~Mihon's extensions put headers, rate limits and descrambling in their OkHttp client, so loading through it keeps them working unchanged. Coil caches pages on disk.~~ |
| `[KD-15.3]` Page images | Coil loads each page through the source's `HttpSource.getImage(page)`, after `getImageUrl(page)` when the page has no `imageUrl`. The source's client, headers and interceptors apply. A strip page decodes at the strip's width in pixels, its height unbounded up to 100 MiB, then splits into bands of at most 1024 rows, each its own immutable bitmap, drawn stacked. A paged page decodes at its own size, up to Coil's 4096 pixels, so zooming in keeps it sharp. | Mihon's extensions put headers, rate limits and descrambling in their OkHttp client, so loading through it keeps them working unchanged. Coil caches pages on disk. Atsumaru's strip pages run about 800×16,000 pixels, 51 MB decoded. A whole page uploads to the GPU as one texture whenever any of it shows, and two at once where pages meet. Bands upload only those on screen, and only while immutable: Android's renderer uploads every mutable bitmap a view draws before each frame, wherever it lies. |
| `[KD-44]` Strip placeholders | Reserve the page's oriented aspect ratio by its existing cache key. Check an unknown size from the download or disk-cache header off the UI thread, applying EXIF rotation to JPEG and WebP. The displayed image supplies the final ratio. An unknown size or a height Compose cannot represent at this width gets one viewport instead. | Atsumaru's page list supplies URLs, not dimensions. Several square placeholders can start full decodes for pages that turn out to be screens away. Discovering a size must not fetch an image twice. |
| `[KD-16.1]` Reader | Three modes: a vertical long strip, paged left to right, and paged right to left. The strip is a `LazyColumn`. Paged modes are a `HorizontalPager`, with `reverseLayout` for right to left. The reader opens at `[CT-9.3]`'s mode, and the user can change it per title. | The series type alone misplaces titles: The Breaker is manhwa but paged. Both layouts virtualize, and the pager snaps one page at a time. |
| `[KD-26]` Collections endpoint | Reading direction comes from MangaBaka's beta `v1` series collections. A failed collections read falls back to `[CT-9.3]`'s kind default. | No stable endpoint gives it. |
| ~~`[KD-38]` Opening and navigation~~ | ~~Tapping a chapter row on the title screen pushes `Route.Reader(ref, chapterUrl)` on the current tab's stack. The reader opens the chapter at its stored position (`[CT-14]`), else at its first page. Reading order runs up the title screen's shown list, from its last row to its first. Paging past a chapter's last page opens the next chapter at its first page. Paging back past its first page opens the previous chapter at its last page. After the first row's chapter, a note says no chapter follows. The reader fills the screen on a black backdrop: the header and the tabs leave while it shows, and the system bars hide until a swipe from an edge. A tap in the middle of the page toggles a bar at the top with a back button, the title's and the chapter's names, and the mode menu, and the system bars with it. With it comes a page slider along the reading axis: down the right edge of a strip, else along the bottom, its first page at the right when paged right to left. Dragging it scrolls to the page under the thumb. Buttons at its ends open the previous and next chapters where the user left them. Two fingers zoom up to 4×: a page alone, reset once another page shows, or the whole strip. Zoomed, one finger pans a page, and a swipe that starts at the page's edge turns it. A zoomed strip pans sideways.~~ | ~~Mihon's model: reading runs through a title without returning to its list. Sources list chapters newest first (`doc/architecture/specs/sources/atsumaru.spec.md`). The shown list already leaves out hidden scanlators and outdated part chapters (`doc/architecture/specs/sources/sources.spec.md` `[KD-36]`).~~ |
| ~~`[KD-38.1]` Opening and navigation~~ | ~~Tapping a chapter row on the title screen pushes `Route.Reader(ref, chapterUrl)` on the current tab's stack. A Library cover whose title has a next chapter to read (`[KD-39.1]`) among its stored shown chapters shows a play button at its bottom right, which pushes that chapter's route on the Library's stack. The title screen shows a floating play button at its bottom right, over the list and above the tabs, while its shown chapters hold a next chapter to read. It pushes that chapter's route on the current tab's stack. The reader opens the chapter at its stored position (`[CT-14.1]`), else at its first page. Reading order runs up the title screen's shown list, from its last row to its first. While a chapter shows, the next chapter's page list loads, and its pages follow the chapter's last page in the same strip or pager. Paging back past the first chapter shown opens the previous chapter at its last page. Where the next chapter's pages will go, an expressive loading indicator shows, centered, while they load, Retry if they failed, and after the first row's chapter a note that no chapter follows. A page waiting on its image shows the indicator, centered. The reader fills the screen on a black backdrop: the header and the tabs leave while it shows, and the system bars hide until a swipe from an edge. A tap in the middle of the page toggles a bar at the top with a back button, the title's and the chapter's names, and the mode menu, and the system bars with it. With it comes a page slider along the reading axis: down the right edge of a strip, else along the bottom, its first page at the right when paged right to left. Dragging it scrolls to the page under the thumb. Buttons at its ends open the previous and next chapters where the user left them. Two fingers zoom up to 4×: a page alone, reset once another page shows, or the whole strip. Zoomed, one finger pans a page, and a swipe that starts at the page's edge turns it. A zoomed strip pans sideways.~~ | ~~Mihon's model: reading runs through a title without returning to its list, nor pausing between chapters. Sources list chapters newest first (`doc/architecture/specs/sources/atsumaru.spec.md`). The shown list already leaves out hidden scanlators and outdated part chapters (`doc/architecture/specs/sources/sources.spec.md` `[KD-36]`).~~ |
| ~~`[KD-38.2]` Opening and navigation~~ | ~~Tapping a chapter row on the title screen pushes `Route.Reader(ref, chapterUrl)` on the current tab's stack. A Library cover whose title has a next chapter to read (`[KD-39.1]`) among its stored shown chapters shows a play button at its bottom right, which pushes that chapter's route on the Library's stack. The title screen shows a floating play button at its bottom right, over the list and above the tabs, while its shown chapters hold a next chapter to read. It pushes that chapter's route on the current tab's stack. A chapter row numbered above the next chapter to read (`[KD-39.2]`) first opens a dialog, "Skip ahead?", that names the next chapter, with Cancel and Read; only Read pushes the row's route. A row without a number, and another scanlator's copy of the next chapter, open at once. The reader opens the chapter at its stored position (`[CT-14.1]`), else at its first page. Reading order runs up the title screen's shown list, from its last row to its first. While a chapter shows, the next chapter's page list loads, and its pages follow the chapter's last page in the same strip or pager. Paging back past the first chapter shown opens the previous chapter at its last page. Where the next chapter's pages will go, an expressive loading indicator shows, centered, while they load, Retry if they failed, and after the first row's chapter a note that no chapter follows. A page waiting on its image shows the indicator, centered. The reader fills the screen on a black backdrop: the header and the tabs leave while it shows, and the system bars hide until a swipe from an edge. A tap in the middle of the page toggles a bar at the top with a back button, the title's and the chapter's names, and the mode menu, and the system bars with it. With it comes a page slider along the reading axis: down the right edge of a strip, else along the bottom, its first page at the right when paged right to left. Dragging it scrolls to the page under the thumb. Buttons at its ends open the previous and next chapters where the user left them. Two fingers zoom up to 4×: a page alone, reset once another page shows, or the whole strip. Zoomed, one finger pans a page, and a swipe that starts at the page's edge turns it. A zoomed strip pans sideways.~~ | ~~Mihon's model: reading runs through a title without returning to its list, nor pausing between chapters. Sources list chapters newest first (`doc/architecture/specs/sources/atsumaru.spec.md`). The shown list already leaves out hidden scanlators and outdated part chapters (`doc/architecture/specs/sources/sources.spec.md` `[KD-36]`). Finishing a chapter raises progress to its number, which marks every chapter before it read, so a stray tap past the next chapter would otherwise skip chapters.~~ |
| ~~`[KD-38.3]` Opening and navigation~~ | ~~Tapping a chapter row on the title screen pushes `Route.Reader(ref, chapterUrl)` on the current tab's stack. A Library cover whose title has a next chapter to read (`[KD-39.1]`) among its stored shown chapters shows a play button at its bottom right, which pushes that chapter's route on the Library's stack. The title screen shows a floating play button at its bottom right, over the list and above the tabs, while its shown chapters hold a next chapter to read. It pushes that chapter's route on the current tab's stack. A chapter row numbered above the next chapter to read (`[KD-39.2]`) first opens a dialog, "Skip ahead?", that names the next chapter, with Cancel and Read; only Read pushes the row's route. A row without a number, and another scanlator's copy of the next chapter, open at once. The reader opens the chapter at its stored position (`[CT-14.1]`), else at its first page. Reading order runs up the title screen's shown list, from its last row to its first. While a chapter shows, the next chapter's page list loads, and its pages follow the chapter's last page in the same strip or pager. Paging back past the first chapter shown opens the previous chapter at its last page. Where the next chapter's pages will go, an expressive loading indicator shows, centered, once they have been loading for 150 ms, Retry if they failed, and after the first row's chapter a note that no chapter follows. A page waiting on its image shows the indicator, centered, once it has waited 150 ms. The reader fills the screen on a black backdrop: the header and the tabs leave while it shows, and the system bars hide until a swipe from an edge. A tap in the middle of the page toggles a bar at the top with a back button, the title's and the chapter's names, and the mode menu, and the system bars with it. With it comes a page slider along the reading axis: down the right edge of a strip, else along the bottom, its first page at the right when paged right to left. Dragging it scrolls to the page under the thumb. Buttons at its ends open the previous and next chapters where the user left them. Two fingers zoom up to 4×: a page alone, reset once another page shows, or the whole strip. Zoomed, one finger pans a page, and a swipe that starts at the page's edge turns it. A zoomed strip pans sideways.~~ | ~~Mihon's model: reading runs through a title without returning to its list, nor pausing between chapters. Waits shorter than 150 ms, mostly pages read from disk, show no indicator, which would only flash. Sources list chapters newest first (`doc/architecture/specs/sources/atsumaru.spec.md`). The shown list already leaves out hidden scanlators and outdated part chapters (`doc/architecture/specs/sources/sources.spec.md` `[KD-36]`). Finishing a chapter raises progress to its number, which marks every chapter before it read, so a stray tap past the next chapter would otherwise skip chapters.~~ |
| `[KD-38.4]` Opening and navigation | Tapping a chapter row on the title screen pushes `Route.Reader(ref, chapterUrl)` on the current tab's stack. A Library cover whose title has a next chapter to read (`[KD-39.1]`) among its stored shown chapters shows a play button at its bottom right, which pushes that chapter's route on the Library's stack. The title screen shows a floating play button at its bottom right, over the list and above the tabs, while its shown chapters hold a next chapter to read. It pushes that chapter's route on the current tab's stack. A chapter row numbered above the next chapter to read (`[KD-39.2]`) first opens a dialog, "Skip ahead?", that names the next chapter, with Cancel and Read; only Read pushes the row's route. A row without a number, and another scanlator's copy of the next chapter, open at once. The reader opens the chapter at its stored position (`[CT-14.1]`), else at its first page. Reading order runs up the title screen's shown list, from its last row to its first. While a chapter shows, the next chapter's page list loads, and its pages follow the chapter's last page in the same strip or pager. Paging back past the first chapter shown opens the previous chapter at its last page. Where the next chapter's pages will go, an expressive loading indicator shows, centered, once they have been loading for 150 ms, Retry if they failed, and after the first row's chapter a note that no chapter follows. A page waiting on its image shows the indicator, centered, once it has waited 150 ms. The reader fills the screen on a black backdrop: the header and the tabs leave while it shows, and the system bars hide until a swipe from an edge. A tap in the middle of the page, once no second tap follows it within Android's double-tap timeout, toggles a bar at the top with a back button, the title's and the chapter's names, and the mode menu, and the system bars with it. With it comes a page slider along the reading axis: down the right edge of a strip, else along the bottom, its first page at the right when paged right to left. Dragging it scrolls to the page under the thumb. Buttons at its ends open the previous and next chapters where the user left them. Two fingers zoom up to 4×: a page alone, reset once another page shows, or the whole strip. Zoomed, one finger pans a page, and a swipe that starts at the page's edge turns it. A zoomed strip pans sideways. A double tap zooms the shown page, or the strip, in to 2× about the tap, animated, and a double tap while zoomed in zooms back out. | Mihon's model: reading runs through a title without returning to its list, nor pausing between chapters. Waits shorter than 150 ms, mostly pages read from disk, show no indicator, which would only flash. Sources list chapters newest first (`doc/architecture/specs/sources/atsumaru.spec.md`). The shown list already leaves out hidden scanlators and outdated part chapters (`doc/architecture/specs/sources/sources.spec.md` `[KD-36]`). Finishing a chapter raises progress to its number, which marks every chapter before it read, so a stray tap past the next chapter would otherwise skip chapters. Double tap zooms as in Mihon. |
| ~~`[KD-39]` Resume~~ | ~~An unfinished chapter reopens at the page last shown. Finishing a chapter forgets its position.~~ | ~~Leaving mid-chapter keeps the place, and a reread starts over.~~ |
| ~~`[KD-39.1]` Resume~~ | ~~Only a title's next chapter to read keeps the page last shown: the first chapter, in reading order, whose number `effectiveProgress` (`[CT-5.1]`) does not cover. A chapter without a number is never next. Any other chapter opens at its first page, a read chapter included, even if it kept a page before progress covered it. Finishing an unread chapter forgets the page. The title screen shows the page on that chapter's row as "Page N", counted from 1.~~ | ~~Leaving mid-chapter keeps the place, and a reread starts over. One place per title is all the title screen and the library need.~~ |
| `[KD-39.2]` Resume | Only a title's next chapter to read keeps the page last shown: the first chapter, in reading order, whose number overlay progress (`[CT-5.2]`) does not cover. A chapter without a number is never next. Any other chapter opens at its first page, a read chapter included, even if it kept a page before progress covered it. Finishing an unread chapter forgets the page. The title screen shows the page on that chapter's row as "Page N", counted from 1. | Leaving mid-chapter keeps the place, and a reread starts over. One place per title is all the title screen and the library need. |
| ~~`[KD-42]` Reading activity~~ | ~~Showing a page of the next chapter to read, or finishing an unread chapter, stamps the title's `last_read.read_at`. A shelf sorts each title by the newer of that stamp and its newest stored read (`doc/architecture/specs/app.spec.md` `[CT-10.5]`). History still lists only the backend's reads.~~ | ~~Mihon's model: the title being read comes first in the library. The backend records a read only when progress rises, and the history feed reaches the app later still.~~ |
| `[KD-42.1]` Reading activity | Showing a page of the next chapter to read, or finishing an unread chapter, stamps the title's `title_activity.read_at`. A title's newest read is the newer of that stamp and every backend read ever ingested for it, and a History refresh never lowers it. A shelf sorts each title by it (`doc/architecture/specs/app.spec.md` `[CT-10.6]`). Finishing an unread chapter also extends the title's local History run (`doc/architecture/specs/app.spec.md` `[KD-44]`), so History lists a read the backend has not recorded yet. | Mihon's model: the title being read comes first in the library. The backend records a read only when progress rises, and the history feed reaches the app later still. A History refresh replaces `history_row`, so shelf order must not depend on how much history is stored. |
| `[KD-43]` Download seam | The saved page references `chapter.id` (`[CT-14.1]`). `ReaderRepository.pages(chapter)` stays the single place pages come from, so a download store can answer it later. No download table ships. | `[NG-4.1]` stands; this only keeps the seam open. Chapter ids survive refetches (`doc/architecture/specs/sources/sources.spec.md` `[CT-13.2]`), so downloads can attach to them without changing existing tables. |
| `[KD-40]` Load failures | A chapter whose page list fails to load shows an error with Retry in place of its pages. A page whose image fails shows Retry in its place. | A page never shown must not finish a chapter (`[CT-6.4]`). |

## Outcome

- ~~`[SO-4]` Finishing a chapter raises MangaBaka progress without user action, and a chapter list
  shows as read every chapter the progress covers, decimal chapters included. — demonstrated by
  `[VC-4.1.1]`, `[VC-5]`, `[VC-31]`~~
- `[SO-4.1]` Finishing a chapter shows it read at once in its chapter list and in History, offline
  included, and a chapter list shows as read every chapter the progress covers, decimal chapters
  included. Online, the title's status, progress and History row then show the backend's answer,
  without a pull. Status, rating and progress changes made offline show at once and reach the
  backend as one write per title once a network returns, even after the app was killed. A write
  the backend refuses reverts to the backend's values and says it failed; a transient failure
  stays queued. — demonstrated by `[VC-4.1.1]`, `[VC-5]`, `[VC-31.2]`, `[VC-36]`, `[VC-37]`,
  `[VC-38]`, `[VC-39]`
- `[SO-7]` The reader opens a long-strip title as a vertical strip and any other title paged, in the
  direction the backend gives, else right to left for manga and left to right otherwise. The user
  can override the mode per title. — demonstrated by `[VC-11]`
- `[SO-12]` The reader shows a chapter's pages through its source's own client.
  — demonstrated by `[VC-3]`, `[VC-32]`, `[VC-42]`
- ~~`[SO-21]` Tapping a chapter opens it where the user left it, and reading past its last page
  continues into the next chapter.~~
- ~~`[SO-21.1]` Tapping the next chapter to read opens it where the user left it, and its row says
  which page that is. Any other chapter opens at its first page. Reading past a chapter's last page
  continues into the next chapter.~~
- ~~`[SO-21.2]` Tapping the next chapter to read opens it where the user left it, and its row says
  which page that is. Any other chapter opens at its first page. Reading past a chapter's last page
  runs on into the next chapter's pages, loaded while the chapter showed. — demonstrated by
  `[VC-29.1]`, `[VC-30]`, `[VC-34]`, `[VC-35]`, `[VC-40]`~~
- `[SO-21.3]` Tapping the next chapter to read opens it where the user left it, and its row says
  which page that is. Any other chapter opens at its first page, after the user confirms skipping
  ahead when it is numbered past the next chapter. Reading past a chapter's last page runs on into
  the next chapter's pages, loaded while the chapter showed. — demonstrated by `[VC-29.1]`,
  `[VC-30]`, `[VC-34]`, `[VC-35]`, `[VC-40]`, `[VC-41]`
- `[SO-22]` Starting the next chapter to read moves its title to the top of its library shelf,
  before the backend records a read. — demonstrated by `[VC-33]`

## Contracts

### [CT-12] Backend members

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/Backend.kt`

Added to `doc/architecture/specs/backend/backend.spec.md` `[CT-1.6]`:

```kotlin
enum class ReadingDirection { Ltr, Rtl }

interface Backend {
    suspend fun entry(ref: MediaRef): ListEntry?                   // null when the library lacks it
    suspend fun readingDirection(ref: MediaRef): ReadingDirection? = null
}
```

`readingDirection` answers null when the backend does not know: the reader then uses `[CT-9.3]`'s
kind default. `MangaBakaBackend` maps them, and completes
`doc/architecture/specs/backend/mangabaka.spec.md` `[CT-16]`:

| Backend | MangaBaka |
| --- | --- |
| `entry` | `GET /v1/my/library/{id}`; a 404 is `null` |
| `Media.longStrip` | In `details` only: the `tags` of `GET /v2/series/{id}?schema=full` hold tag id 93 (`Work Info > Page Layout > Longstrip`). `/v2/series/batch` carries no tags, so `media` keeps `false`. |
| `MediaDetails.chapters` | `total_chapters` |
| `readingDirection` | `GET /v1/series/{id}/collections`: the `reading` of the first collection whose `language.iso` equals the series' `original_language`, else of the first collection, else `null`. Further pages are read until a match or the end. |

### ~~[CT-14] Reader store~~

~~Reader tables extended `[CT-4.5]` by `progress_outbox`, `last_read` and `reading_mode` through additive migrations.~~

### [CT-14.1] Reader store

Kind: schema · Anchor: `app/src/main/sqldelight/app/koma/data/db/Reader.sq`

```sql
-- User data: cleared at sign-out.
CREATE TABLE pending_write (
  backend TEXT NOT NULL, media_id TEXT NOT NULL,
  status TEXT, progress REAL, score REAL,     -- null: unchanged; score 0 clears the rating
  revision INTEGER NOT NULL,
  queued_at INTEGER NOT NULL,
  PRIMARY KEY (backend, media_id)
);
CREATE TABLE title_activity (
  backend TEXT NOT NULL, media_id TEXT NOT NULL,
  read_at INTEGER,                            -- [KD-42.1]
  chapter INTEGER REFERENCES chapter (id) ON DELETE SET NULL,
  page INTEGER,                               -- from 0, on chapter while it is next to read
  PRIMARY KEY (backend, media_id)
);

-- Public: kept across sign-outs.
CREATE TABLE reading_mode (
  backend TEXT NOT NULL, media_id TEXT NOT NULL, mode TEXT NOT NULL,
  PRIMARY KEY (backend, media_id)
);
```

The tables belong to schema version 1 of `koma.db` (`doc/architecture/specs/app.spec.md`
`[CT-4.6]`), and their queries live in `Reader.sq`. `mode` holds a `ReadingMode` name. The store
holds no read flags (`[KD-13]`). `title_activity` holds one row per title: `read_at` (epoch ms,
`[KD-42.1]`), and the saved page of its next chapter to read (`[KD-39.2]`), as `chapter`, a
`chapter.id` (`doc/architecture/specs/sources/sources.spec.md` `[CT-13.2]`), and `page`, from 0.
`chapter` null means no saved page, whatever `page` holds; a chapter the source stops listing nulls
it, and a refetch that reorders the list keeps it. Showing a page of the next chapter writes
`read_at`, `chapter` and `page`. Finishing an unread chapter writes `read_at` and clears `chapter`
and `page`. `Store.clearUserData` clears `pending_write` and `title_activity`.
`AccountRepository.signIn` clears user data before starting authentication, so new credentials
never receive the previous account's queue. `reading_mode` is kept across sign-outs, like
`excluded_scanlator`. `pending_write`, `reading_mode` and `title_activity` join the merged-series
id rewrite in `doc/architecture/specs/app.spec.md` `[CT-11.1]`.

### ~~[CT-5.1] Read state~~

~~Read state passed `effectiveProgress`, the larger of the entry's progress and the outbox row's.~~

### [CT-5.2] Read state

Kind: invariant · Anchor: `app/src/main/kotlin/app/koma/data/LibraryRepository.kt`

```kotlin
fun chapterNumber(number: Float): Double? = number.takeIf { it >= 0f }?.toString()?.toDouble()
fun isChapterRead(number: Double?, progress: Double?): Boolean =
    number != null && number <= (progress ?: 0.0)

// LibraryRepository.entry(ref)'s overlay of library_entry and pending_write
val progress = maxOf(entry?.progress ?: 0.0, pending?.progress ?: 0.0)
```

Chapter numbers compare exactly: progress 4 leaves chapter 4.5 unread. Mihon gives `-1` for a
chapter with no number, which is never shown read and never moves progress. The `Float` goes
through its decimal string, so chapter `10.1f` equals progress `10.1`; `chapter.number` stores
that value, so SQL compares it to progress exactly. Every read state passes the overlay's
progress, both the title screen's and the unread badge's SQL aggregate
(`doc/architecture/specs/sources/sources.spec.md` `[KD-33.1]`). A queued write therefore shows as
read before the backend has it.

### ~~[CT-6.1] Progress push~~

~~Finishing a chapter raised one `progress_outbox` row, which a flush wrote to the backend.~~

### ~~[CT-6.2] Progress push~~

~~A progress write completed a `Reading` status at the stored details' known `chapters`, whatever
the publication.~~

### ~~[CT-6.3] Progress push~~

~~A flush dropped the snapshot's progress when the backend's entry was `Completed`.~~

### [CT-6.4] Progress push

Kind: invariant · Anchor: `app/src/main/kotlin/app/koma/data/LibraryRepository.kt#flush`

A chapter is finished when its last page's image has loaded and is visible. In paged mode, the
pager must settle on that page. Finishing chapter `c` with `n = chapterNumber(c.chapter_number)`
and `n > ` the overlay's progress (`[CT-5.2]`) runs one transaction that raises
`pending_write.progress` to `n`, stamps `title_activity.read_at`, clears the saved page and
extends the title's local History run (`doc/architecture/specs/app.spec.md` `[KD-44]`). The chapter
list reads the overlay, so the chapter shows read at once. The flush then writes the backend, reads
`entry(ref)` back into `library_entry`, and syncs newer reads, so the title and History show the
backend's values.

```kotlin
class LibraryRepository {
    suspend fun setStatus(ref: MediaRef, status: ListStatus)   // queues; never throws IOException
    suspend fun setScore(ref: MediaRef, score: Double)         // queues; 0 clears
    suspend fun queueProgress(ref: MediaRef, progress: Double, generation: Int)
    suspend fun flush(only: MediaRef? = null)   // in-process trigger; OutboxWorker calls flush()
    val rejections: SharedFlow<MediaRef>
}
```

Queueing coalesces into the title's `pending_write` row inside one transaction: `status` and
`score` take the newest value, `progress` the max of the row's, the stored entry's and the new
value, and `revision` increments. A progress the stored entry or the row already covers queues
nothing. The overlay shows the row's `status` and `score` when set. A title absent from
`library_entry` with a pending row shows only on its title screen until the backend confirms it.

Flushing a row, from a snapshot of its fields and `revision`:

1. Read `remote = backend.entry(ref)`. Drop the snapshot's progress when `remote`'s progress
   covers it. Drop a score-only snapshot when `remote` is null. If nothing is left to send, store
   `remote` and delete the row when its `revision` is unchanged.
2. Without a snapshot status, a progress write takes a status: no entry, `Planning`,
   `Considering`, `Paused` or `Dropped` becomes `Reading`; `Reading` and `Rereading` stay, and a
   `Completed` entry receives the progress alone and stays `Completed`. When the stored details
   (fetched when missing) give `publication` `Completed`, a known `chapters` and `p ≥ chapters`, a
   `Reading` status becomes `Completed`. Any other publication never completes: a running series'
   `chapters` counts only the chapters released so far.
3. Call `addEntry` when `remote` is null, else `updateEntry`, with the fields left.
4. Read `entry(ref)` again and store it, or delete `library_entry` when it answers null. Delete the
   row when its `revision` is unchanged; otherwise it stays for the next pass.
5. After a progress write, run the newer-reads sync (`doc/architecture/specs/app.spec.md`
   `[CT-13]`).

```mermaid
sequenceDiagram
  participant R as Reader
  participant DB as SQLite
  participant F as Flusher
  participant B as Backend
  R->>DB: pending_write.progress = max, read_at = now, clear page, local history run
  DB-->>R: chapter list and History show the read
  R->>F: flush(ref)
  F->>B: entry(ref)
  F->>B: addEntry / updateEntry
  F->>B: entry(ref)
  F->>DB: library_entry = answer, delete row if revision unchanged
  F->>B: readEvents(since newest seen)
  F->>DB: history_row runs, title_activity.read_at
  Note over F,B: IOException: row stays, OutboxWorker waits for a network
```

Rows flush in `queued_at` order, under `Store.generation` and only while signed in.
`SignedOutException` stops the flush. `RejectedWriteException`, which a backend throws for a write
it will refuse again (`doc/architecture/specs/backend/backend.spec.md`), discards the snapshot's
fields and preserves fields that changed in flight. The flush stores a fresh `entry(ref)` when it
answers, deletes the local History runs covered by the refused progress, and emits the ref on
`rejections`. An open title screen shows its existing save failure.
Any other `IOException` stops the flush and keeps the row. A progress write the flush drops as
covered (step 1) also deletes the title's local History run. `OutboxWorker` answers `retry` while
rows remain after a failed flush, and `success` otherwise. Progress never decreases through the
app.

### ~~[CT-9.2] Reading mode~~

~~The direction was kept in Discover's `cache` table.~~

### [CT-9.3] Reading mode

Kind: invariant · Anchor: `app/src/main/kotlin/app/koma/data/ReaderRepository.kt#mode`

```kotlin
enum class ReadingMode { LongStrip, PagedLtr, PagedRtl }

val details = mediaRepository.loadDetails(ref)
val direction = try { backend.readingDirection(ref) } catch (e: IOException) { null }
val mode = readingMode?.mode
    ?: when {
        details.media.longStrip -> ReadingMode.LongStrip
        (direction ?: if (details.media.kind == Kind.Manga) ReadingDirection.Rtl else ReadingDirection.Ltr) ==
            ReadingDirection.Rtl -> ReadingMode.PagedRtl
        else -> ReadingMode.PagedLtr
    }
```

`readingMode` is the title's `reading_mode` row, written only by the user's choice. `direction` is
read when a title that is not a long strip first opens, and again by a title pull
(`doc/architecture/specs/app.spec.md` `[CT-13]`). It is kept in `media.direction`
(`doc/architecture/specs/app.spec.md` `[CT-4.6]`), null until asked. Paged right to left shows the first page at the right and advances
leftward. Changing the mode keeps the current page.

## Acceptance

Tests run on the JVM under Robolectric. They stub MangaBaka's API and Atsumaru's with
`FakeNetwork`. The harness records image URLs and normally returns image failures.

- `[VC-3]` Given a title bound to the Atsumaru stub, when a chapter whose stubbed page list holds
  three images opens in the reader, then the reader shows those three images, loaded from the
  stub's `/static/pages/…` URLs. — demonstrates `[SO-12]`
- ~~`[VC-4]` Given remote progress 4 and stubbed chapters 1, 2, 4, 4.5 and one without a number,
  when the chapter list opens, then 1, 2 and 4 show read, and 4.5 and the unnumbered one show
  unread.~~
- ~~`[VC-4.1]` Given remote progress 4, stubbed chapters 4.5 and 5, and the stub offline, when
  chapter 4.5's last page is shown and the chapter list reopens, then 4.5 shows read and 5 shows
  unread.~~
- `[VC-4.1.1]` Given remote progress 4, stubbed chapters 4.5 and 4.6, and the stub offline, when
  chapter 4.5's last page is shown and the chapter list reopens, then 4.5 shows read and 4.6 shows
  unread. — demonstrates `[SO-4]`
  A listed chapter 5 would hide chapter 4.5 under the existing outdated-part filter.
- `[VC-5]` Given remote progress 4 with state `plan_to_read`, when chapter 4.5's last page is shown,
  then the stub receives `PATCH /v1/my/library/{id}` with `progress_chapter: 4.5` and
  `state: "reading"`. Given no entry, it receives `POST` instead. When chapter 3 is finished
  instead, the stub receives no write. When the stub is offline, the write arrives on the next
  launch. — demonstrates `[SO-4]`
- ~~`[VC-10]` Given a binding and an outbox row for series `5`, when the stub answers series `5`
  with `state: merged` and `merged_with: 9`, then both rows move to `9` and the next progress write
  targets `/v1/my/library/9`.~~
- `[VC-11]` Given stub series A whose details' `tags` hold tag 93, B a manhwa with no such tag and
  no collection, C a manhwa whose only collection reads `rtl`, and D a manga with no collection,
  when each opens in the reader, then A is a long strip, B is paged left to right, and C and D are
  paged right to left. After the user switches B to long strip, B reopens as a long strip. When the
  collections endpoint answers 500 on C's first opening with no cached direction, C opens paged
  left to right. — demonstrates `[SO-7]`
- ~~`[VC-29]` Given a chapter of three stubbed pages, when the user leaves it on its second page and
  reopens it, then it opens on its second page. After its last page has been shown, it reopens on
  its first page.~~
- `[VC-29.1]` Given progress 0 and chapter 1 of three stubbed pages, when the user leaves it on its
  second page, then its row says "Page 2" and it reopens on its second page. After its last page
  has been shown, it reopens on its first page. Given progress 1 instead, chapter 1 left on its
  second page shows no page and reopens on its first page. — demonstrates `[SO-21.3]`
- `[VC-30]` Given stubbed chapters 2 and 1, listed newest first, of two pages each, when chapter 1
  opens and the user pages past its last page, then chapter 2's first image loads from its stub
  URL. Paging back past chapter 2's first page shows chapter 1's last page. — demonstrates
  `[SO-21.3]`
- `[VC-34]` Given stubbed chapters 2 and 1 of two pages each and a long strip, when chapter 1
  opens, then chapter 2's page list has been requested, and scrolling past chapter 1's last page
  shows chapter 2's first page, and scrolling back shows chapter 1's last page without reloading
  it. Given chapter 2's page list answering 500, the place after chapter 1 shows Retry, and Retry
  after the stub recovers shows chapter 2 there. — demonstrates `[SO-21.3]`
- ~~`[VC-31]` Given an entry `completed` at progress 3, when chapter 4's last page is shown, then the
  stub receives no write, then or on the next launch. Given a queued write and the stub offline,
  when the user signs out and back in, then the stub receives no write. — demonstrates `[SO-4]`~~
- ~~`[VC-31.1]` Given an entry `completed` at progress 3, when chapter 4's last page is shown, then
  the stub receives no write, then or on the next launch. Given a queued write and the stub
  offline, when the user signs out and back in, then the stub receives no write. Given a queued
  status change and the stub offline, when the user taps Sign out, then a dialog says 1 title has
  unsent changes; Cancel keeps the user signed in and the change queued. Confirming signs out, and
  after signing back in online the stub receives no write. With nothing queued, Sign out signs out
  without a dialog. — demonstrates `[SO-4.1]`, `doc/architecture/specs/app.spec.md` `[SO-11]`~~
- `[VC-31.2]` Given an entry `completed` at progress 3, when chapter 4's last page is shown, then
  the stub receives one `PATCH` carrying `progress_chapter: 4` and no `state`, and the title still
  shows Completed at progress 4. Given a queued write and the stub offline, when the user signs
  out and back in, then the stub receives no write. Given a queued status change and the stub
  offline, when the user taps Sign out, then a dialog says 1 title has unsent changes; Cancel keeps
  the user signed in and the change queued. Confirming signs out, and after signing back in online
  the stub receives no write. With nothing queued, Sign out signs out without a dialog. —
  demonstrates `[SO-4.1]`, `doc/architecture/specs/app.spec.md` `[SO-11]`
- `[VC-32]` Given a page list stub answering 500, when the chapter opens, then the reader shows
  Retry, and Retry after the stub recovers shows the pages. Given a chapter whose last image fails,
  when the user reaches it, then the stub receives no progress write. — demonstrates `[SO-12]`
- `[VC-33]` Given titles at progress 1, one with a stored read at 2 s and one at 0.5 s, when at
  1 s a third shows a page of chapter 2 and at 1.5 s a fourth finishes chapter 2, then the shelf
  lists them 2 s, 1.5 s, 1 s, 0.5 s. A fifth that shows a page of the read chapter 1, then
  finishes it, stays after every title with a read. — demonstrates `[SO-22]`
- `[VC-36]` Given entry progress 4 with state `plan_to_read`, a delayed `PATCH` reply, and a second
  `GET /v1/my/library/{id}` answering `state: completed`, progress 4.5, when chapter 4.5's last
  page shows, then 4.5 shows read before the `PATCH` answers. Afterwards the title's status shows
  Completed, which only the backend's reply holds, and History shows "Ch. 4.5" from the events
  reply, with no pull. — demonstrates `[SO-4.1]`
- `[VC-37]` Given the stub offline, when the user sets Completed and rates 4 on a library title,
  then both show at once and no failure shows. After a reload with the stub online and the flush
  run, the stub receives one `PATCH` with `state: completed` and `rating: 80`. Given the stub
  offline, when chapters 4.5 and 4.6 finish and the status is set to Paused, then once online the
  stub receives exactly one write for the title, carrying `progress_chapter: 4.6` and
  `state: paused`. — demonstrates `[SO-4.1]`
- `[VC-38]` Given a `PATCH` answering 422, when the user sets Dropped, then the status returns to
  the backend's, the save failure shows, and no row remains queued. Given 503 instead, Dropped
  stays shown and the flush is scheduled again. — demonstrates `[SO-4.1]`
- `[VC-39]` Given progress 4 and the stub offline, when chapter 4.5's last page shows, then History
  shows the title as "Ch. 4.5" at once. Once online, with the events stub answering event `e9`
  from 4 to 4.5, History shows exactly one row for the read, whose id is `e9`. Given a `PATCH`
  answering 422 instead, the row leaves History. — demonstrates `[SO-4.1]`
- `[VC-35]` Given progress 1 and stubbed chapters 3, 2 and 1, when the user taps the play button on
  the title's Library cover, then chapter 2 opens on its first page. Left on its second page, the
  play button reopens it there. Given progress 2 and chapters 2 and 1, the cover shows no play
  button. — demonstrates `[SO-21.3]`
- `[VC-40]` Given progress 1 and stubbed chapters 3, 2 and 1, when the user taps the title screen's
  play button, then chapter 2 opens on its first page. Left on its second page, the play button
  reopens it there. Given progress 2 and chapters 2 and 1, the title screen shows no play button.
  — demonstrates `[SO-21.3]`
- `[VC-41]` Given progress 1 and stubbed chapters 3, 2 and 1, when the user taps chapter 3's row,
  then a dialog naming "Chapter 2.0" shows. Cancel closes it and the reader stays closed. Tapping
  the row again then Read opens chapter 3. `ChapterRowTest` proves that neither another scanlator's
  chapter 2 nor an unnumbered chapter skips ahead. — demonstrates `[SO-21.3]`

- `[VC-42]` Opening a strip on an uncached page taller than the viewport requests only its image
  before the first scroll, even with the following chapter loaded. A downloaded tall PNG or a
  cached quarter-turned JPEG reserves its oriented height while the image is still pending. —
  demonstrates `[SO-12]`

## Caveats

- `[C-13]` MangaBaka's series collections are beta (`[KD-26]`). Their failure only loses the
  edition direction in `[CT-9.3]`.
- `[C-16]` `ChapterRowTest` already proves `[CT-5.2]`'s exact comparison and unnumbered chapters.
  `[VC-4.1.1]` adds only the queued write.
- `[C-17]` `GET /v1/my/library/{id}` needs a session, so its reply shape and its 404 for a missing
  entry are unverified.
- `[C-18]` Which MangaBaka 4xx replies a valid write can receive is unverified (`[C-17]`), so the
  statuses that `RejectedWriteException` covers may need narrowing after authenticated
  qualification.
