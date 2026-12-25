-- 统一用户输入与工具审批交互状态为 waiting_for_user_action，并扩展 run_requests 操作类型。

-- 1. 移除旧 runs 状态约束与活跃主 Run 唯一索引，迁移存量状态后重建。
ALTER TABLE runs DROP CONSTRAINT IF EXISTS ck_runs_status;
DROP INDEX IF EXISTS uq_runs_active_session;

UPDATE runs
SET status = 'waiting_for_user_action'
WHERE status IN ('waiting_for_input', 'waiting_for_approval');

ALTER TABLE runs
    ADD CONSTRAINT ck_runs_status CHECK (status IN (
        'queued', 'running', 'waiting_for_user_action',
        'waiting_for_subagents', 'cancelling', 'completed', 'failed', 'cancelled'
    ));

CREATE UNIQUE INDEX uq_runs_active_session
    ON runs (session_id)
    WHERE depth = 0 AND status IN (
        'queued', 'running', 'waiting_for_user_action', 'waiting_for_subagents', 'cancelling'
    );

-- 2. 迁移存量 run_events 挂起事件类型为 run_waiting_for_user_action。
UPDATE run_events
SET type = 'run_waiting_for_user_action'
WHERE type IN ('run_waiting_for_input', 'run_waiting_for_approval');

-- 3. 扩展 run_requests.operation 约束以支持批量交互提交（保留历史操作类型读取兼容）。
ALTER TABLE run_requests DROP CONSTRAINT IF EXISTS ck_run_requests_op;

ALTER TABLE run_requests
    ADD CONSTRAINT ck_run_requests_op CHECK (operation IN (
        'submit', 'answer', 'retry', 'decide_tool_approval', 'submit_interactions'
    ));
