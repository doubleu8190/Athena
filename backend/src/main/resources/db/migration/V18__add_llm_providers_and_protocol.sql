CREATE TABLE llm_providers (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    driver_key VARCHAR(64) NOT NULL,
    base_url VARCHAR(2048),
    catalog_base_url VARCHAR(2048),
    api_key_ciphertext BYTEA NOT NULL,
    api_key_nonce BYTEA NOT NULL,
    api_key_encryption_key_version INTEGER NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT true,
    last_synced_at TIMESTAMPTZ,
    last_sync_status VARCHAR(32),
    last_sync_error VARCHAR(255),
    deleted_at TIMESTAMPTZ,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_llm_providers_sync_status CHECK (
        last_sync_status IS NULL OR last_sync_status IN ('success', 'failed')
    ),
    CONSTRAINT ck_llm_providers_version CHECK (version >= 1)
);

CREATE UNIQUE INDEX uq_llm_providers_name_active ON llm_providers (name) WHERE deleted_at IS NULL;
CREATE INDEX ix_llm_providers_active ON llm_providers (created_at, id) WHERE deleted_at IS NULL;

ALTER TABLE llm_model_profile_versions
    DROP CONSTRAINT ck_llm_profile_protocol;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_protocol CHECK (protocol IN ('chat_completions', 'anthropic_messages'));

ALTER TABLE llm_model_profile_versions
    DROP COLUMN api_key_ciphertext,
    DROP COLUMN api_key_nonce,
    DROP COLUMN api_key_encryption_key_version,
    ADD COLUMN provider_id VARCHAR(64) NOT NULL REFERENCES llm_providers(id) ON DELETE RESTRICT,
    ADD COLUMN sync_source VARCHAR(16) NOT NULL DEFAULT 'manual',
    ADD COLUMN sync_status VARCHAR(32) NOT NULL DEFAULT 'active',
    ADD COLUMN last_synced_at TIMESTAMPTZ;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_sync_source CHECK (sync_source IN ('manual', 'synced')),
    ADD CONSTRAINT ck_llm_profile_sync_status CHECK (sync_status IN ('active', 'missing_upstream'));

CREATE UNIQUE INDEX uq_llm_profile_provider_model_active
    ON llm_model_profile_versions (provider_id, model)
    WHERE deleted_at IS NULL;

CREATE INDEX ix_llm_profile_provider_active
    ON llm_model_profile_versions (provider_id)
    WHERE deleted_at IS NULL;
