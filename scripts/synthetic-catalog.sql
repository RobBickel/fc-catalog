-- Synthetic catalog for scale tests (architecture §6.1a). psql -v n=1000000 -v metrics=200000 -f synthetic-catalog.sql
-- Titles are source 'synthetic' with ids syn-0000001...; delete with: DELETE FROM titles WHERE source = 'synthetic'.
\set ON_ERROR_STOP on
CREATE TEMP TABLE w AS SELECT
  ARRAY['The','A','Last','Silent','Broken','Hidden','Golden','Dark','Lost','Northern','Final','Burning','Distant','Electric','Quiet','Red','Wild','Hollow','Iron','Secret'] AS a,
  ARRAY['River','Signal','Kingdom','Orchard','Harbor','Machine','Winter','Garden','Empire','Station','Promise','Frontier','Mirror','Storm','Island','Letter','Circuit','Valley','Crown','Archive'] AS b,
  ARRAY['Drama','Comedy','Sci-Fi','Thriller','Horror','Romance','Documentary','Animation','Action','Crime','Fantasy','Mystery','Family','War','Western','Music','Sport','History','Biography','Adventure'] AS g,
  ARRAY['movie','movie','movie','series','episode','short'] AS ty;

INSERT INTO titles (id, data, status, source, updated_at, name, year, type, genres, duration_sec)
SELECT id, jsonb_build_object('id', id, 'name', name, 'synopsis', 'Synthetic title for scale testing.', 'year', year, 'durationSec', dur,
         'accent', '#' || lpad(to_hex((i * 2654435761) % 16777215), 6, '0'),
         'stream', jsonb_build_object('url', 'https://cdn.invalid/' || id || '/manifest.mpd', 'format', 'dash'),
         'type', ty, 'genres', to_jsonb(genres)),
       status, 'synthetic', now() - (i % 100000) * interval '1 minute', name, year, ty, genres, dur
FROM (
  SELECT i, 'syn-' || lpad(i::text, 7, '0') AS id,
         w.a[1 + (i * 7) % 20] || ' ' || w.b[1 + (i * 13) % 20] || CASE WHEN i % 5 = 0 THEN ' ' || (2 + i % 7)::text ELSE '' END AS name,
         2025 - ((i * 37) % 106) * ((i * 37) % 106) / 106 AS year,
         600 + (i * 97) % 8400 AS dur,
         w.ty[1 + (i * 11) % 6] AS ty,
         ARRAY(SELECT DISTINCT w.g[1 + ((i * k * 31) % 20)] FROM generate_series(1, 1 + i % 3) k) AS genres,
         CASE WHEN i % 200 = 0 THEN 'in_review' WHEN i % 199 = 0 THEN 'processing' WHEN i % 151 = 0 THEN 'unpublished'
              WHEN i % 397 = 0 THEN 'taken_down' WHEN i % 401 = 0 THEN 'received' ELSE 'published' END AS status
  FROM generate_series(1, :n) i, w
) s;

-- Long-tail views: a few titles get most of the views.
INSERT INTO title_metrics (title_id, views30d, sessions, hook, completion, avg_watched_sec, problem_rate, updated_at)
SELECT 'syn-' || lpad(i::text, 7, '0'), v, v, 0.4 + (i % 50) / 100.0, 0.1 + (i % 60) / 100.0, 300 + i % 2000, (i % 9) / 200.0, now()
FROM (SELECT i, (200000 / i)::int + i % 7 AS v FROM generate_series(1, :metrics) i) m;
ANALYZE titles; ANALYZE title_metrics;
