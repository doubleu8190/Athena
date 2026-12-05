package entity

import (
	"testing"

	accmodel "athena-golang/src/access/model"
)

func TestKnowledgeEntities(t *testing.T) {
	dept := "d1"
	kb := &KnowledgeBaseEntity{
		ID:                "kb1",
		OwnerID:           "u1",
		VisibilityScope:   "department",
		OwnerDepartmentID: &dept,
	}
	if kb.TableName() != "knowledge_bases" {
		t.Fatal("unexpected table name")
	}
	target := kb.ToAccessTarget()
	if target.ResourceType != accmodel.ResourceTypeKnowledgeBase || target.OwnerDepartmentID != "d1" || target.ResourceID != "kb1" {
		t.Fatalf("unexpected target: %+v", target)
	}
	if (KnowledgeDocumentEntity{}).TableName() != "knowledge_documents" ||
		(KnowledgeDocumentVersionEntity{}).TableName() != "knowledge_document_versions" ||
		(KnowledgeSourceEntity{}).TableName() != "knowledge_sources" ||
		(KnowledgeChunkEntity{}).TableName() != "knowledge_chunks" ||
		(KnowledgeJobEntity{}).TableName() != "knowledge_jobs" ||
		(KnowledgeRequestEntity{}).TableName() != "knowledge_requests" ||
		(ProjectKnowledgeBaseEntity{}).TableName() != "project_knowledge_bases" {
		t.Fatal("unexpected table name")
	}
}
