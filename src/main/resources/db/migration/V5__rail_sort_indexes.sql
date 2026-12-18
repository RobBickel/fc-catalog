-- Rail rankings need indexes in their own sort order (measured 2026-12-17, 1M titles: 23 rails took 3.8 s to resolve
-- cold; "newest" and "most completed" sorted every match).
CREATE INDEX titles_rank_newest    ON titles (year DESC, updated_at DESC, id) WHERE status = 'published';
CREATE INDEX titles_rank_completed ON titles ((COALESCE(m_completion, -1)) DESC, m_views30d DESC, id) WHERE status = 'published';
CREATE INDEX titles_rank_trending  ON titles (m_views30d DESC, id) WHERE status = 'published';
