ALTER TABLE llm_model_profile_versions
    ADD COLUMN max_rpm INTEGER NULL;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_max_rpm
        CHECK (max_rpm IS NULL OR (max_rpm > 0 AND max_rpm <= 100000));
