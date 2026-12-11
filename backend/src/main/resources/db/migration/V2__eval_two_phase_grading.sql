ALTER TABLE eval_trials
    DROP CONSTRAINT ck_eval_trials_status,
    ADD CONSTRAINT ck_eval_trials_status
        CHECK (status IN ('pending', 'running', 'awaiting_grading', 'grading', 'completed', 'failed', 'timeout', 'cancelled'));

ALTER TABLE eval_trials
    ADD COLUMN grading_latency_ms BIGINT;
