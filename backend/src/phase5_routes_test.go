package main

import (
	"testing"

	"github.com/gin-gonic/gin"

	"athena-golang/src/run/service"
)

func TestPhase5RunRoutesRegistered(t *testing.T) {
	gin.SetMode(gin.TestMode)
	runSvc := run.NewRunService(nil)
	streamSvc := run.NewRunStreamService(runSvc, nil, nil)

	r := NewRouterWithDeps(RouterDeps{
		RunService:       runSvc,
		RunStreamService: streamSvc,
	})

	routes := r.Routes()
	expected := map[string]bool{
		"POST /api/v1/sessions/:session_id/runs":                                                 false,
		"GET /api/v1/sessions/:session_id/runs":                                                  false,
		"GET /api/v1/sessions/:session_id/runs/:run_id":                                          false,
		"POST /api/v1/sessions/:session_id/runs/:run_id/cancel":                                  false,
		"POST /api/v1/sessions/:session_id/runs/:run_id/input-requests/:input_request_id/answer": false,
		"GET /api/v1/sessions/:session_id/runs/:run_id/events":                                   false,
		"GET /api/v1/sessions/:session_id/runs/:run_id/tool-calls":                               false,
		"POST /api/v1/sessions/:session_id/runs/:run_id/tool-calls/:call_id/approval":            false,
		"GET /api/v1/sessions/:session_id/runs/:run_id/stream":                                   false,
	}
	for _, rt := range routes {
		key := rt.Method + " " + rt.Path
		if _, ok := expected[key]; ok {
			expected[key] = true
		}
	}
	for k, ok := range expected {
		if !ok {
			t.Fatalf("missing run route: %s", k)
		}
	}
}
