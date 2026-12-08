-- Qdrant is the only retrieval index. Existing installations must backfill before this migration.
DROP INDEX IF EXISTS ix_knowledge_chunks_fts;
DROP INDEX IF EXISTS ix_knowledge_chunks_embedding_hnsw;
ALTER TABLE knowledge_chunks DROP COLUMN IF EXISTS search_document;
ALTER TABLE knowledge_chunks DROP COLUMN IF EXISTS embedding;
