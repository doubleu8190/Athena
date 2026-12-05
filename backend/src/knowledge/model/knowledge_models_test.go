package model

import (
	"testing"
	"time"

	"athena-golang/src/knowledge/entity"
)

func TestKnowledgeModels(t *testing.T) {
	now := time.Now().UTC()
	kb := &entity.KnowledgeBaseEntity{ID: "kb1", OwnerID: "u1", Name: "KB", VisibilityScope: "personal", CreatedAt: now, UpdatedAt: now}
	kbr := KnowledgeBaseResponseFromEntity(kb, nil)
	if kbr.ID != "kb1" || len(kbr.VisibilityGrants) != 0 {
		t.Fatalf("unexpected KnowledgeBaseResponse: %+v", kbr)
	}

	var nilReq *KnowledgeTextRequest
	if nilReq.ResolvedText() != "" {
		t.Fatal("nil request should return empty")
	}
	if (&KnowledgeTextRequest{Text: "t", Content: "c"}).ResolvedText() != "t" {
		t.Fatal("Text should take precedence")
	}
	if (&KnowledgeTextRequest{Content: "c"}).ResolvedText() != "c" {
		t.Fatal("Content fallback failed")
	}

	ver := &entity.KnowledgeDocumentVersionEntity{ID: "v1", DocumentID: "d1", State: "ready", ChunkCount: 3, CreatedAt: now}
	vr := KnowledgeVersionResponseFromEntity(ver)
	if vr.ID != "v1" || len(vr.Warnings) != 0 {
		t.Fatalf("unexpected version resp: %+v", vr)
	}

	doc := &entity.KnowledgeDocumentEntity{ID: "d1", KnowledgeBaseID: "kb1", Title: "T", CreatedAt: now, UpdatedAt: now}
	dr := KnowledgeDocumentResponseFromEntity(doc, ver)
	if dr.ID != "d1" || dr.LatestVersion == nil || dr.LatestVersion.ID != "v1" {
		t.Fatalf("unexpected doc resp: %+v", dr)
	}
	drNoVer := KnowledgeDocumentResponseFromEntity(doc, nil)
	if drNoVer.LatestVersion != nil {
		t.Fatal("expected nil latest version")
	}
}
