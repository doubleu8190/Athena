CREATE INDEX IF NOT EXISTS ix_eval_trials_active_status_created
    ON eval_trials (status, created_at, id)
    WHERE status IN ('pending', 'awaiting_grading');

CREATE INDEX IF NOT EXISTS ix_run_tool_calls_active_status_run
    ON run_tool_calls (status, run_id)
    WHERE status IN ('pending_approval', 'approved', 'executing');
