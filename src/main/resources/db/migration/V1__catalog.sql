-- docs/architecture.md §6. Title metadata as JSON (the contract's Title), workflow status and history as columns.
CREATE TABLE titles (
    id          TEXT PRIMARY KEY,
    data        JSONB       NOT NULL,
    status      TEXT        NOT NULL,
    source      TEXT        NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL
);
CREATE INDEX titles_status ON titles (status);

CREATE TABLE title_history (
    seq         BIGSERIAL PRIMARY KEY,
    title_id    TEXT        NOT NULL REFERENCES titles (id),
    from_status TEXT,
    to_status   TEXT        NOT NULL,
    actor       TEXT        NOT NULL,
    reason      TEXT,
    ts          TIMESTAMPTZ NOT NULL
);
CREATE INDEX title_history_title ON title_history (title_id, seq);

CREATE TABLE rails (
    id        TEXT PRIMARY KEY,
    name      TEXT    NOT NULL,
    position  INT     NOT NULL,
    title_ids TEXT[]  NOT NULL
);
