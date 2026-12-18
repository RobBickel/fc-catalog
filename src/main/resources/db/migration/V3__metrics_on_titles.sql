-- Sorting a million titles by views through a join took ~220 ms per page (2026-12-17, 1M synthetic titles). Keeping the
-- metrics read model on the title row lets every metric sort use an index. A refresh rewrites only rows that change.
ALTER TABLE titles
    ADD COLUMN m_views30d       INT NOT NULL DEFAULT 0,
    ADD COLUMN m_sessions       INT,
    ADD COLUMN m_hook           DOUBLE PRECISION,
    ADD COLUMN m_completion     DOUBLE PRECISION,
    ADD COLUMN m_avg_watched    DOUBLE PRECISION,
    ADD COLUMN m_problem_rate   DOUBLE PRECISION,
    ADD COLUMN m_updated_at     TIMESTAMPTZ;

UPDATE titles t SET m_views30d = m.views30d, m_sessions = m.sessions, m_hook = m.hook, m_completion = m.completion,
    m_avg_watched = m.avg_watched_sec, m_problem_rate = m.problem_rate, m_updated_at = m.updated_at
FROM title_metrics m WHERE m.title_id = t.id;
DROP TABLE title_metrics;

CREATE INDEX titles_sort_views      ON titles (m_views30d DESC, id);
CREATE INDEX titles_sort_hook       ON titles ((COALESCE(m_hook, -1)) DESC, id);
CREATE INDEX titles_sort_completion ON titles ((COALESCE(m_completion, -1)) DESC, id);
CREATE INDEX titles_has_metrics     ON titles (id) WHERE m_updated_at IS NOT NULL;
