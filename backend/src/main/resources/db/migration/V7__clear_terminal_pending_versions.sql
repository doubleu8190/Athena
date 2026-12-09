-- Clear stale pending_version_id pointers where the referenced version is already in a terminal state.
UPDATE knowledge_documents d
SET pending_version_id = NULL,
    updated_at = now()
FROM knowledge_document_versions v
WHERE d.pending_version_id = v.id
  AND v.state IN ('ready', 'failed');
