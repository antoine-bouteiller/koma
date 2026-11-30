---
title: Koma Discover
status: implementing
author: Antoine Bouteiller
date: 2026-11-30
module:
  - app/src/main/kotlin/app/koma/discover/
  - app/src/main/kotlin/app/koma/data/
  - app/src/main/kotlin/app/koma/ui/KomaApp.kt
  - app/src/main/kotlin/app/koma/settings/LibrarySettingsView.kt
  - app/src/main/sqldelight/
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/backend/backend.spec.md
  - doc/architecture/specs/backend/mangabaka.spec.md
---

# Koma Discover

## Why

Finding something to read happens inside Koma, from the backend rather than from a source. The
Discover tab lists MangaBaka's public charts and personalized recommendations, with its
cross-site rating on every card. Today the tab shows an empty state.

- `[G-1]` Discover manga, manhwa and manhua from the backend's trending, top-rated and popular
  lists, with the backend's score on every card and title screen.
- `[G-2]` Use MangaBaka's personalized recommendations in Discover's For Me feed.
- `[G-9]` Search the backend's catalog by title from Discover.
- `[G-10]` Keep adult titles out of Discover unless the reader allows them.

## Design

| Decision | Choice | Rationale |
| --- | --- | --- |
| ~~`[KD-27]` Rate limit~~ | ~~Every feed used the search rate limit and the feed cache.~~ | |
| `[KD-27.1]` Rate limit | `MangaBakaBackend` retries a 429 after its `Retry-After`. A matching public feed page less than 15 minutes old is reused. Older pages are refreshed on the next load and remain available if the request fails. | Public feeds use MangaBaka's search budget. For Me uses its default budget and is `no-store` (`doc/architecture/specs/backend/mangabaka.spec.md` `[C-4.2]`, `[CT-18]`). |
| `[KD-46]` Discover root | A header holding the search field (`[KD-48]`) and the kind chips, then one horizontal row per feed, in order: For Me, Trending, Top rated, Popular. A row shows its feed's first page. Its title opens the feed's page (`[KD-47]`), and so does a trailing Show more card, present only while `hasNext`. A row whose feed is unsupported is hidden. For Me's row follows `[CT-11.2]`. A public row that fails with nothing cached shows a retry in its place. | One screen previews every feed, and each feed's full list is one tap away. |
| `[KD-47]` Feed page | A full-page vertical grid of the same cards over one feed, with the root's kind selection, through a Paging 3 `PagingSource` over `discover`. It starts at page 1 and loads the next page near the end while `hasNext`. | Paging is already the app's list pager (`doc/architecture/specs/app.spec.md` `[KD-43]`), and it bounds memory on a long scroll. |
| `[KD-48]` Search | The root's header field. Submitting a nonblank query opens a results page, built like the feed page over `search`, in the backend's relevance order and with the root's kind selection. Typing sends no request. Result pages are not cached. | Search shares the 30-per-minute search budget (`doc/architecture/specs/backend/mangabaka.spec.md` `[C-4.2]`), which searching on each keystroke would exhaust. |
| `[KD-49]` Adult content | Settings → Library's Hide adult titles switch (`[CT-26]`), on by default. While it is on, every Discover request, rows, feed pages, search and For Me included, sends `Filters(adult = false)`. Library, History and the title screen ignore it. `cache` keys carry the filters, so a page cached under one setting never answers the other. | Public requests carry no credentials (`doc/architecture/specs/backend/mangabaka.spec.md` `[KD-9]`), so no account preference filters them, and 22 of MangaBaka's 50 most popular titles are erotica or pornographic. Filtering on the server keeps pages full. The library holds only titles the reader chose. |

## Outcome

- ~~`[SO-1]` The Discover tab lists MangaBaka trending, top-rated and popular titles, filterable by
  manga, manhwa and manhua, each card showing the MangaBaka rating. — demonstrated by `[VC-16]`,
  `[VC-18]`~~
- `[SO-1.1]` The Discover tab shows one row each for For Me, Trending, Top rated and Popular,
  filterable by manga, manhwa and manhua, each card showing the MangaBaka rating.
  — demonstrated by `[VC-16.1]`, `[VC-18]`
- `[SO-2]` Signed-in readers see For Me recommendations in backend order, with the same kind
  filter and rating as the public feeds. The public feeds remain available without recommendations.
  — demonstrated by `[VC-19]`, `[VC-20]`
- `[SO-24]` A row's title or its Show more card opens the whole feed, which loads page after page
  as the reader scrolls. — demonstrated by `[VC-43]`
- `[SO-25]` A reader searches the catalog by title from Discover's header. — demonstrated by
  `[VC-44]`
- `[SO-26]` Discover hides adult titles until the reader turns Hide adult titles off.
  — demonstrated by `[VC-45]`

## Contracts

### ~~[CT-11] Backend members~~

~~Discover supported only public feeds.~~

### ~~[CT-11.1] Backend members~~

~~`Filters` carried genres, and the adult filter and search had no defined mapping.~~

### [CT-11.2] Backend members

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/Backend.kt#discover`

Extends `doc/architecture/specs/backend/backend.spec.md` `[CT-1.6]`:

```kotlin
@Serializable enum class Feed { Trending, Top, Popular, ForMe }
data class Filters(val kinds: Set<Kind>? = null, val adult: Boolean = true) // false: no adult titles
data class Paged<T>(val items: List<T>, val hasNext: Boolean)

interface Backend {
    suspend fun search(query: String, filters: Filters, page: Int): Paged<Media>
    suspend fun discover(feed: Feed, filters: Filters, page: Int): Paged<Media>? = null // null: no such feed
}
```

`discover` answers null for an unsupported feed, which Discover hides. Discover requests For Me
only while signed in. It hides For Me when signed out or when there are no recommendations and
never substitutes a public feed for it. A For Me failure does not block the public feeds. For Me
results stay in memory for the active session. Ending that session clears them and invalidates
pending replies.

| Backend | MangaBaka |
| --- | --- |
| Feed and search page requests | `limit=20`, `type_not=novel` (`doc/architecture/specs/app.spec.md` `[NG-6]`), `type` per kind, and `not_content_rating=erotica&not_content_rating=pornographic` when `adult` is false. The For Me batch lookup uses only series ids. |
| Public `discover` | Unauthenticated `GET /v1/series/search` with `sort_by` `trending_7d`, `score_desc` or `popularity_desc`. |
| `search` | Unauthenticated `GET /v1/series/search` with `q` and no `sort_by`. |
| `discover(Feed.ForMe, …)` | `doc/architecture/specs/backend/mangabaka.spec.md` `[CT-18]`. |

### ~~[CT-15] Feed cache~~

~~The cache held all feed pages and reading directions.~~

### [CT-15.1] Feed cache

Kind: schema · Anchor: `app/src/main/sqldelight/app/koma/data/db/Cache.sq`, `app/src/main/sqldelight/app/koma/data/db/2.sqm`

```sql
create table cache (key text primary key, json text not null, fetched_at integer not null);
```

`cache` holds public feed pages for offline use. It extends
`doc/architecture/specs/app.spec.md` `[CT-4.6]` through an additive migration from the shipped
version 2, which has no `cache` table. A fresh store starts at version 3.

### [CT-25] Discover routes

Kind: api · Anchor: `app/src/main/kotlin/app/koma/ui/KomaApp.kt#Route`

Extends `Route` in `app/src/main/kotlin/app/koma/ui/KomaApp.kt`:

```kotlin
internal sealed interface Route : NavKey {
    @Serializable data class Feed(val feed: app.koma.data.Feed, val kinds: Set<Kind>?) : Route
    @Serializable data class Search(val query: String, val kinds: Set<Kind>?) : Route
}
```

Both push onto the Discover tab's stack (`doc/architecture/specs/app.spec.md` `[KD-24]`). The adult
setting is read when a list loads, not carried in the route.

### [CT-26] Adult content setting

Kind: config · Anchor: `app/src/main/kotlin/app/koma/data/DiscoverRepository.kt#hideAdult`, `app/src/main/kotlin/app/koma/settings/LibrarySettingsView.kt#LibrarySettingsView`

| Setting | Key | Values | Default |
| --- | --- | --- | --- |
| Hide adult titles | `discover.hideAdult` | `true`, `false` | `true` |

Settings → Library shows it in a Content section below Restrictions, with the subtitle "Applies to
Discover and search". It is stored through `PreferenceStore` and stays on the device across
sign-outs. Changing it reloads open Discover lists.

## Acceptance

Tests run on the JVM under Robolectric and stub MangaBaka's API with `FakeNetwork`.

- ~~`[VC-16]` Given a stub returning distinct `trending_7d` and `score_desc` payloads, when the
  Discover tab opens, then it shows the stub's titles in the stub's order.~~
- `[VC-16.1]` Given a stub returning distinct `trending_7d`, `score_desc` and `popularity_desc`
  payloads, when the Discover tab opens signed in, then the rows read For Me, Trending, Top rated
  and Popular, each with its stub's titles in the stub's order. The manhwa chip sends
  `type=manhwa` on every row, every feed request sends `limit=20` and `type_not=novel`, a card shows
  `4.2` for `rating: 84`, and public requests carry no `Authorization` header. — demonstrates
  `[SO-1.1]`
- `[VC-18]` Given a test `Backend` whose `discover` answers titles MangaBaka could not produce for
  `Trending` and `Top` and null for `Popular`, when the Discover tab opens, then it shows those
  titles and no popular feed. — demonstrates `[SO-1.1]`
- `[VC-19]` Given a signed-in test `Backend` whose `ForMe` feed returns two manhwa in an order
  different from their ratings, selecting manhwa passes the kind filter to `ForMe` and renders its
  cards in the returned order with their ratings. — demonstrates `[SO-2]`
- `[VC-20]` With Discover open, an unsupported, empty or failed For Me reply leaves the public
  feeds usable. When the session ends, its recommendation cards disappear, a delayed reply cannot
  restore them, and Discover makes no new For Me request while signed out. An offline app restart
  while still signed in does not restore For Me from disk. — demonstrates `[SO-2]`
- `[VC-43]` Given a `score_desc` stub whose page 1 has a next page and whose page 2 does not, and a
  `popularity_desc` stub with no next page, the Top rated row ends with Show more and the Popular
  row does not. Tapping the Top rated title, or Show more, opens a page listing page 1. Scrolling
  to its end requests `page=2` with the root's kind selection and appends its titles, and no
  `page=3` request follows. — demonstrates `[SO-24]`
- `[VC-44]` Typing `berserk` into the header sends no request. Submitting it sends one search with
  `q=berserk`, no `sort_by`, no `Authorization` header and the root's kind selection, and shows
  the stub's titles in the stub's order. Scrolling to the end requests `page=2`. — demonstrates
  `[SO-25]`
- `[VC-45]` On a fresh install, every Discover request, the search and For Me included, sends
  `not_content_rating=erotica` and `not_content_rating=pornographic`. After Hide adult titles is
  turned off in Settings → Library, Discover requests send neither, a page cached with the filter
  is not shown, and the setting holds after an app restart. — demonstrates `[SO-26]`
