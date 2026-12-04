package main

import (
	mcpapi "athena-golang/src/mcp/api"
	orgentity "athena-golang/src/org/entity"
	"athena-golang/src/security/filter"
	skillapi "athena-golang/src/skill/api"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
	"athena-golang/src/skill/service"
	"athena-golang/src/subagent/service"
	"athena-golang/src/tool/service"
)

func TestPhase3RoutesAndRoleBoundaries(t *testing.T) {
	gin.SetMode(gin.TestMode)

	deptAdminAuth := &stubAuthenticator{
		ctx: &auth.AuthContext{
			User:      orgentity.User{ID: "u_dept", Role: "dept_admin", Status: "active"},
			SessionID: "ses_1",
		},
	}

	r := NewRouterWithDeps(RouterDeps{
		AuthService:     nil,
		ToolManager:     tool.NewToolManager(nil, nil, nil, nil),
		SkillService:    skill.NewSkillService(nil, nil, nil),
		SubagentService: subagent.NewSubagentService(nil, nil),
	})

	routes := r.Routes()
	expected := map[string]bool{
		"POST /api/v1/admin/mcp/servers":                       false,
		"PATCH /api/v1/admin/mcp/servers/:server_id":           false,
		"POST /api/v1/admin/mcp/servers/:server_id/rediscover": false,
		"PATCH /api/v1/admin/tools/batch-approval":             false,
		"GET /api/v1/tools":                                    false,
		"GET /api/v1/skills":                                   false,
		"POST /api/v1/me/skills/parse":                         false,
		"POST /api/v1/admin/skills/import":                     false,
		"GET /api/v1/admin/subagents/available-tools":          false,
	}
	for _, rt := range routes {
		key := rt.Method + " " + rt.Path
		if _, ok := expected[key]; ok {
			expected[key] = true
		}
	}
	for k, ok := range expected {
		if !ok {
			t.Fatalf("missing route: %s", k)
		}
	}

	// 验证 dept_admin 访问 /api/v1/admin/mcp/servers 被中间件拦截 403，
	// 而访问 /api/v1/admin/skills/parse-markdown 可穿透中间件直达业务路由。
	r2 := gin.New()
	r2.Use(filter.AuthPrecheckMiddleware(deptAdminAuth, filter.DefaultCookieName, ""))
	mcpapi.RegisterMCPRoutes(r2, tool.NewToolManager(nil, nil, nil, nil))
	skillapi.RegisterSkillRoutes(r2, skill.NewSkillService(nil, nil, nil))

	reqMCP := httptest.NewRequest(http.MethodGet, "/api/v1/admin/mcp/servers", nil)
	reqMCP.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	recMCP := httptest.NewRecorder()
	r2.ServeHTTP(recMCP, reqMCP)
	if recMCP.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for dept_admin on mcp servers, got %d", recMCP.Code)
	}

	reqSkill := httptest.NewRequest(http.MethodPost, "/api/v1/admin/skills/parse-markdown", strings.NewReader(`{"markdown":"---\nslug: demo\n---\nhello"}`))
	reqSkill.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	recSkill := httptest.NewRecorder()
	r2.ServeHTTP(recSkill, reqSkill)
	if recSkill.Code != http.StatusOK {
		t.Fatalf("expected 200 for dept_admin on skill parse-markdown, got %d %s", recSkill.Code, recSkill.Body.String())
	}

	// 验证 MCP 路由无效 JSON 返回脱敏 422 mcp_request_invalid 与 Cache-Control: no-store
	superAuth := &stubAuthenticator{
		ctx: &auth.AuthContext{
			User:      orgentity.User{ID: "u_super", Role: "super_admin", Status: "active"},
			SessionID: "ses_2",
		},
	}
	r3 := gin.New()
	r3.Use(filter.AuthPrecheckMiddleware(superAuth, filter.DefaultCookieName, ""))
	mcpapi.RegisterMCPRoutes(r3, tool.NewToolManager(nil, nil, nil, nil))

	reqBadMCP := httptest.NewRequest(http.MethodPost, "/api/v1/admin/mcp/servers", strings.NewReader(`{"bad_secret":"sk-leak"}`))
	reqBadMCP.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	recBadMCP := httptest.NewRecorder()
	r3.ServeHTTP(recBadMCP, reqBadMCP)
	if recBadMCP.Code != http.StatusUnprocessableEntity || !strings.Contains(recBadMCP.Body.String(), "mcp_request_invalid") || strings.Contains(recBadMCP.Body.String(), "sk-leak") {
		t.Fatalf("expected sanitized 422 mcp_request_invalid, got %d %s", recBadMCP.Code, recBadMCP.Body.String())
	}
	if recBadMCP.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("expected Cache-Control: no-store, got %q", recBadMCP.Header().Get("Cache-Control"))
	}
}
