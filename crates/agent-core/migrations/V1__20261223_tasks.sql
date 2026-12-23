CREATE TABLE IF NOT EXISTS tasks (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    goal TEXT NOT NULL,
    model TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('planning','review','saved','cancelled','failed')),
    draft TEXT,
    artifact TEXT,
    created_at INTEGER NOT NULL DEFAULT (unixepoch()),
    CHECK ((status = 'saved') = (artifact IS NOT NULL)),
    CHECK ((status = 'review') = (draft IS NOT NULL))
);
-- 限制同一工作区只有一个未完成的任务，跨进程也不能覆盖待审草稿。
CREATE UNIQUE INDEX IF NOT EXISTS one_active ON tasks ((1))
    WHERE status IN ('planning', 'review');
PRAGMA user_version = 1;
