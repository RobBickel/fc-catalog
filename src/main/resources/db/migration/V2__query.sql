-- Catalog at scale (docs/architecture.md §6.1a): query columns next to the JSON, indexes for search/sort/filter,
-- and the metrics read model refreshed from fc-qoe-ingest.
CREATE EXTENSION IF NOT EXISTS pg_trgm;

ALTER TABLE titles
    ADD COLUMN name         TEXT,
    ADD COLUMN year         INT,
    ADD COLUMN type         TEXT,
    ADD COLUMN genres       TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN duration_sec INT;

UPDATE titles SET
    name = data->>'name',
    year = (data->>'year')::int,
    type = COALESCE(data->>'type', 'movie'),
    genres = COALESCE(ARRAY(SELECT jsonb_array_elements_text(COALESCE(data->'genres', '[]'::jsonb))), '{}'),
    duration_sec = (data->>'durationSec')::int;
ALTER TABLE titles ALTER COLUMN name SET NOT NULL;

CREATE INDEX titles_name_trgm   ON titles USING gin (lower(name) gin_trgm_ops);   -- "contains" search
CREATE INDEX titles_genres      ON titles USING gin (genres);
CREATE INDEX titles_sort_name   ON titles (lower(name), id);
CREATE INDEX titles_sort_update ON titles (updated_at DESC, id);
CREATE INDEX titles_sort_year   ON titles ((COALESCE(year, -1)) DESC, id);
CREATE INDEX titles_type        ON titles (type);

CREATE TABLE title_metrics (
    title_id        TEXT PRIMARY KEY REFERENCES titles (id) ON DELETE CASCADE,
    views30d        INT              NOT NULL,
    sessions        INT              NOT NULL,
    hook            DOUBLE PRECISION,
    completion      DOUBLE PRECISION,
    avg_watched_sec DOUBLE PRECISION,
    problem_rate    DOUBLE PRECISION,
    updated_at      TIMESTAMPTZ      NOT NULL
);
CREATE INDEX title_metrics_views ON title_metrics (views30d DESC, title_id);
