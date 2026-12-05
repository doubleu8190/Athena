package filter

import (
	"crypto/tls"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"athena-golang/src/config"
	secmodel "athena-golang/src/security/model"

	"github.com/gin-gonic/gin"
)

type fakeAuthenticator struct {
	ctx *secmodel.AuthContext
	err error
}

func (f fakeAuthenticator) Authenticate(token string) (*secmodel.AuthContext, error) {
	return f.ctx, f.err
}

func TestAuthPrecheckMiddleware(t *testing.T) {
	runReq := func(auth secmodel.Authenticator, props *config.AthenaProperties, req *http.Request) *httptest.ResponseRecorder {
		r := gin.New()
		r.Use(AuthPrecheckMiddleware(auth, props))
		r.Any("/*any", func(c *gin.Context) {
			ctx := CurrentAuth(c)
			if _, err := RequireAuth(c); err != nil && ctx != nil {
				t.Errorf("RequireAuth mismatch")
			}
			c.JSON(http.StatusOK, gin.H{"ok": true, "has_auth": ctx != nil})
		})
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		return w
	}

	if w := runReq(fakeAuthenticator{}, nil, httptest.NewRequest(http.MethodGet, "/health", nil)); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for /health, got %d", w.Code)
	}
	if w := runReq(fakeAuthenticator{}, nil, httptest.NewRequest(http.MethodOptions, "/api/v1/sessions", nil)); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for OPTIONS, got %d", w.Code)
	}

	req := httptest.NewRequest(http.MethodPost, "/api/v1/sessions", nil)
	req.Host = "app.local"
	req.Header.Set("Origin", "https://other.example")
	if w := runReq(fakeAuthenticator{}, &config.AthenaProperties{PublicOrigin: "https://pub.local"}, req); w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for bad origin, got %d", w.Code)
	}

	req = httptest.NewRequest(http.MethodPost, "/api/v1/auth/login", nil)
	req.Host = "app.local"
	req.Header.Set("X-Forwarded-Proto", "https")
	req.Header.Set("Origin", "https://app.local")
	if w := runReq(fakeAuthenticator{}, nil, req); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for public login route, got %d", w.Code)
	}

	req = httptest.NewRequest(http.MethodPost, "/api/v1/auth/logout", nil)
	req.Host = "app.local"
	req.TLS = &tls.ConnectionState{}
	req.Header.Set("Origin", "https://app.local")
	if w := runReq(fakeAuthenticator{}, nil, req); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for TLS public route, got %d", w.Code)
	}

	if w := runReq(nil, nil, httptest.NewRequest(http.MethodGet, "/api/v1/sessions", nil)); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for nil authenticator, got %d", w.Code)
	}
	if w := runReq(fakeAuthenticator{}, nil, httptest.NewRequest(http.MethodGet, "/api/v1/sessions", nil)); w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without cookie, got %d", w.Code)
	}

	req = httptest.NewRequest(http.MethodGet, "/api/v1/sessions", nil)
	req.AddCookie(&http.Cookie{Name: DefaultCookieName, Value: "tok"})
	if w := runReq(fakeAuthenticator{err: errors.New("db down")}, nil, req); w.Code != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 on auth error, got %d", w.Code)
	}
	if w := runReq(fakeAuthenticator{}, nil, req); w.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 when authCtx is nil, got %d", w.Code)
	}

	memberCtx := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1", Role: secmodel.UserRoleMember}}
	reqAdmin := httptest.NewRequest(http.MethodGet, "/api/v1/admin/users", nil)
	reqAdmin.AddCookie(&http.Cookie{Name: DefaultCookieName, Value: "tok"})
	if w := runReq(fakeAuthenticator{ctx: memberCtx}, nil, reqAdmin); w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for member on admin path, got %d", w.Code)
	}

	reqSkill := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skills", nil)
	reqSkill.AddCookie(&http.Cookie{Name: DefaultCookieName, Value: "tok"})
	if w := runReq(fakeAuthenticator{ctx: memberCtx}, nil, reqSkill); w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for member on admin skills, got %d", w.Code)
	}

	deptCtx := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u2", Role: secmodel.UserRoleDeptAdmin}}
	if w := runReq(fakeAuthenticator{ctx: deptCtx}, nil, reqSkill); w.Code != http.StatusOK {
		t.Fatalf("expected 200 for dept_admin on admin skills, got %d", w.Code)
	}
	if w := runReq(fakeAuthenticator{ctx: deptCtx}, nil, reqAdmin); w.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for dept_admin on admin users, got %d", w.Code)
	}

	superCtx := &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u3", Role: secmodel.UserRoleSuperAdmin}}
	w := runReq(fakeAuthenticator{ctx: superCtx}, nil, reqAdmin)
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"has_auth":true`) {
		t.Fatalf("expected 200 with auth for super_admin, got %d %s", w.Code, w.Body.String())
	}

	w2 := httptest.NewRecorder()
	c2, _ := gin.CreateTestContext(w2)
	if _, err := RequireAuth(c2); err == nil {
		t.Fatalf("expected error from RequireAuth on empty context")
	}
	c2.Set(PreAuthContextAttr, superCtx)
	if got, err := RequireAuth(c2); err != nil || got != superCtx {
		t.Fatalf("expected superCtx from RequireAuth, got %+v %v", got, err)
	}
	reqEmptyHost := httptest.NewRequest(http.MethodPost, "/api/v1/sessions", nil)
	reqEmptyHost.Host = ""
	if got := resolveRequestOrigin(reqEmptyHost); got != "" {
		t.Fatalf("expected empty origin for empty host, got %q", got)
	}
}
