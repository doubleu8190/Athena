CREATE INDEX IF NOT EXISTS ix_auth_sessions_revoked_at
    ON auth_sessions (revoked_at)
    WHERE revoked_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_eval_runs_created_at
    ON eval_runs (created_at ASC, id ASC);

CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public;

CREATE INDEX IF NOT EXISTS ix_users_display_name_trgm
    ON users USING GIN (display_name gin_trgm_ops)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS ix_users_email_trgm
    ON users USING GIN (email gin_trgm_ops)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS ix_users_employee_no_trgm
    ON users USING GIN (employee_no gin_trgm_ops)
    WHERE deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS ix_user_memories_content_trgm
    ON user_memories USING GIN (content gin_trgm_ops);
