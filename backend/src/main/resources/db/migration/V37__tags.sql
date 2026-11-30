-- Tags: a set of bank transactions that somebody picked (a trip, Christmas), to see what it cost in all. A tag has no dates and no rule;
-- the user or the assistant (MCP) puts it on each transaction. This replaces the old plan of V18, which never came.
--
-- The unique index folds the case of ASCII letters only (SQLite NOCASE). TagService compares the names with the full Unicode case rules
-- ("Łódź" = "łódź"); the index is a second guard.
CREATE TABLE tags (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE UNIQUE INDEX idx_tags_name ON tags(name COLLATE NOCASE);

-- A bank transaction is never deleted, and a re-import keeps its id, so a link never points to nothing.
CREATE TABLE transaction_tags (
    transaction_id TEXT NOT NULL REFERENCES bank_transactions(id),
    tag_id TEXT NOT NULL REFERENCES tags(id),
    tagged_at TEXT NOT NULL,
    PRIMARY KEY (transaction_id, tag_id)
);
CREATE INDEX idx_transaction_tags_tag ON transaction_tags(tag_id);
