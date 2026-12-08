-- Keep the old retrieval columns until backfill/cutover has been verified.
ALTER TABLE knowledge_chunks ALTER COLUMN search_document SET DEFAULT ''::tsvector;
CREATE TABLE knowledge_index_staging (
    chunk_id VARCHAR(64) PRIMARY KEY REFERENCES knowledge_chunks(id) ON DELETE CASCADE,
    index_text TEXT NOT NULL,
    vector_json JSONB,
    indexed_title VARCHAR(255) NOT NULL
);

-- Coalesce rename requests while a version already has a pending index refresh.
CREATE UNIQUE INDEX uq_knowledge_reindex_pending ON knowledge_jobs(target_id)
    WHERE kind='reindex' AND state IN ('queued','retry','processing');
