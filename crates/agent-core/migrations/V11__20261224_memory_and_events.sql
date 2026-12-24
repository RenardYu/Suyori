CREATE TABLE memories (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    kind TEXT NOT NULL,
    mem_key TEXT NOT NULL UNIQUE,
    content TEXT NOT NULL,
    source_thread INTEGER,
    created_at INTEGER NOT NULL DEFAULT (unixepoch()),
    updated_at INTEGER NOT NULL DEFAULT (unixepoch())
);

CREATE INDEX memories_kind_updated ON memories(kind, updated_at DESC);

CREATE TABLE compaction_summaries (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    thread_id INTEGER NOT NULL,
    up_to_task_id INTEGER NOT NULL,
    summary TEXT NOT NULL,
    covered_turns INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL DEFAULT (unixepoch())
);

CREATE INDEX compaction_thread ON compaction_summaries(thread_id, up_to_task_id DESC);
