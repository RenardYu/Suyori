-- 老任务没有错误详情，保留原状态。回调按发起时的协议校验。
ALTER TABLE tasks ADD COLUMN api TEXT CHECK (api IN ('chat', 'responses'));
ALTER TABLE tasks ADD COLUMN failure TEXT CHECK (failure IS NULL OR status = 'failed');
