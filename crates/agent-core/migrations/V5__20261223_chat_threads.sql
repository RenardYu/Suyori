-- 首轮和旧记录用自己的任务 ID，追问指向首轮。工作任务始终独立。
ALTER TABLE tasks ADD COLUMN thread_id INTEGER CHECK (thread_id IS NULL OR kind = 'chat');
ALTER TABLE tasks ADD COLUMN provider TEXT CHECK (provider IN ('openai','deepseek'));
CREATE INDEX tasks_by_thread ON tasks(coalesce(thread_id,id), id);
