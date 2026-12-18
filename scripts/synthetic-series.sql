-- Turns the synthetic catalog's episodes into real series (architecture §6.1c), after synthetic-catalog.sql.
-- psql -f synthetic-series.sql. One long-running show gets 2,000 episodes (10 seasons of 200, the worst case for a series
-- page); the rest are spread 10 per series. 5 % of episodes are scheduled over the next 30 days.
\set ON_ERROR_STOP on
CREATE TEMP TABLE ser AS SELECT id, row_number() OVER (ORDER BY id) AS k FROM titles
  WHERE source = 'synthetic' AND type = 'series' AND status = 'published' ORDER BY id;
CREATE TEMP TABLE ep AS SELECT id, row_number() OVER (ORDER BY id) AS k FROM titles WHERE source = 'synthetic' AND type = 'episode';

-- Episode k: the first 2,000 go to series 1; then 10 per series.
CREATE TEMP TABLE link AS
SELECT ep.id, s.id AS series_id, x.season, x.episode,
       CASE WHEN ep.k % 20 = 0 THEN now() + (ep.k % 43200) * interval '1 minute' END AS available_from
FROM ep
CROSS JOIN LATERAL (SELECT CASE WHEN ep.k <= 2000 THEN 1 ELSE 2 + (ep.k - 2001) / 10 END AS sk,
                           CASE WHEN ep.k <= 2000 THEN 1 + (ep.k - 1) / 200 ELSE 1 END AS season,
                           CASE WHEN ep.k <= 2000 THEN 1 + (ep.k - 1) % 200 ELSE 1 + (ep.k - 2001) % 10 END AS episode) x
JOIN ser s ON s.k = x.sk;

UPDATE titles t SET series_id = l.series_id, season = l.season, episode = l.episode, available_from = l.available_from,
  data = t.data || jsonb_build_object('seriesId', l.series_id, 'season', l.season, 'episode', l.episode)
       || CASE WHEN l.available_from IS NULL THEN '{}'::jsonb ELSE jsonb_build_object('availableFrom', to_char(l.available_from AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')) END
FROM link l WHERE t.id = l.id;
UPDATE titles SET data = data - 'stream' WHERE source = 'synthetic' AND type = 'series';
UPDATE titles SET first_published_at = updated_at, released_at = COALESCE(available_from, updated_at)
  WHERE source = 'synthetic' AND status = 'published' AND type <> 'series';

-- Series release state, as PostgresStore.refreshSeries computes it.
UPDATE titles s SET s_season_count = x.seasons, s_episode_count = x.eps, s_last_released_at = x.last, s_next_release_at = x.next,
  s_rank_year = x.maxyear, released_at = x.last
FROM (SELECT e.series_id AS sid,
        count(*) FILTER (WHERE e.rel) AS eps, count(DISTINCT e.season) FILTER (WHERE e.rel) AS seasons,
        max(e.released_at) FILTER (WHERE e.rel) AS last, max(e.year) FILTER (WHERE e.rel) AS maxyear,
        min(e.available_from) FILTER (WHERE e.status = 'published' AND e.available_from > now()) AS next
      FROM (SELECT *, status = 'published' AND (available_from IS NULL OR available_from <= now()) AS rel FROM titles WHERE series_id IS NOT NULL) e
      GROUP BY e.series_id) x
WHERE s.id = x.sid;
ANALYZE titles;
SELECT count(*) FILTER (WHERE type = 'series' AND s_episode_count > 0) AS live_series,
       count(*) FILTER (WHERE series_id IS NOT NULL) AS linked_episodes,
       count(*) FILTER (WHERE available_from > now()) AS scheduled FROM titles;
