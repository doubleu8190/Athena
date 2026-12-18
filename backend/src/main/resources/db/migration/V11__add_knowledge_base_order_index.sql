CREATE INDEX IF NOT EXISTS ix_knowledge_bases_updated_id
    ON knowledge_bases (updated_at DESC, id DESC);
