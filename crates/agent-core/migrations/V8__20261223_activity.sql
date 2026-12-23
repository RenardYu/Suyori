-- 工具过程只保留用户可见的说明和状态，不参与后续模型上下文。
ALTER TABLE tasks ADD COLUMN activity TEXT;
