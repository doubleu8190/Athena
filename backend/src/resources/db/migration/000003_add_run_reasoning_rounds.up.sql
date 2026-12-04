CREATE TABLE IF NOT EXISTS run_reasoning_rounds (
    run_id VARCHAR(128) NOT NULL REFERENCES runs (id) ON DELETE CASCADE,
    round_no INTEGER NOT NULL CHECK (round_no > 0),
    text TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (run_id, round_no)
);
