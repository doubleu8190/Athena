package controller

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	filemodel "athena-golang/src/file/model"
	fileservice "athena-golang/src/file/service"
	"athena-golang/src/security/filter"
	secmodel "athena-golang/src/security/model"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"github.com/gin-gonic/gin"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func init() { gin.SetMode(gin.TestMode) }

type fcRes struct{ n int64 }

func (r fcRes) LastInsertId() (int64, error) { return 0, nil }
func (r fcRes) RowsAffected() (int64, error) { return r.n, nil }

type fcRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *fcRows) Columns() []string { return r.cols }
func (r *fcRows) Close() error      { return nil }
func (r *fcRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type fcH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	fcOnce sync.Once
	fcMu   sync.Mutex
	fcHs   = map[string]*fcH{}
)

type fcDrv struct{}

func (d *fcDrv) Open(dsn string) (driver.Conn, error) {
	fcMu.Lock()
	h := fcHs[dsn]
	fcMu.Unlock()
	return &fcConn{h: h}, nil
}

type fcConn struct{ h *fcH }

func (c *fcConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *fcConn) Close() error                        { return nil }
func (c *fcConn) Begin() (driver.Tx, error)           { return &fcTx{}, nil }
func (c *fcConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fcTx{}, nil
}
func (c *fcConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return fcRes{n: 1}, nil
}
func (c *fcConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &fcRows{}, nil
}

type fcTx struct{}

func (t *fcTx) Commit() error   { return nil }
func (t *fcTx) Rollback() error { return nil }

func TestSessionFileController(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sha := common.SHA256HexString("hello")
	fcOnce.Do(func() { sql.Register("file_ctl_mock_pg", &fcDrv{}) })
	fcMu.Lock()
	fcHs[t.Name()] = &fcH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			if strings.Contains(strings.ToLower(q), `from "sessions"`) {
				return &fcRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			}
			return &fcRows{
				cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "created_at"},
				data: [][]driver.Value{{"f1", "s1", "u1", "upload", "a.txt", "text/plain", int64(5), sha, "session-files/ab/f1", "none", now}},
			}, nil
		},
	}
	fcMu.Unlock()
	t.Cleanup(func() { fcMu.Lock(); delete(fcHs, t.Name()); fcMu.Unlock() })

	sqlDB, _ := sql.Open("file_ctl_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), storage.NewObjectStorageService(config.StorageProperties{}))
	ctl := NewSessionFileController(svc)

	r := gin.New()
	var authCtx *secmodel.AuthContext
	r.Use(func(c *gin.Context) {
		if authCtx != nil {
			c.Set(filter.PreAuthContextAttr, authCtx)
		}
		c.Next()
	})
	ctl.RegisterRoutes(r)

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/v1/sessions/s1/files", nil))
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unauth: %d", w.Code)
	}

	authCtx = &secmodel.AuthContext{User: secmodel.AuthUser{ID: "u1"}}
	// Upload missing file -> 422
	w = httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/sessions/s1/files", nil))
	if w.Code != http.StatusUnprocessableEntity {
		t.Fatalf("upload no file: %d", w.Code)
	}
	// Upload idempotent replay -> 201
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	fw, _ := mw.CreateFormFile("file", "a.txt")
	_, _ = fw.Write([]byte("hello"))
	_ = mw.Close()
	req := httptest.NewRequest(http.MethodPost, "/api/v1/sessions/s1/files", &body)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	req.Header.Set("Idempotency-Key", "ik-1")
	w = httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != http.StatusCreated {
		t.Fatalf("upload ok: %d %s", w.Code, w.Body.String())
	}

	// List, Get, Content, Download, Preview
	for _, tc := range []struct {
		p    string
		want int
	}{
		{"/api/v1/sessions/s1/files?limit=0", http.StatusUnprocessableEntity},
		{"/api/v1/sessions/s1/files?limit=10", http.StatusOK},
		{"/api/v1/sessions/s1/files/f1", http.StatusOK},
		{"/api/v1/sessions/s1/files/f1/content?offset=-1", http.StatusUnprocessableEntity},
		{"/api/v1/sessions/s1/files/f1/content?limit_bytes=0", http.StatusUnprocessableEntity},
		{"/api/v1/sessions/s1/files/f1/content?offset=5&limit_bytes=10", http.StatusOK},
		{"/api/v1/sessions/s1/files/f1/preview", http.StatusUnsupportedMediaType},
		{"/api/v1/sessions/s1/files/f1/download", http.StatusServiceUnavailable},
	} {
		w = httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(http.MethodGet, tc.p, nil))
		if w.Code != tc.want {
			t.Fatalf("GET %s = %d, want %d (body=%s)", tc.p, w.Code, tc.want, w.Body.String())
		}
	}

	// streamFileResponse & buildASCIIFallback direct tests
	w = httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	streamFileResponse(c, &filemodel.DownloadedFileStream{
		File:   filemodel.SessionFileResponse{Filename: "中文.png", MimeType: "image/png", SizeBytes: 3},
		Stream: io.NopCloser(strings.NewReader("abc")),
	}, "inline", "default-src 'none'")
	if w.Code != http.StatusOK || w.Body.String() != "abc" || w.Header().Get("Content-Security-Policy") == "" {
		t.Fatalf("streamFileResponse unexpected: %d %q", w.Code, w.Body.String())
	}
	if buildASCIIFallback("   ", "download") != "download" {
		t.Fatalf("buildASCIIFallback empty unexpected")
	}
}
