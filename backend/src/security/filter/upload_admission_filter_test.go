package filter

import (
	"bytes"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
)

func init() {
	gin.SetMode(gin.TestMode)
}

func TestUploadAdmissionMiddleware(t *testing.T) {
	if MatchUploadPolicy(http.MethodGet, "/api/v1/me/skills") != nil {
		t.Fatalf("GET should not match upload policy")
	}
	if MatchUploadPolicy(http.MethodPost, "") != nil {
		t.Fatalf("empty path should not match")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/upload"); p == nil || p.Kind != "knowledge" {
		t.Fatalf("expected knowledge policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/knowledge-bases/kb1/documents/d1/versions/upload"); p == nil || p.Kind != "knowledge" {
		t.Fatalf("expected knowledge version policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/admin/skills/import"); p == nil || p.Kind != "skill" {
		t.Fatalf("expected skill policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/admin/skills/s1/versions"); p == nil || p.Kind != "skill" {
		t.Fatalf("expected skill version policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/sessions/s1/files"); p == nil || p.Kind != "session_file" {
		t.Fatalf("expected session_file policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/me/skills/parse"); p == nil || p.Kind != "personal_markdown" {
		t.Fatalf("expected personal_markdown policy")
	}
	if p := MatchUploadPolicy(http.MethodPost, "/api/v1/me/skills"); p == nil || p.Kind != "personal_json" {
		t.Fatalf("expected personal_json policy")
	}
	if MatchUploadPolicy(http.MethodPost, "/api/v1/other") != nil {
		t.Fatalf("unrelated path should return nil")
	}

	r := gin.New()
	r.Use(UploadAdmissionMiddleware())
	r.POST("/api/v1/other", func(c *gin.Context) { c.Status(http.StatusOK) })
	r.POST("/api/v1/me/skills/parse", func(c *gin.Context) {
		_, err := io.ReadAll(c.Request.Body)
		if err != nil {
			_ = c.Error(err)
			return
		}
		c.Status(http.StatusOK)
	})
	r.POST("/api/v1/me/skills", func(c *gin.Context) {
		_, err := io.ReadAll(c.Request.Body)
		if err != nil {
			WriteUploadRequestError(c, err)
			return
		}
		c.Status(http.StatusOK)
	})

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/other", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("expected 200, got %d", w.Code)
	}

	req := httptest.NewRequest(http.MethodPost, "/api/v1/me/skills/parse", strings.NewReader("hi"))
	req.Header.Set("Content-Length", "999999999")
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusRequestEntityTooLarge || !strings.Contains(w.Body.String(), "skill_markdown_too_large") {
		t.Fatalf("expected 413 on content-length, got %d %s", w.Code, w.Body.String())
	}

	bigBody := bytes.Repeat([]byte("a"), maxPersonalMarkdownBytes+personalMarkdownMultipartOverhead+10)
	req = httptest.NewRequest(http.MethodPost, "/api/v1/me/skills/parse", io.NopCloser(bytes.NewReader(bigBody)))
	req.ContentLength = -1
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("expected 413 on streaming overflow, got %d %s", w.Code, w.Body.String())
	}

	req = httptest.NewRequest(http.MethodPost, "/api/v1/me/skills", strings.NewReader(`{"ok":true}`))
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusOK {
		t.Fatalf("expected 200 on small upload, got %d", w.Code)
	}

	ptl := &PayloadTooLargeError{OverflowCode: "too_big"}
	if ptl.Error() != "too_big" {
		t.Fatalf("unexpected Error()")
	}
	w = httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	WriteUploadRequestError(c, ptl)
	if w.Code != http.StatusRequestEntityTooLarge {
		t.Fatalf("expected 413, got %d", w.Code)
	}
	w = httptest.NewRecorder()
	c, _ = gin.CreateTestContext(w)
	WriteUploadRequestError(c, errors.New("bad json"))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("expected 422, got %d", w.Code)
	}

	lrc := &limitedReadCloser{rc: io.NopCloser(strings.NewReader("abc")), maximumBytes: 10}
	if err := lrc.Close(); err != nil {
		t.Fatalf("Close failed: %v", err)
	}
}
