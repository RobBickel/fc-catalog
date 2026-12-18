# fc-catalog capacity

Numbers behind any "at scale" claim (CLAUDE.md §6). Measured, never estimated.

| Date | Where | Test | Result |
|---|---|---|---|
| 2026-12-17 | Dev Mac (Apple silicon), Postgres 17 in Docker, 8 seeded titles | k6 `load/home.js`, 20 VUs, 30 s, `GET /v1/home` (2 Postgres queries per request, no cache) | 2,816 req/s, p50 6.7 ms, p95 10.1 ms, p99 14.4 ms, 0 errors |

Not a production number: one machine runs the load generator, the service and the database. Next: a cache for
`/v1/home` (it changes only on admin writes) and a run on separate load and service hosts.
