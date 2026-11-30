---
title: Koma Discover
status: amended
author: Antoine Bouteiller
date: 2026-11-26
module:
  - app/src/main/kotlin/app/koma/discover/
  - app/src/main/kotlin/app/koma/data/
  - app/src/main/kotlin/app/koma/ui/KomaApp.kt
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

## Design

| Decision | Choice | Rationale |
| --- | --- | --- |
| ~~`[KD-27]` Rate limit~~ | ~~Every feed used the search rate limit and the feed cache.~~ | |
| `[KD-27.1]` Rate limit | `MangaBakaBackend` retries a 429 after its `Retry-After`. Only public feed pages are read from `cache` (`[CT-15.1]`) before the network. | Public feeds use MangaBaka's search budget. For Me uses its default budget and is `no-store` (`doc/architecture/specs/backend/mangabaka.spec.md` `[C-4.2]`, `[CT-18]`). |

## Outcome

- `[SO-1]` The Discover tab lists MangaBaka trending, top-rated and popular titles, filterable by
  manga, manhwa and manhua, each card showing the MangaBaka rating. — demonstrated by `[VC-16]`,
  `[VC-18]`
- `[SO-2]` Signed-in readers see For Me recommendations in backend order, with the same kind
  filter and rating as the public feeds. The public feeds remain available without recommendations.
  — demonstrated by `[VC-19]`, `[VC-20]`

## Contracts

### ~~[CT-11] Backend members~~

~~Discover supported only public feeds.~~

### [CT-11.1] Backend members

Kind: api · Anchor: null

Extends `doc/architecture/specs/backend/backend.spec.md` `[CT-1.6]`:

```kotlin
enum class Feed { Trending, Top, Popular, ForMe }
data class Filters(val kinds: Set<Kind>? = null, val genres: List<String>? = null, val adult: Boolean? = null)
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
| `search`, public `discover` | Unauthenticated `GET /v1/series/search`, with `sort_by` `trending_7d`, `score_desc` or `popularity_desc` for the public feeds and `type_not=novel` on every call (`doc/architecture/specs/app.spec.md` `[NG-6]`). |
| `discover(Feed.ForMe, …)` | `doc/architecture/specs/backend/mangabaka.spec.md` `[CT-18]`. |

### ~~[CT-15] Feed cache~~

~~The cache held all feed pages and reading directions.~~

### [CT-15.1] Feed cache

Kind: schema · Anchor: null

```sql
create table cache (key text primary key, json text not null, fetched_at integer not null);
```

`cache` holds public feed pages for offline use. It extends
`doc/architecture/specs/app.spec.md` `[CT-4.6]` through an additive migration.

## Acceptance

Tests run on the JVM under Robolectric and stub MangaBaka's API with `FakeNetwork`.

- `[VC-16]` Given a stub returning distinct `trending_7d` and `score_desc` payloads, when the
  Discover tab opens, then it shows the stub's titles in the stub's order, the manhwa filter sends
  `type=manhwa`, every search sends `type_not=novel`, a card shows `4.2` for `rating: 84`, and
  public feed requests carry no `Authorization` header. — demonstrates `[SO-1]`
- `[VC-18]` Given a test `Backend` whose `discover` answers titles MangaBaka could not produce for
  `Trending` and `Top` and null for `Popular`, when the Discover tab opens, then it shows those
  titles and no popular feed. — demonstrates `[SO-1]`
- `[VC-19]` Given a signed-in test `Backend` whose `ForMe` feed returns two manhwa in an order
  different from their ratings, selecting manhwa passes the kind filter to `ForMe` and renders its
  cards in the returned order with their ratings. — demonstrates `[SO-2]`
- `[VC-20]` With Discover open, an unsupported, empty or failed For Me reply leaves the public
  feeds usable. When the session ends, its recommendation cards disappear, a delayed reply cannot
  restore them, and Discover makes no new For Me request while signed out. An offline app restart
  while still signed in does not restore For Me from disk. — demonstrates `[SO-2]`

## Open Questions

- ~~`[OQ-1]` Does Discover offer text search and genre or adult filters, or only the three feeds with the kind filter?~~
- `[OQ-1.1]` Does Discover offer text search and genre or adult filters, or only the feeds with
  the kind filter? — needs: `priority` · what `[CT-11.1]`'s `Filters` already carries,
  MangaBaka's rate limits (`doc/architecture/specs/backend/mangabaka.spec.md` `[C-4.2]`)
