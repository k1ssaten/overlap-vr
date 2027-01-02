CREATE TABLE IF NOT EXISTS reports (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    number TEXT NOT NULL UNIQUE,
    draft TEXT NOT NULL UNIQUE,
    object TEXT NOT NULL UNIQUE,
    created INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending', 'new', 'done')),
    app TEXT,
    version TEXT,
    system TEXT,
    failure TEXT,
    bytes INTEGER
);
CREATE INDEX IF NOT EXISTS expires ON reports(created);

-- The empty bucket is the daily total. No link to a report or its number.
CREATE TABLE IF NOT EXISTS quota (
    day INTEGER NOT NULL,
    bucket TEXT NOT NULL,
    n INTEGER NOT NULL,
    bytes INTEGER NOT NULL,
    PRIMARY KEY (day, bucket)
) WITHOUT ROWID;
