ALTER TABLE llm_compression_policy_versions
    ADD COLUMN trigger_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.75;

ALTER TABLE llm_compression_policy_versions
    ADD CONSTRAINT ck_compression_trigger_ratio
        CHECK (trigger_ratio > 0 AND trigger_ratio < 1);
