-- 新增 eval_trials 租约字段与过期回收局部索引。
-- 历史存量兼容：升级前已处于 running/grading 的旧行 lease_expires_at 为 NULL，不会被 failExpiredLeaseTrials 自动回收，
-- 建议发布前排空在途评测队列或按需执行一次性清理 SQL（将遗留行置为 failed 并清空租约字段）。
ALTER TABLE eval_trials
    ADD COLUMN claimed_at TIMESTAMPTZ NULL,
    ADD COLUMN lease_expires_at TIMESTAMPTZ NULL,
    ADD COLUMN worker_id VARCHAR(128) NULL,
    ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0;

CREATE INDEX ix_eval_trials_lease_expires
    ON eval_trials (status, lease_expires_at)
    WHERE status IN ('running', 'grading');
