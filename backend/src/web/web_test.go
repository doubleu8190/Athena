package web

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/go-playground/validator/v10"
	"github.com/jackc/pgx/v5/pgconn"
	"gorm.io/gorm"
)

func init() {
	gin.SetMode(gin.TestMode)
}

func TestDomainErrors(t *testing.T) {
	var nilErr *DomainError
	if nilErr.Error() != "" {
		t.Fatalf("expected empty string for nil DomainError")
	}
	cases := []struct {
		err    *DomainError
		status int
		code   string
	}{
		{ErrBadRequest("bad"), http.StatusBadRequest, "bad"},
		{ErrUnauthorized("unauth"), http.StatusUnauthorized, "unauth"},
		{ErrForbidden("forbid"), http.StatusForbidden, "forbid"},
		{ErrNotFound("nf"), http.StatusNotFound, "nf"},
		{ErrConflict("conf"), http.StatusConflict, "conf"},
		{ErrUnprocessable("unproc"), http.StatusUnprocessableEntity, "unproc"},
		{ErrTooManyRequests("tmr"), http.StatusTooManyRequests, "tmr"},
		{ErrServiceUnavailable("su"), http.StatusServiceUnavailable, "su"},
		{NewFieldDomainError(http.StatusBadRequest, "bad_field", "name", "a/b"), http.StatusBadRequest, "bad_field"},
	}
	for _, tc := range cases {
		if tc.err.Status != tc.status || tc.err.Error() != tc.code {
			t.Fatalf("got (%d, %q), want (%d, %q)", tc.err.Status, tc.err.Error(), tc.status, tc.code)
		}
	}
}

func TestWriteErrorAndHelpers(t *testing.T) {
	// nil error -> no write
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodGet, "/api/v1/test", nil)
	WriteError(c, nil)
	if w.Body.Len() != 0 {
		t.Fatalf("expected empty body for nil error")
	}

	// plain DomainError
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodGet, "/api/v1/test", nil)
	WriteError(c, ErrNotFound("item_not_found"))
	if w.Code != http.StatusNotFound || !strings.Contains(w.Body.String(), `"item_not_found"`) {
		t.Fatalf("unexpected response: %d %s", w.Code, w.Body.String())
	}

	// structured field DomainError
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/api/v1/test", nil)
	WriteError(c, NewFieldDomainError(http.StatusUnprocessableEntity, "invalid_member", "file", "scripts/a.py"))
	if w.Code != http.StatusUnprocessableEntity || !strings.Contains(w.Body.String(), `"member_path":"scripts/a.py"`) {
		t.Fatalf("unexpected field error response: %d %s", w.Code, w.Body.String())
	}

	// validator.ValidationErrors
	type sampleReq struct {
		Name string `validate:"required"`
	}
	valErr := validator.New().Struct(sampleReq{})
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/api/v1/test", nil)
	WriteError(c, valErr)
	if w.Code != http.StatusUnprocessableEntity || !strings.Contains(w.Body.String(), `"validation_error"`) {
		t.Fatalf("unexpected validation response: %d %s", w.Code, w.Body.String())
	}

	// database unavailable on /api/v1
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodGet, "/api/v1/items", nil)
	WriteError(c, gorm.ErrInvalidDB)
	if w.Code != http.StatusServiceUnavailable || !strings.Contains(w.Body.String(), `"database_unavailable"`) {
		t.Fatalf("unexpected db unavailable response: %d %s", w.Code, w.Body.String())
	}

	// pgconn.ConnectError on /api/v1
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodGet, "/api/v1", nil)
	WriteError(c, &pgconn.ConnectError{})
	if w.Code != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 for pgconn.ConnectError, got %d", w.Code)
	}

	// generic internal error
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodGet, "/other", nil)
	WriteError(c, errors.New("unexpected"))
	if w.Code != http.StatusInternalServerError || !strings.Contains(w.Body.String(), `"internal_server_error"`) {
		t.Fatalf("unexpected 500 response: %d %s", w.Code, w.Body.String())
	}

	// WriteRequestInvalid
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	WriteRequestInvalid(c)
	if w.Code != http.StatusUnprocessableEntity || !strings.Contains(w.Body.String(), `"request_invalid"`) {
		t.Fatalf("unexpected WriteRequestInvalid: %d %s", w.Code, w.Body.String())
	}
}

func TestRecoveryMiddlewareAndHealth(t *testing.T) {
	r := gin.New()
	r.Use(RecoveryMiddleware())
	NewHealthController().RegisterRoutes(r)
	r.GET("/panic-err", func(c *gin.Context) { panic(ErrForbidden("no_access")) })
	r.GET("/panic-str", func(c *gin.Context) { panic("boom") })

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/health", nil))
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"ok"`) {
		t.Fatalf("health failed: %d %s", w.Code, w.Body.String())
	}

	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/panic-err", nil))
	if w.Code != http.StatusForbidden || !strings.Contains(w.Body.String(), `"no_access"`) {
		t.Fatalf("panic-err failed: %d %s", w.Code, w.Body.String())
	}

	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/panic-str", nil))
	if w.Code != http.StatusInternalServerError || !strings.Contains(w.Body.String(), `"internal_server_error"`) {
		t.Fatalf("panic-str failed: %d %s", w.Code, w.Body.String())
	}
}
