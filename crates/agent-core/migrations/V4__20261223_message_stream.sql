-- 只保留工具参数的接收进度和可读预览。审批只能读取完成校验的 draft。
ALTER TABLE tasks ADD COLUMN stream_state TEXT CHECK (stream_state IS NULL OR status = 'planning');
ALTER TABLE tasks ADD COLUMN preview TEXT;
ALTER TABLE tasks ADD COLUMN kind TEXT NOT NULL DEFAULT 'work' CHECK (kind IN ('work','chat'));
