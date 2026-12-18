-- Rails become definitions (architecture §6.1b): collection rules or editorial picks, ranking, pins, size.
-- Existing hand-ordered rails turn into editorial definitions with editorial ranking (same home screen as before).
ALTER TABLE rails ADD COLUMN def JSONB;
UPDATE rails SET def = jsonb_build_object('id', id, 'name', name, 'kind', 'editorial', 'titleIds', to_jsonb(title_ids), 'ranking', 'editorial');
ALTER TABLE rails ALTER COLUMN def SET NOT NULL;
ALTER TABLE rails DROP COLUMN title_ids;
