CREATE INDEX IF NOT EXISTS ix_skills_admin_visibility_slug_id
    ON skills (visibility_scope, slug ASC, id ASC)
    WHERE deleted_at IS NULL;

DROP INDEX IF EXISTS ix_knowledge_bases_updated_id;
CREATE INDEX IF NOT EXISTS ix_knowledge_bases_updated_id
    ON knowledge_bases (updated_at DESC, id DESC)
    WHERE deleted_at IS NULL;
