CREATE TABLE diagnostic_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    created_at INTEGER NOT NULL DEFAULT (unixepoch()),
    thread_id INTEGER,
    task_id INTEGER,
    category TEXT NOT NULL,
    level TEXT NOT NULL,
    summary TEXT NOT NULL,
    detail TEXT NOT NULL DEFAULT '{}'
);

CREATE INDEX idx_diagnostic_events_thread ON diagnostic_events(thread_id, id DESC);
CREATE INDEX idx_diagnostic_events_created ON diagnostic_events(created_at DESC, id DESC);
