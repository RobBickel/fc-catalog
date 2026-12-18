-- A rail with an upper year bound ("90s Crime") ranks newest by each title's own year, so the bound narrows an index
-- range. Measured 2026-12-17 on 1M titles: ranking by a series' latest-episode year there scanned 407k rows (1.3 s).
CREATE INDEX titles_rank_newest_own_year ON titles (year DESC, released_at DESC NULLS LAST, id)
    WHERE status = 'published' AND type <> 'episode';
