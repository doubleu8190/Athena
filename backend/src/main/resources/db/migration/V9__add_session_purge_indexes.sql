CREATE INDEX IF NOT EXISTS ix_run_events_session_id
    ON run_events (session_id);

CREATE INDEX IF NOT EXISTS ix_run_input_requests_session_id
    ON run_input_requests (session_id);

CREATE INDEX IF NOT EXISTS ix_run_tool_calls_session_id
    ON run_tool_calls (session_id);

CREATE INDEX IF NOT EXISTS ix_skill_executions_session_id
    ON skill_executions (session_id);
