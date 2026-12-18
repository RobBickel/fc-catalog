-- Series and episodes, availability windows (docs/architecture.md §6.1c).
ALTER TABLE titles
    ADD COLUMN series_id          TEXT,
    ADD COLUMN season             INT,
    ADD COLUMN episode            INT,
    ADD COLUMN available_from     TIMESTAMPTZ,
    ADD COLUMN available_until    TIMESTAMPTZ,
    ADD COLUMN first_published_at TIMESTAMPTZ,
    -- When it was released on this service: availableFrom, else first publish; for a series, its latest released episode.
    ADD COLUMN released_at        TIMESTAMPTZ,
    -- Series release state, derived from live episodes and refreshed when an episode changes or a release time passes.
    ADD COLUMN s_season_count     INT NOT NULL DEFAULT 0,
    ADD COLUMN s_episode_count    INT NOT NULL DEFAULT 0,
    ADD COLUMN s_last_released_at TIMESTAMPTZ,
    ADD COLUMN s_next_release_at  TIMESTAMPTZ,
    ADD COLUMN s_rank_year        INT;

UPDATE titles t SET first_published_at = h.ts, released_at = h.ts
FROM (SELECT title_id, min(ts) AS ts FROM title_history WHERE to_status = 'published' GROUP BY title_id) h
WHERE h.title_id = t.id;

CREATE UNIQUE INDEX titles_episode_number ON titles (series_id, season, episode) WHERE series_id IS NOT NULL;
CREATE INDEX titles_available_from  ON titles (available_from)  WHERE available_from IS NOT NULL;
CREATE INDEX titles_available_until ON titles (available_until) WHERE available_until IS NOT NULL;

-- Newest: the year (a series takes its latest released episode's), then the release on this service. Rails never hold episodes.
DROP INDEX titles_rank_newest;
CREATE INDEX titles_rank_newest ON titles ((COALESCE(s_rank_year, year)) DESC, released_at DESC NULLS LAST, id)
    WHERE status = 'published' AND type <> 'episode';
