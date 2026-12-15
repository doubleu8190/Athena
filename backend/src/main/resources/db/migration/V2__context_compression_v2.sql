ALTER TABLE llm_compression_policy_versions
    ADD COLUMN target_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.55;

UPDATE llm_compression_policy_versions
SET target_ratio = LEAST(0.55, trigger_ratio * 0.75);

ALTER TABLE llm_compression_policy_versions
    ADD CONSTRAINT ck_compression_target_ratio
        CHECK (target_ratio > 0 AND target_ratio < trigger_ratio);

CREATE TABLE session_context_episodes (
    id VARCHAR(128) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    level SMALLINT NOT NULL,
    start_seq BIGINT NOT NULL,
    end_seq BIGINT NOT NULL,
    child_episode_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    payload_json JSONB NOT NULL,
    token_count INTEGER NOT NULL,
    verification_status VARCHAR(32) NOT NULL,
    folded_into_episode_id VARCHAR(128),
    run_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_context_episode_level CHECK (level IN (0, 1)),
    CONSTRAINT ck_context_episode_seq CHECK (start_seq > 0 AND end_seq >= start_seq),
    CONSTRAINT ck_context_episode_tokens CHECK (token_count >= 0),
    CONSTRAINT uq_context_episodes_id_session UNIQUE (id, session_id),
    CONSTRAINT fk_context_episodes_session_owner
        FOREIGN KEY (session_id, owner_id) REFERENCES sessions (id, owner_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_episodes_run_session
        FOREIGN KEY (run_id, session_id) REFERENCES runs (id, session_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_episodes_folded
        FOREIGN KEY (folded_into_episode_id, session_id) REFERENCES session_context_episodes (id, session_id) ON DELETE RESTRICT
);

CREATE INDEX ix_context_episodes_session_range
    ON session_context_episodes (session_id, level, start_seq, end_seq);
CREATE INDEX ix_context_episodes_payload_gin
    ON session_context_episodes USING GIN (payload_json);

CREATE TABLE session_context_ledgers (
    id VARCHAR(128) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    covered_through_sequence BIGINT NOT NULL,
    parent_ledger_id VARCHAR(128),
    ledger_json JSONB NOT NULL,
    active_episode_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    token_count INTEGER NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    policy_version_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_context_ledger_coverage CHECK (covered_through_sequence > 0),
    CONSTRAINT ck_context_ledger_tokens CHECK (token_count >= 0),
    CONSTRAINT uq_context_ledgers_id_session UNIQUE (id, session_id),
    CONSTRAINT uq_context_ledger_run_idempotency UNIQUE (run_id, idempotency_key),
    CONSTRAINT fk_context_ledgers_session_owner
        FOREIGN KEY (session_id, owner_id) REFERENCES sessions (id, owner_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_ledgers_parent_session
        FOREIGN KEY (parent_ledger_id, session_id) REFERENCES session_context_ledgers (id, session_id) ON DELETE RESTRICT,
    CONSTRAINT fk_context_ledgers_run_session
        FOREIGN KEY (run_id, session_id) REFERENCES runs (id, session_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_ledgers_policy
        FOREIGN KEY (policy_version_id) REFERENCES llm_compression_policy_versions (id) ON DELETE RESTRICT
);

CREATE INDEX ix_context_ledgers_session_coverage
    ON session_context_ledgers (session_id, covered_through_sequence DESC, created_at DESC);

DROP TABLE IF EXISTS session_context_summaries;
