-- V1 旧库在本次升级时补记基线，记录时间可能晚于原始建库时间。
CREATE TABLE schema_migrations (
    version INTEGER PRIMARY KEY CHECK (version > 0),
    script TEXT NOT NULL UNIQUE,
    sha256 TEXT NOT NULL CHECK (length(sha256) = 64),
    recorded_at INTEGER NOT NULL DEFAULT (unixepoch())
);
