# fc-catalog capacity

Numbers behind any "at scale" claim (CLAUDE.md §6). Measured, never estimated.

| Date | Where | Test | Result |
|---|---|---|---|
| 2026-12-17 | Dev Mac (Apple silicon), Postgres 17 in Docker, 8 seeded titles | k6 `load/home.js`, 20 VUs, 30 s, `GET /v1/home` (2 Postgres queries per request, no cache) | 2,816 req/s, p50 6.7 ms, p95 10.1 ms, p99 14.4 ms, 0 errors |

| 2026-12-17 | Dev Mac, Postgres 17 in Docker, **1,000,000 synthetic titles** (`scripts/synthetic-catalog.sql`, 722 MB), 200k with metrics | Admin query API, median of 5 warm runs | newest first 12 ms · by views 8 ms · by name 7 ms · search "silent" 99 ms · genre + by views 22 ms · status filter 9 ms · 40 pages deep by views 7 ms/page · facets 400 ms cold, 2 ms cached (60 s) · **worst: two selective filters with no match 685 ms** |

| 2026-12-17 | Same 1M-title database, **23 rail definitions** (20 genre collections with mixed rankings, new releases, trending, an editorial rail with a pin) | `GET /v1/home` and `POST /admin/v1/rails/preview` | home cold 254 ms (884 tiles), cached 4.8 ms (stale-while-revalidate, so viewers never wait on a rebuild) · preview: 90s Crime newest 34 ms, Sci-Fi trending 66 ms, Drama most-completed 152 ms (the 10,000-match count dominates) |

| 2026-12-17 | Same 1M-title database with **series** (`scripts/synthetic-series.sql`): 16,468 live series, 166,667 episodes, 8,330 scheduled over 30 days, one show with 2,000 episodes in 10 seasons | read API and admin | home cold 297 ms (release checks added ~40 ms), first request after start 694 ms · series page (1,848 released episodes) 6.6 ms · season of 185 episodes 9.4 ms · episode lookup 5 ms · admin: a series' episodes in order 8.5 ms · re-deriving release state for 1,000 series at once (a mass premiere) 574 ms |
| 2026-12-17 | Period rail (upper year bound, ranked newest) | `POST /admin/v1/rails/preview` | 1,568 ms when ranked by a series' latest-episode year (scanned 407k index rows), 29 ms ranked by each title's own year (V7 index) |

Rails first resolved cold in 3.8 s: every rail also counted its matches, and "newest"/"most completed" had no index in their
sort order. V5 adds partial indexes per ranking on published titles; the home screen skips counts.

Before metrics moved onto the title row (V3), sorting by views joined a separate table: 219 ms per page, 223 ms per page
deep. The worst case (genre + type with zero matches, sorted by date) walks the date index and counts the whole table;
it's the measured trigger for a search engine (OpenSearch) behind the admin query once it matters (§6.1a).

Not a production number: one machine runs the load generator, the service and the database. Next: a cache for
`/v1/home` (it changes only on admin writes) and a run on separate load and service hosts.
