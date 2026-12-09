ALTER TABLE user_memories
    ADD COLUMN scope VARCHAR(16) NOT NULL DEFAULT 'personal',
    ADD COLUMN project_id VARCHAR(64) NULL REFERENCES projects(id) ON DELETE CASCADE,
    ADD COLUMN category VARCHAR(32) NOT NULL DEFAULT 'fact',
    ADD COLUMN pinned BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN source_session_id VARCHAR(64) NULL;

-- 存量显式记忆平滑升级为常驻偏好，保持老用户既有上下文行为不变
UPDATE user_memories
SET pinned = true,
    category = 'preference'
WHERE scope = 'personal';

ALTER TABLE user_memories
    DROP CONSTRAINT ck_user_memories_source,
    ADD CONSTRAINT ck_user_memories_source CHECK (source IN ('manual', 'chat_explicit', 'chat_auto')),
    ADD CONSTRAINT ck_user_memories_scope CHECK (scope IN ('personal', 'project')),
    ADD CONSTRAINT ck_user_memories_category CHECK (category IN ('preference', 'fact', 'decision', 'experience')),
    ADD CONSTRAINT ck_user_memories_scope_project CHECK (
        (scope = 'personal' AND project_id IS NULL)
        OR (scope = 'project' AND project_id IS NOT NULL)
    );

CREATE INDEX ix_user_memories_scope_pinned
    ON user_memories (user_id, scope, project_id, pinned DESC, updated_at DESC, id DESC);

CREATE INDEX ix_user_memories_project
    ON user_memories (project_id)
    WHERE project_id IS NOT NULL;
