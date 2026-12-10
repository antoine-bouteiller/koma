---
title: MangaBaka backend
status: amended
author: Antoine Bouteiller
date: 2026-11-26
module:
  - app/src/main/kotlin/app/koma/data/mangabaka/
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/discover.spec.md
---

# MangaBaka backend

## Why

MangaBaka is v1's backend: it holds the account, the library and the reading history, rates every
title across sites, and keeps a changes feed of the library. `MangaBakaBackend` implements
`doc/architecture/specs/backend/backend.spec.md` `[CT-1.6]` over its REST API and its OAuth
sign-in.

## Design

| Decision | Choice | Rationale |
| --- | --- | --- |
| `[KD-4]` Backend v1 | MangaBaka REST API (`https://api.mangabaka.org`) | Cross-site rating, decimal chapter progress, a library changes feed, and lookups from AniList, MyAnimeList and Kitsu ids. |
| `[KD-5.1]` Sign-in | OAuth authorization code with PKCE (S256) as a public client: Koma's own client on OkHttp, opening a Custom Tab, with the custom-scheme callback `koma://auth`. Scopes `openid library.read library.write offline_access`. Tokens kept by `KeystoreSecretStore`, encrypted by an AES-256-GCM key held in the Android Keystore. | AppAuth-Android has had no release since 2022, and the flow is small enough to test on the JVM. Mihon's MangaBaka tracker uses the same flow. MangaBaka rejects every token without `openid`. |
| `[KD-6]` Token refresh | Access tokens last 7 days. Each refresh returns a new refresh token, which replaces the stored one before the new access token is used. | MangaBaka revokes every token of the app for that user when a retired refresh token is sent. |
| `[KD-7.1]` Endpoint stability | Stable `v1` endpoints for library writes. The beta `v2` changes feed for library sync. | Each MangaBaka endpoint declares its own stability. The changes feed has no stable equivalent. |
| `[KD-9]` Public reads | Public endpoints (search, feeds, series) are called without credentials. | MangaBaka's CDN caches only unauthenticated GETs, and a cache hit does not count against the rate limit (`[C-4.2]`). |

## Outcome

- `[SO-11]` A session lasts across token rotations: each refresh sends the refresh token the
  previous one returned, so MangaBaka never revokes the app's tokens. — demonstrated by `[VC-9]`

- `[SO-12]` Public series lookup resolves merged ids to their final active survivor without
  credentials. — demonstrated by `[VC-10]`
- `[SO-13]` The backend returns the signed-in account's MangaBaka recommendations with catalog
  ratings, not recommendation scores. — demonstrated by `[VC-11]`
- `[SO-14]` Public Discover and search request compact series records, with catalog cards and
  pagination available without signing in. — demonstrated by `[VC-12]`

## Contracts

### ~~[CT-16] MangaBaka mapping~~

~~MangaBaka used the same exception for permanent and transient HTTP write failures.~~

### [CT-16.1] MangaBaka mapping

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/mangabaka/MangaBakaBackend.kt`

| Backend | MangaBaka |
| --- | --- |
| `MediaRef.id` | The series id, as a decimal string |
| `ListStatus` | `state`; `Planning` is `plan_to_read`, the others their lowercase names. An entry with an unknown `state` is skipped. |
| `Kind` | The series `type`: `manga`, `manhwa`, `manhua`, `oel`, `novel`; any other is `Other` |
| `Publication` | `status`; any value outside the enum is `Unknown` |
| `Media.title` | The primary English title, else the first primary title |
| `Media.score` | `rating` (0–100) divided by 20, rounded to one decimal |
| `ListEntry.score` | The entry's `rating`, scaled as `Media.score` |
| `Media.adult` | `content_rating` of `erotica` or `pornographic` |
| `Media.longStrip` | In `details` only, raw tag id 93; `media` keeps `false` because the batch reply carries no tags |
| `MediaDetails.chapters` | `total_chapters` |
| `MediaDetails.tags` | Genres (`is_genre`) and tags weighted `core`; the others are dropped |
| `Tag.rank` | `weight`: `core` 100, `defining` 75, `recurrent` 50, `incidental` 25, `unweighted` null |
| `media` | `GET /v2/series/batch`, 50 ids per call, unauthenticated |
| `details` | `GET /v2/series/{id}?schema=full`, unauthenticated |
| `changes` | `GET /v2/my/library/changes?limit=1000`; a 400 to a request with a cursor throws `ExpiredCursorException`. Lists and unknown item kinds are skipped. |
| `entry` | `GET /v1/my/library/{id}`; a 404 is `null` |
| `readingDirection` | `GET /v1/series/{id}/collections`; the first collection whose `language.iso` matches the series' `original_language`, else the first collection, else `null`. Further pages are read until a match or the end. |
| `addEntry`, `updateEntry` | `POST` and `PATCH /v1/my/library/{id}`, sending `state`, `progress_chapter` and `rating`, the score times 20 rounded to an integer; MangaBaka stores a `rating` of 0 as none. HTTP 4xx replies other than 401, 408 and 429 throw `RejectedWriteException`. |
| `readEvents` | `GET /v2/my/library/events?event_type=progress_update`; undated events are dropped |
| `userName` | `GET /v1/my/profile`: `preferred_username`, else `nickname`, else empty |

### [CT-17] MangaBaka replacements

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/mangabaka/MangaBakaBackend.kt#replacements`

| Backend | MangaBaka |
| --- | --- |
| `replacements` | Unauthenticated `GET /v2/series/batch`, 50 ids per call. An omitted id is checked with `GET /v2/series/{id}?schema=full`. A series with `state: "merged"` maps its id to `merged_with`, following any further replacements until an active survivor. A 404 for an original id supplies no replacement. A missing survivor, missing target or cycle fails the lookup. |

The batch endpoint does not reliably expose merged records. A public qualification with series
245 found `state: "merged", merged_with: 234` in the full endpoint, while a batch containing
245 and 234 returned only active 234. The published guides at `https://mangabaka.org/developers/guides/follow-merged-series` and
`https://mangabaka.org/developers/guides/sync-a-library` confirm batch omission and the full-series
fallback. The authenticated library changes feed was not queried; merge discovery does not
depend on it reporting merges. The library guide says an entry stays in the feed when its series
is merged, but does not establish whether its `series_id` moves or writes to the survivor are
accepted (`doc/architecture/specs/app.spec.md` `[C-2]`).

### [CT-18] MangaBaka For Me

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/mangabaka/MangaBakaBackend.kt#discover`

| Backend | MangaBaka |
| --- | --- |
| `discover(Feed.ForMe, filters, page)` | `GET /v1/my/series/recommendations` with the existing OAuth `library.read` scope, `page`, the Discover filters and `type_not=novel`. `hasNext` is true when `pagination.next` is non-null. |

Resolve `results[].id` through the unauthenticated `media` batch read (`[CT-16.1]`). Preserve
recommendation order and omit ids the batch does not return. The batch supplies the catalog
`rating`; the recommendation `score` is not a title rating. Treat `cold_start: true` as an empty
feed with no next page. Use non-cold results even when `profile_stale` is true. The feed response
already carries both flags, so no readiness probe is needed.

This beta endpoint is documented in the [MangaBaka OpenAPI spec](https://mangabaka.org/api.json).
Its response is `no-store`.

### [CT-19] MangaBaka public catalog pages

Kind: api · Anchor: `app/src/main/kotlin/app/koma/data/mangabaka/MangaBakaBackend.kt#publicPage`

| Request | Unauthenticated `GET /v2/series/search`, omitting `schema` |
| --- | --- |
| `discover` (Trending, Top, Popular) | `sort_by=trending_7d`, `score_desc` or `popularity_desc`, respectively |
| `search` | `q` with no `sort_by` (relevance order) |
| Both | The requested one-based `page` and the filters in `doc/architecture/specs/discover.spec.md` `[CT-11.2]` |

| Compact reply | `Paged<Media>` |
| --- | --- |
| `data[]` | Keep active records in response order; skip merged or deleted records without resolving them. Use the card mapping in `[CT-16.1]`. |
| `data[].cover` | Use the first available URL: `x350`, `x250`, `raw`; no cover means an empty URL. |
| `pagination.next` | A non-null link means `hasNext`, even when no cards survived. The next request uses the next page number and the same filters, not the link. |

A 429 with a valid `Retry-After` (seconds or HTTP date) retries the same request once. A 429 with
no valid wait or after the retry raises `HttpException(429)`. Public feed caching and its offline
fallback are unchanged (`doc/architecture/specs/discover.spec.md` `[KD-27.1]`).

## Acceptance

Tests run on the JVM under Robolectric and stub MangaBaka's API and OAuth endpoints with
`FakeNetwork`, the test harness's OkHttp interceptor.

- `[VC-9]` Given an expired access token, when the app refreshes twice, then the second refresh
  sends the refresh token the first one returned. — demonstrates `[SO-11]`

- `[VC-10]` Given a batch omitting a requested merged id, its full reply pointing at another
  merged id, and an active terminal survivor, `replacements` returns the terminal ref. Unchanged
  and 404 original ids produce no replacement. A missing target or a cycle throws `IOException`.
  — demonstrates `[SO-12]`
- `[VC-11]` Given a For Me reply with ids `32`, `71`, `profile_stale: true` and a non-null
  `pagination.next`, and a batch reply in reverse order with catalog ratings `66` and `84` for
  ids `32` and `71`, `discover` returns ids `32`, `71` with ratings `3.3`, `4.2` and `hasNext: true`.
  The For Me request sends the bearer token, `page`, `type=manhwa` and `type_not=novel`. The batch
  request sends no credentials. The same reply with `cold_start: true` yields no cards or next
  page. — demonstrates `[SO-13]`
- `[VC-12]` `MangaBakaDiscoverTest` verifies that compact public reads send no credentials or
  `schema`, map primary English or non-English titles and flat or absent cover URLs, and retain
  a next page after skipping merged and deleted records. A null `next` ends paging even when
  the reported total is larger. — demonstrates `[SO-14]`

## Caveats

- ~~`[C-4.1]` All Discover feeds counted against the search rate limit.~~
- `[C-4.2]` MangaBaka allows 30 requests per minute for search, including the public Discover
  feeds, and 180 for everything else, including For Me, per client IP. CDN cache hits are not counted.
- `[C-6.1]` MangaBaka is a volunteer project. Library sync depends on its beta changes feed
  (`[KD-7.1]`), which may change without notice; `doc/architecture/specs/app.spec.md` `[VC-8]`'s
  full-read fallback is the recovery path.
- `[C-7]` A public OAuth client must be registered on mangabaka.org with the redirect `koma://auth`
  before sign-in works. Its client id ships in the app.
- `[C-8.1]` MangaBaka data is CC BY-NC-SA 4.0 and requires attribution. Settings does not yet link
  to MangaBaka or name its upstream providers.
- `[C-9]` The [MangaBaka OpenAPI spec](https://mangabaka.org/api.json) limits public search to
  a 12,000-row result window. A public request at page 600 with `limit=20` confirmed
  `pagination.next: null` with a larger `count`. The legacy cover URLs remain in the compact
  response and preserve the size selected before the switch.
