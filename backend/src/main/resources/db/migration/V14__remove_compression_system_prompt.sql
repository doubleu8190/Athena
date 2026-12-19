ALTER TABLE runs
    DROP CONSTRAINT IF EXISTS fk_runs_compression_prompt_version;

ALTER TABLE runs
    DROP COLUMN IF EXISTS compression_prompt_version_id;

DELETE FROM system_prompt_settings
WHERE kind = 'compression';

UPDATE system_prompt_versions
SET restored_from_version_id = NULL
WHERE kind = 'compression'
  AND restored_from_version_id IS NOT NULL;

DELETE FROM system_prompt_versions
WHERE kind = 'compression';

ALTER TABLE system_prompt_settings
    DROP CONSTRAINT IF EXISTS ck_system_prompt_settings_kind;

ALTER TABLE system_prompt_settings
    ADD CONSTRAINT ck_system_prompt_settings_kind
        CHECK (kind IN ('main'));

ALTER TABLE system_prompt_versions
    DROP CONSTRAINT IF EXISTS ck_system_prompt_versions_kind;

ALTER TABLE system_prompt_versions
    ADD CONSTRAINT ck_system_prompt_versions_kind
        CHECK (kind IN ('main'));
