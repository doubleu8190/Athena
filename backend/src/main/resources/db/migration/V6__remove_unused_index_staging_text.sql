-- Keyword text is generated from persisted slices at index-write time.
ALTER TABLE knowledge_index_staging DROP COLUMN IF EXISTS index_text;
