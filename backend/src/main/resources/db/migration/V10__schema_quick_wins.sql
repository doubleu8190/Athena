-- Tier 1 Quick Wins: 补齐高频查询缺失索引、修复摘要索引顺序、补全枚举 CHECK 约束、优化高频更新表 fillfactor。

-- QW-1: knowledge_jobs 互斥检查与单 owner 并发统计索引，以及 runs.eval_trial_id 回收索引。
CREATE INDEX IF NOT EXISTS ix_knowledge_jobs_active_kind_target
    ON knowledge_jobs (kind, target_id)
    WHERE state IN ('queued', 'retry', 'processing');

CREATE INDEX IF NOT EXISTS ix_knowledge_jobs_owner_processing_lease
    ON knowledge_jobs (owner_id, state, lease_until);

CREATE INDEX IF NOT EXISTS ix_runs_eval_trial
    ON runs (eval_trial_id)
    WHERE eval_trial_id IS NOT NULL;

-- QW-2: 修复 session_context_summaries 索引列顺序，使最新摘要查询可直接按索引倒序命中。
DROP INDEX IF EXISTS ix_context_summaries_session_coverage;
CREATE INDEX ix_context_summaries_session_coverage
    ON session_context_summaries (session_id, covered_through_sequence DESC, created_at DESC);

-- QW-3: 为 knowledge_jobs.kind 与 eval_version_cases.severity 补全 CHECK 约束。
ALTER TABLE knowledge_jobs
    ADD CONSTRAINT ck_knowledge_jobs_kind
    CHECK (kind IN ('ingest', 'reindex', 'cleanup', 'index_cleanup'));

ALTER TABLE eval_version_cases
    ADD CONSTRAINT ck_eval_version_cases_severity
    CHECK (severity IN ('critical', 'normal', 'smoke'));

-- QW-4: 为高频状态更新/心跳表预留页面空间，促进 PostgreSQL HOT 更新。
ALTER TABLE runs SET (fillfactor = 80);
ALTER TABLE run_tool_calls SET (fillfactor = 80);
