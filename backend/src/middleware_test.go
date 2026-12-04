package main

import (
	orgentity "athena-golang/src/org/entity"
	"athena-golang/src/security/filter"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"

	"athena-golang/src/auth/service"
)

type stubAuthenticator struct {
	ctx *auth.AuthContext
}

func (s *stubAuthenticator) Authenticate(_ context.Context, token string) (*auth.AuthContext, error) {
	if token == "valid-token" {
		return s.ctx, nil
	}
	return nil, nil
}

func TestOriginAndAuthMiddleware(t *testing.T) {
	gin.SetMode(gin.TestMode)
	r := gin.New()
	authStub := &stubAuthenticator{
		ctx: &auth.AuthContext{
			User:      orgentity.User{ID: "u_1", Role: "member", Status: "active"},
			SessionID: "ses_1",
		},
	}
	r.Use(filter.AuthPrecheckMiddleware(authStub, filter.DefaultCookieName, "https://app.athena.local"))
	r.Use(filter.UploadAdmissionMiddleware())
	r.GET("/api/v1/auth/providers", func(c *gin.Context) { c.JSON(200, gin.H{"ok": true}) })
	r.POST("/api/v1/sessions", func(c *gin.Context) { c.JSON(200, gin.H{"ok": true}) })
	r.GET("/api/v1/admin/org/users", func(c *gin.Context) { c.JSON(200, gin.H{"ok": true}) })
	r.POST("/api/v1/knowledge-bases/kb1/documents/upload", func(c *gin.Context) { c.JSON(200, gin.H{"ok": true}) })

	// 1. 公开路径放行
	req1 := httptest.NewRequest(http.MethodGet, "/api/v1/auth/providers", nil)
	rec1 := httptest.NewRecorder()
	r.ServeHTTP(rec1, req1)
	if rec1.Code != http.StatusOK {
		t.Fatalf("expected 200 for public route, got %d", rec1.Code)
	}

	// 2. 跨源 POST 拦截 403 origin_not_allowed
	req2 := httptest.NewRequest(http.MethodPost, "/api/v1/sessions", strings.NewReader("{}"))
	req2.Host = "localhost:8080"
	req2.Header.Set("Origin", "https://evil.com")
	rec2 := httptest.NewRecorder()
	r.ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusForbidden || !strings.Contains(rec2.Body.String(), "origin_not_allowed") {
		t.Fatalf("expected 403 origin_not_allowed, got %d %s", rec2.Code, rec2.Body.String())
	}

	// 3. 未登录访问受保护接口返回 401 not_authenticated
	req3 := httptest.NewRequest(http.MethodPost, "/api/v1/sessions", strings.NewReader("{}"))
	req3.Host = "localhost:8080"
	req3.Header.Set("Origin", "https://app.athena.local")
	rec3 := httptest.NewRecorder()
	r.ServeHTTP(rec3, req3)
	if rec3.Code != http.StatusUnauthorized || !strings.Contains(rec3.Body.String(), "not_authenticated") {
		t.Fatalf("expected 401 not_authenticated, got %d %s", rec3.Code, rec3.Body.String())
	}

	// 4. 普通成员访问超管接口返回 403 admin_required
	req4 := httptest.NewRequest(http.MethodGet, "/api/v1/admin/org/users", nil)
	req4.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	rec4 := httptest.NewRecorder()
	r.ServeHTTP(rec4, req4)
	if rec4.Code != http.StatusForbidden || !strings.Contains(rec4.Body.String(), "admin_required") {
		t.Fatalf("expected 403 admin_required, got %d %s", rec4.Code, rec4.Body.String())
	}

	// 5. 超大上传 Content-Length 预检返回 413 document_file_too_large
	req5 := httptest.NewRequest(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/upload", strings.NewReader("x"))
	req5.AddCookie(&http.Cookie{Name: filter.DefaultCookieName, Value: "valid-token"})
	req5.Header.Set("Content-Length", "99999999")
	rec5 := httptest.NewRecorder()
	r.ServeHTTP(rec5, req5)
	if rec5.Code != http.StatusRequestEntityTooLarge || !strings.Contains(rec5.Body.String(), "document_file_too_large") {
		t.Fatalf("expected 413 document_file_too_large, got %d %s", rec5.Code, rec5.Body.String())
	}
}
