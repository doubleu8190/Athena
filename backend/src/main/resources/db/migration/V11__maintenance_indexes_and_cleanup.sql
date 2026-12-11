-- Tier 2 (MG-4 / MG-1 / MG-3): 清理 runs 冗余索引，并补齐周期性清理与评测会话回收所需索引。

-- MG-4: ix_runs_claim (status, queued_at, id) 已被 V9 ix_runs_origin_status_queued 及 ix_runs_lease 覆盖
DROP INDEX IF EXISTS ix_runs_claim;

-- MG-1: 过期认证会话、幂等请求表、软删除会话的批量清理索引
CREATE INDEX IF NOT EXISTS ix_auth_sessions_expires_at
    ON auth_sessions (expires_at);

CREATE INDEX IF NOT EXISTS ix_run_requests_created_at
    ON run_requests (created_at);

CREATE INDEX IF NOT EXISTS ix_knowledge_requests_created_at
    ON knowledge_requests (created_at);

CREATE INDEX IF NOT EXISTS ix_sessions_deleted_time
    ON sessions (deleted_time)
    WHERE deleted_time IS NOT NULL;

-- MG-3 / MG-1: 按 eval_trial_id 查找评测隔离会话的局部索引
CREATE INDEX IF NOT EXISTS ix_sessions_eval_trial
    ON sessions (eval_trial_id)
    WHERE eval_trial_id IS NOT NULL;
