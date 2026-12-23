-- V5 的 thread_id 只允许聊天使用，保留原约束和所有旧任务。
ALTER TABLE tasks ADD COLUMN work_thread INTEGER CHECK (work_thread IS NULL OR kind = 'work');
ALTER TABLE tasks ADD COLUMN conversation INTEGER GENERATED ALWAYS AS (coalesce(thread_id, work_thread, id)) VIRTUAL;
ALTER TABLE tasks ADD COLUMN photo_count INTEGER NOT NULL DEFAULT 0 CHECK (photo_count IN (0,1));
DROP INDEX tasks_by_thread;
CREATE INDEX tasks_by_thread ON tasks(conversation, id);
ALTER TABLE tasks ADD COLUMN agent INTEGER NOT NULL DEFAULT 0 CHECK (agent IN (0,1));
