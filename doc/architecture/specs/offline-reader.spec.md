---
title: Koma offline reader
status: implemented
author: Antoine Bouteiller
date: 2026-11-30
module:
  - app/src/main/AndroidManifest.xml
  - app/src/main/kotlin/app/koma/
  - app/src/main/res/drawable/
  - app/src/main/kotlin/eu/kanade/tachiyomi/source/online/HttpSource.kt
  - app/src/main/sqldelight/
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/reader.spec.md
  - doc/architecture/specs/sources/sources.spec.md
  - doc/architecture/specs/distribution.spec.md
---

# Koma offline reader

## Why

Koma can remember where the user stopped, but cached images are not a reliable offline copy of a
chapter. The user needs to choose what to take offline, see what is still downloading, and control
how much reading material Koma fetches or keeps on the device.

## Design

- `[PI-1]` Offline reading is the same reader. Downloads supply pages, while MangaBaka still
  owns reading progress and the existing outbox still handles offline writes.
- `[PI-2]` Automation uses the chapter list the user sees. It does not add a polling schedule or
  fetch chapters the title hides.

| Decision | Choice |
| --- | --- |
| `[KD-1]` Chapter storage | Store an ordered page manifest and complete page files in app-private, non-cache storage. Keep downloads separate from the source's transient image cache. |
| `[KD-2]` Scheduling | Use one persistent chapter queue for manual and automatic requests. Network-constrained WorkManager work processes one chapter at a time outside the screen lifecycle. |
| `[KD-3]` Transfer notifications | Share one Android progress notification format and channel between chapter and APK downloads. Give each active transfer its own notification and Cancel action. The APK does not enter the chapter queue. |

## Outcome

- `[SO-1]` A user can queue one chapter or an unread batch from the title page and later open a
  completed chapter without a network. — demonstrated by `[VC-1]`, `[VC-2]`, `[VC-8]`, `[VC-11]`
- ~~`[SO-2]` Completed copies appeared in the Downloads queue.~~
- `[SO-2.1]` Settings → Downloads manages unfinished jobs. The Downloaded chapters page lists
  completed copies by title and lets the user remove them. — demonstrated by `[VC-3.1]`, `[VC-4]`,
  `[VC-10]`
- `[SO-3]` The active chapter and APK downloads show progress in Android notifications and can
  be cancelled there independently. — demonstrated by `[VC-5]`
- `[SO-4]` Downloads can follow new chapters and reading progress, and can be removed after the
  user finishes reading them. — demonstrated by `[VC-6]`, `[VC-7.1]`, `[VC-9]`

## Contracts

### ~~[CT-1] Title page and selection~~

~~Chapter rows showed text status and a separate Remove button.~~

### ~~[CT-1.1] Title page and selection~~

~~The batch download button sat in the Chapters section.~~

### [CT-1.2] Title page and selection

Kind: boundary · Anchor: `app/src/main/kotlin/app/koma/title/TitleView.kt`,
`app/src/main/kotlin/app/koma/title/ChaptersSection.kt`,
`app/src/main/kotlin/app/koma/title/TitleViewModel.kt#downloadUnread`

The title screen header has a batch download button beside the scanlator filter. It remains
available on a bound title with no scanlators. Each shown chapter row has a trailing download
control independent of the row's reader action. The circled arrow queues that exact chapter, even
if read. Waiting shows a circular indicator and an arrow. The active download animates a wavy
indicator around the arrow. Once its page count is known, the wavy ring fills with the stored
page fraction. A completed copy shows the filled check circle. Tapping it opens a
menu with Delete. A failed download shows an error icon that retries it. The controls expose their
state and action to accessibility without making the chapter row itself a download target.

| Bulk menu action | Target from the shown list in reading order |
| --- | --- |
| Next 10 | First 10 unread chapters |
| Next 25 | First 25 unread chapters |
| Next 50 | First 50 unread chapters |
| All unread | Every unread chapter |

Use the reader's order (bottom to top on the title page) and unread state, including local progress
not yet synced (`doc/architecture/specs/reader.spec.md` `[KD-38.3]`, `[CT-5.2]`). The limit applies
before deduplication: a waiting, active, or downloaded chapter in the target counts toward the
limit but does not enqueue again. A manual batch requeues failed targets. No bulk action
selects a hidden scanlator or outdated part chapter.

### [CT-2] Queue and storage lifecycle

Kind: invariant · Anchor: `app/src/main/kotlin/app/koma/data/DownloadRepository.kt`,
`app/src/main/kotlin/app/koma/data/ReaderRepository.kt#pages`

| Event | Transition |
| --- | --- |
| Enqueue or retry | Not downloaded or Failed → Waiting |
| Worker claims first waiting chapter | Waiting → Downloading |
| All pages stored | Downloading → Downloaded |
| System interrupts the transfer | Downloading → Waiting |
| Transfer fails | Downloading → Failed |
| Cancel or remove | Waiting, Downloading, Failed or Downloaded → Not downloaded |

The key is the source ID, source manga URL and chapter URL. Koma persists the order, the source
identity and enough title and chapter metadata to manage the download if the listing or binding
changes. All enqueue requests append in selection order and deduplicate by key. The worker takes
the first waiting chapter, including after restart or reconnect. Reordering affects only waiting
entries. Cancel or remove leaves the remaining entries in order.

Fetch the source's page list and stream each image through its Mihon `HttpSource`, resolving
missing image URLs the same way as the reader. Stage files until every page of a nonempty list is
stored. Only a complete manifest becomes visible to the reader. Cancelling interrupts the active
transfer and discards its staged files. A failed transfer, including a full disk, discards staged
files, exposes Retry and does not block the next chapter. An interrupted worker restores its active
chapter to the front of the waiting queue and starts it over when connected. Neither a stale
worker nor a late response can publish a copy after cancellation.

For a downloaded chapter, `ReaderRepository.pages` provides the ordered local pages before
attempting to fetch a page list. Opening it through the stored title and chapter list does not
require the source or tracker to answer. A missing download does not change the existing online
path. Removing a copy hides it from new reader openings immediately, but does not invalidate pages
already held by an open reader. Release those files after that reader no longer needs them.

### ~~[CT-3] Downloads settings~~

~~Read-ahead accepted a free-text positive chapter count.~~

### ~~[CT-3.1] Downloads settings~~

~~Completed entries appeared below the queue.~~

### [CT-3.2] Downloads settings

Kind: config · Anchor: `app/src/main/kotlin/app/koma/settings/DownloadsView.kt`,
`app/src/main/kotlin/app/koma/data/DownloadSettings.kt`

| Setting | Values | Default |
| --- | --- | --- |
| Auto delete download on read | Off, On | Off |
| Auto download new chapters | Off, On | Off |
| Auto download next chapters on read | Off, 10, 25, 50 | Off |

The read-ahead selector shows the saved count. A previously saved custom count stays in effect
until the user chooses a preset. The selector does not offer new custom counts.

Settings → Downloads shows the active chapter above the waiting queue, with progress and Cancel.
Each waiting row has reorder and Remove actions. Failed entries show Retry and Remove. Completed
copies do not appear in the queue. The Downloaded chapters row opens a separate page grouped by
stored source title. Each completed copy can be removed there, even if no title page lists it.
Queue, copies and settings stay on the device across sign-outs. Changing a setting does not
rewrite the queue or backfill chapters.

### [CT-4] Automatic triggers

Kind: event · Anchor: `app/src/main/kotlin/app/koma/data/SourceRepository.kt#enqueueNewChapters`,
`app/src/main/kotlin/app/koma/reader/ReaderViewModel.kt#shown`,
`app/src/main/kotlin/app/koma/data/ReaderRepository.kt#finish`

| Event | Enabled setting | Action |
| --- | --- | --- |
| An existing refresh discovers chapters for a library title | Auto download new chapters | Queue the newly discovered chapters that are shown and unread, in reading order. |
| The reader finishes a chapter | Auto delete download on read | Remove the downloaded copy of that exact chapter, if present. |
| The reader finishes a chapter | Auto download next chapters on read | Take the first `X` shown unread chapters after it in reading order and queue the ones not already waiting, downloading or downloaded. |

New means newly added to an already stored source list, not the initial list from a new binding.
Use the existing discovery rules (`doc/architecture/specs/sources/sources.spec.md` `[CT-22.3]`) for
library updates and title refreshes rather than polling. Persist automatic queue additions with the
new chapter records so an interrupted refresh cannot lose them. Apply the same visibility and
deduplication rules as `[CT-1.2]`. Automatic requests do not retry failed entries. Use the existing
last-page event (`doc/architecture/specs/reader.spec.md` `[CT-6.4]`) and the progress overlay after
local completion, without waiting for the tracker. Tracker edits, skipped chapters becoming read,
and page preloading do not trigger deletion or read-ahead. Closing the reader does not cancel a
finish that was already recorded. A closed reader cannot record another finish, and a finish from
a previous account session or an obsolete binding does not trigger new work.

### [CT-5] Progress notification

Kind: boundary · Anchor: `app/src/main/kotlin/app/koma/DownloadNotifications.kt`,
`app/src/main/kotlin/app/koma/update/UpdateViewModel.kt`,
`app/src/main/kotlin/app/koma/MainActivity.kt`

| Transfer | Label | Progress | Cancel |
| --- | --- | --- | --- |
| Chapter | Title and chapter | Pages stored out of total, indeterminate before the page list loads | Cancel that active chapter and proceed to the next waiting chapter |
| APK | Koma update and offered version | Bytes received out of total, indeterminate if length is unknown | Stop the request, remove the partial APK and restore the update offer |

Publish progress only while transferring and clear it when that attempt ends. Tapping the body
opens Downloads for a chapter or the update dialog for an APK. Cancel targets the displayed
attempt, not a later transfer that replaced it. Cancelling the APK must not launch the installer.
Release lookup and successful installer hand-off still follow
`doc/architecture/specs/distribution.spec.md` `[CT-3.3]`. Library refresh notifications remain
separate. When Android hides notifications, the in-app queue and update dialog still show progress.

## Acceptance

- `[VC-1]` On a title with read chapters, hidden chapters and more than 50 shown unread chapters,
  exercise each bulk option from a fresh queue. It targets exactly the requested unread window in
  bottom-to-top order. Prequeue one of those chapters and repeat the action: no duplicate or
  replacement outside the window appears. Tapping a read row's trailing button queues that exact
  chapter without opening the reader. — demonstrates `[SO-1]`
- `[VC-2]` Download two successive chapters with distinct stub images. Restart Koma with an empty
  image cache and the tracker and source unreachable. Open the first chapter from its stored title
  and read into the second. Both render in source order without requesting page lists or images.
  — demonstrates `[SO-1]`
- ~~`[VC-3]` The completed copy was removed directly from the queue.~~
- `[VC-3.1]` With A active and B, C and D waiting, move D before B and remove C. A stays active.
  Kill and restart the process before A completes. A starts over, then D downloads, then B starts.
  C never starts. Cancel B in Settings and confirm it does not publish a copy. D leaves the queue
  when complete. — demonstrates `[SO-2.1]`
- `[VC-4]` Fail the last page of a chapter after the first page has been stored. The chapter is
  not available offline, Settings shows Retry, and the next job runs. Retrying stores a complete
  copy with no staged files from the failed attempt. — demonstrates `[SO-2.1]`
- `[VC-5]` On an Android device with notifications enabled, stall a chapter transfer and an APK
  transfer while both are active. Each notification shows its own progress. Cancel the chapter.
  Invoke its old Cancel action after the next chapter starts. The next chapter continues. Cancel
  the APK: its partial file is gone, the update can be requested again, and no installer opens.
  Neither action stops the other transfer. — demonstrates `[SO-3]`
- `[VC-6]` With auto download new chapters enabled, run each existing refresh path against a source
  with an established list and new shown, hidden and already-read chapters. Only the new shown
  unread chapters queue. An initial list and a repeated refresh enqueue nothing.
  — demonstrates `[SO-4]`
- ~~`[VC-7]` The user entered a read-ahead count of 2 in Settings.~~
- `[VC-7.1]` With auto delete on and a stored custom count of 2, open a downloaded chapter and
  leave before finishing it: nothing is removed or queued. Finish it offline with unread B, C and D after it
  in reading order and B already waiting. Only the finished chapter's copy is removed and only C
  is added. A tracker-only progress increase does not remove copies or add jobs. With both
  settings back off, finishing another chapter does neither. — demonstrates `[SO-4]`
- `[VC-8]` Start and stall a chapter download from its row. The row shows an accessible progress
  indicator instead of a status label. When it finishes, tap the completed control. Delete appears
  but does not run until selected. Selecting it makes the copy unavailable. — demonstrates `[SO-1]`
- `[VC-9]` Select 10, 25, 50 or Off and restart. The selected value persists. With a previously
  saved 7, the row shows 7 until a preset is chosen. — demonstrates `[SO-4]`
- `[VC-10]` With completed copies from two titles, the queue contains neither title's copies.
  Open Downloaded chapters. The copies are grouped by title. Removing one makes only that copy
  unavailable, even when its chapter is no longer listed. — demonstrates `[SO-2.1]`
- `[VC-11]` Open a bound title with scanlators. The batch menu button is in the same header row as
  the scanlator filter. Open a bound title without scanlators. The batch menu still works.
  — demonstrates `[SO-1]`

## Caveats

- `[C-1]` Downloads do not create a separate offline library. A copy no longer reachable from its
  title's shown list can still be removed on the Downloaded chapters page.
- `[C-2]` Android may defer background work and can hide notifications. The queue remains visible
  and editable in the app while work waits.
