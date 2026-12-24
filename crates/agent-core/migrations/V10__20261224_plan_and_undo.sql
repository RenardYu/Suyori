ALTER TABLE tasks ADD COLUMN plan_json TEXT;

CREATE TABLE undo_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id INTEGER,
    thread_id INTEGER,
    scope TEXT NOT NULL,
    op TEXT NOT NULL,
    path TEXT NOT NULL,
    target_path TEXT,
    backup_key TEXT,
    status TEXT NOT NULL DEFAULT 'available',
    created_at INTEGER NOT NULL DEFAULT (unixepoch())
);

CREATE INDEX undo_records_thread ON undo_records(thread_id, id DESC);
