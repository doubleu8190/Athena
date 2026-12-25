-- Athena Graph Engine 阶段 2 切换：扩充 graph_runs 及 CQRS 读模型字段，解除旧表外键并清理 11 张过程式运行表。
-- 保留 run_requests 用于 HTTP 提交幂等防重放。

INSERT INTO graph_definitions (id, slug, name, kind, created_at, updated_at)
VALUES ('gdef_athena_conversation', 'athena-conversation', 'Athena Built-in Conversation Graph', 'CODE', NOW(), NOW())
ON CONFLICT (slug) DO NOTHING;

INSERT INTO graph_versions (id, graph_id, version_no, spec, ir_sha256, status, published_at, created_at)
VALUES (
    'gv_athena_conversation_v1',
    (SELECT id FROM graph_definitions WHERE slug = 'athena-conversation'),
    1,
    '{"topology":"conversation_bsp","version":1}'::jsonb,
    repeat('0', 64),
    'PUBLISHED',
    NOW(),
    NOW()
)
ON CONFLICT (id) DO NOTHING;

UPDATE graph_definitions
SET active_version_id = 'gv_athena_conversation_v1', updated_at = NOW()
WHERE slug = 'athena-conversation' AND active_version_id IS NULL;

ALTER TABLE graph_runs
    ADD COLUMN IF NOT EXISTS session_id VARCHAR(64) NULL REFERENCES sessions (id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS owner_id VARCHAR(128) NULL REFERENCES users (id) ON DELETE RESTRICT,
    ADD COLUMN IF NOT EXISTS origin VARCHAR(16) NOT NULL DEFAULT 'user',
    ADD COLUMN IF NOT EXISTS eval_trial_id VARCHAR(64) NULL,
    ADD COLUMN IF NOT EXISTS model_profile_id VARCHAR(64) NULL,
    ADD COLUMN IF NOT EXISTS retry_of_run_id VARCHAR(64) NULL,
    ADD COLUMN IF NOT EXISTS metadata JSONB NOT NULL DEFAULT '{}'::jsonb;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'ck_graph_runs_origin'
    ) THEN
        ALTER TABLE graph_runs
            ADD CONSTRAINT ck_graph_runs_origin CHECK (origin IN ('user', 'eval'));
    END IF;
END $$;

DROP INDEX IF EXISTS ix_graph_runs_queue;
CREATE INDEX ix_graph_runs_queue
    ON graph_runs (queued_at ASC, id ASC)
    WHERE status = 'QUEUED' AND origin = 'user';
CREATE INDEX IF NOT EXISTS ix_graph_runs_session_created
    ON graph_runs (session_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS ix_graph_runs_session_active
    ON graph_runs (session_id)
    WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING');
CREATE INDEX IF NOT EXISTS ix_graph_runs_eval_trial
    ON graph_runs (eval_trial_id)
    WHERE eval_trial_id IS NOT NULL;

ALTER TABLE conversation_messages_view
    ADD COLUMN IF NOT EXISTS session_id VARCHAR(64) NULL REFERENCES sessions (id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS reply_to_message_id VARCHAR(64) NULL;
CREATE INDEX IF NOT EXISTS ix_conv_msg_view_session_branch_seq
    ON conversation_messages_view (session_id, branch_id, sequence ASC);

ALTER TABLE tool_call_audit
    ADD COLUMN IF NOT EXISTS session_id VARCHAR(64) NULL REFERENCES sessions (id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS protocol_tool_call_id VARCHAR(128) NULL,
    ADD COLUMN IF NOT EXISTS function_name VARCHAR(256) NULL,
    ADD COLUMN IF NOT EXISTS tool_kind VARCHAR(32) NOT NULL DEFAULT 'builtin',
    ADD COLUMN IF NOT EXISTS ordinal BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS summary_text TEXT NULL,
    ADD COLUMN IF NOT EXISTS output_text TEXT NULL;
CREATE INDEX IF NOT EXISTS ix_tool_call_audit_session_ordinal
    ON tool_call_audit (session_id, created_at ASC, ordinal ASC, id ASC);
CREATE INDEX IF NOT EXISTS ix_tool_call_audit_active_status_run
    ON tool_call_audit (status, run_id)
    WHERE status IN ('PENDING_APPROVAL', 'EXECUTING');
CREATE UNIQUE INDEX IF NOT EXISTS uq_tool_call_audit_run_proto
    ON tool_call_audit (run_id, checkpoint_ns, protocol_tool_call_id)
    WHERE protocol_tool_call_id IS NOT NULL;

ALTER TABLE run_step_metrics
    ADD COLUMN IF NOT EXISTS reasoning_text TEXT NULL;

ALTER TABLE session_files DROP CONSTRAINT IF EXISTS fk_session_files_source_tool_call;
ALTER TABLE skill_executions DROP CONSTRAINT IF EXISTS fk_skill_executions_run_session;
ALTER TABLE skill_executions DROP CONSTRAINT IF EXISTS fk_skill_executions_tool_call;
ALTER TABLE skill_executions DROP CONSTRAINT IF EXISTS fk_skill_executions_graph_run;
ALTER TABLE skill_executions
    ADD CONSTRAINT fk_skill_executions_graph_run
    FOREIGN KEY (run_id) REFERENCES graph_runs (id) ON DELETE CASCADE;

DROP TABLE IF EXISTS
    run_input_requests,
    run_tool_calls,
    run_events,
    run_reasoning_rounds,
    run_snapshots,
    session_context_episodes,
    session_context_ledgers,
    session_context_summaries,
    execution_messages,
    conversation_messages,
    runs
    CASCADE;
