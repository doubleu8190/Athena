package main

import (
	orgentity "athena-golang/src/org/entity"
	"athena-golang/src/security/filter"
	systempromptapi "athena-golang/src/systemprompt/api"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
	"athena-golang/src/file/service"
	"athena-golang/src/llm/service"
	"athena-golang/src/message/service"
	"athena-golang/src/preference/service"
	"athena-golang/src/project/service"
	"athena-golang/src/session/service"
	"athena-golang/src/systemprompt/service"
)

func TestPhase2RoutesRegisteredAndProtected(t *testing.T) {
	gin.SetMode(gin.TestMode)
	r := NewRouterWithDeps(RouterDeps{
		AuthService:         nil, // 未提供 Cookie 且 authenticator 为 nil 时应拦截 401
		SystemPromptService: systemprompt.NewSystemPromptService(nil),
		PreferenceService:   preference.NewPreferenceService(nil),
		LLMService:          llm.NewModelProfileService(nil, nil),
		ProjectService:      project.NewProjectService(nil),
		SessionService:      session.NewSessionService(nil),
		MessageService:      message.NewMessageService(nil),
		SessionFileService:  file.NewSessionFileService(nil, nil),
	})

	routes := r.Routes()
	expectedPaths := map[string]bool{
		"GET /api/v1/admin/system-prompts/:kind":                  false,
		"GET /api/v1/me/preferences":                              false,
		"POST /api/v1/me/memories":                                false,
		"GET /api/v1/admin/llm/model-profiles":                    false,
		"GET /api/v1/models":                                      false,
		"POST /api/v1/projects":                                   false,
		"POST /api/v1/sessions":                                   false,
		"GET /api/v1/sessions/:session_id/messages":               false,
		"GET /api/v1/sessions/:session_id/files/:file_id/preview": false,
	}
	for _, rt := range routes {
		key := rt.Method + " " + rt.Path
		if _, ok := expectedPaths[key]; ok {
			expectedPaths[key] = true
		}
	}
	for k, found := range expectedPaths {
		if !found {
			t.Fatalf("missing expected route: %s", k)
		}
	}

	// 验证超管与普通用户路由在已认证下的角色隔离
	memberAuth := &stubAuthenticator{
		ctx: &auth.AuthContext{
			User:      orgentity.User{ID: "u_mem", Role: "member", Status: "active"},
			SessionID: "ses_1",
		},
	}
	r2 := NewRouterWithDeps(RouterDeps{
		AuthService:         nil,
		SystemPromptService: systemprompt.NewSystemPromptService(nil),
	})
	_ = r2

	// 使用 filter.AuthPrecheckMiddleware 验证普通用户访问 /api/v1/admin/system-prompts/main 返回 403
	r3 := gin.New()
	r3.Use(filter.AuthPrecheckMiddleware(memberAuth, filter.DefaultCookieName, ""))
	systempromptapi.RegisterSystemPromptRoutes(r3, systemprompt.NewSystemPromptService(nil))

	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/system-prompts/main", nil)
	req.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	rec := httptest.NewRecorder()
	r3.ServeHTTP(rec, req)
	if rec.Code != http.StatusForbidden || !strings.Contains(rec.Body.String(), "admin_required") {
		t.Fatalf("expected 403 admin_required, got %d %s", rec.Code, rec.Body.String())
	}
}
