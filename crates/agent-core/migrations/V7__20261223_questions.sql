-- 追问也是已结束的一轮，选项与正文分开，避免从普通回答里猜测按钮。
ALTER TABLE tasks ADD COLUMN options TEXT CHECK (options IS NULL OR (agent = 1 AND status = 'saved'));
