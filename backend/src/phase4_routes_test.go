package main

import (
	"testing"

	"github.com/gin-gonic/gin"

	"athena-golang/src/knowledge/service"
)

func TestPhase4KnowledgeRoutesRegistered(t *testing.T) {
	gin.SetMode(gin.TestMode)
	kbSvc := knowledge.NewKnowledgeService(nil, nil, nil, nil, nil, 0.35, "test")
	projKB := knowledge.NewProjectKnowledgeService(nil, kbSvc)

	r := NewRouterWithDeps(RouterDeps{
		KnowledgeService:        kbSvc,
		ProjectKnowledgeService: projKB,
	})

	routes := r.Routes()
	expected := map[string]bool{
		"POST /api/v1/knowledge-bases":                                 false,
		"GET /api/v1/knowledge-bases":                                  false,
		"POST /api/v1/knowledge-bases/:base_id/documents/text":         false,
		"POST /api/v1/knowledge-bases/:base_id/documents/upload":       false,
		"POST /api/v1/knowledge-bases/:base_id/search":                 false,
		"GET /api/v1/projects/:project_id/knowledge-bases":             false,
		"PUT /api/v1/projects/:project_id/knowledge-bases/:base_id":    false,
		"DELETE /api/v1/projects/:project_id/knowledge-bases/:base_id": false,
	}
	for _, rt := range routes {
		key := rt.Method + " " + rt.Path
		if _, ok := expected[key]; ok {
			expected[key] = true
		}
	}
	for k, ok := range expected {
		if !ok {
			t.Fatalf("missing knowledge route: %s", k)
		}
	}
}
