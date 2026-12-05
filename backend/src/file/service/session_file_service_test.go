package service

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"athena-golang/src/common"
	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type fsRes struct{ n int64 }

func (r fsRes) LastInsertId() (int64, error) { return 0, nil }
func (r fsRes) RowsAffected() (int64, error) { return r.n, nil }

type fsRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *fsRows) Columns() []string { return r.cols }
func (r *fsRows) Close() error      { return nil }
func (r *fsRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type fsH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	fsOnce sync.Once
	fsMu   sync.Mutex
	fsHs   = map[string]*fsH{}
)

type fsDrv struct{}

func (d *fsDrv) Open(dsn string) (driver.Conn, error) {
	fsMu.Lock()
	h := fsHs[dsn]
	fsMu.Unlock()
	return &fsConn{h: h}, nil
}

type fsConn struct{ h *fsH }

func (c *fsConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *fsConn) Close() error                        { return nil }
func (c *fsConn) Begin() (driver.Tx, error)           { return &fsTx{}, nil }
func (c *fsConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fsTx{}, nil
}
func (c *fsConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return fsRes{n: 1}, nil
}
func (c *fsConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &fsRows{}, nil
}

type fsTx struct{}

func (t *fsTx) Commit() error   { return nil }
func (t *fsTx) Rollback() error { return nil }

func makeZipBytes(t *testing.T, entries map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for name, body := range entries {
		w, _ := zw.Create(name)
		_, _ = w.Write([]byte(body))
	}
	_ = zw.Close()
	return buf.Bytes()
}

func makeFileHeader(t *testing.T, filename, content string) *multipart.FileHeader {
	t.Helper()
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	fw, _ := mw.CreateFormFile("file", filename)
	_, _ = fw.Write([]byte(content))
	_ = mw.Close()
	req := httptest.NewRequest(http.MethodPost, "/", &body)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	_, fh, err := req.FormFile("file")
	if err != nil {
		t.Fatalf("FormFile: %v", err)
	}
	return fh
}

func TestFileValidationHelpers(t *testing.T) {
	// SanitizeFilename
	if got, err := SanitizeFilename(`dir\sub/hello.txt`); err != nil || got != "hello.txt" {
		t.Fatalf("SanitizeFilename: %q %v", got, err)
	}
	for _, bad := range []string{"", ".", "..", "a\x00b", strings.Repeat("a", 260)} {
		if _, err := SanitizeFilename(bad); err == nil {
			t.Fatalf("expected invalid filename for %q", bad)
		}
	}

	dir := t.TempDir()
	// Text types
	txtPath := filepath.Join(dir, "a.txt")
	_ = os.WriteFile(txtPath, []byte("hello"), 0o600)
	if m, err := validateFileType(txtPath, "a.txt", "text/plain; charset=utf-8"); err != nil || m != "text/plain" {
		t.Fatalf("txt validate: %q %v", m, err)
	}
	if _, err := validateFileType(txtPath, "a.txt", "image/png"); err == nil {
		t.Fatalf("expected mime mismatch")
	}
	// JSON valid & invalid
	jsonPath := filepath.Join(dir, "a.json")
	_ = os.WriteFile(jsonPath, []byte(`{"k":1}`), 0o600)
	if m, err := validateFileType(jsonPath, "a.json", ""); err != nil || m != "application/json" {
		t.Fatalf("json validate: %q %v", m, err)
	}
	_ = os.WriteFile(jsonPath, []byte(`{bad`), 0o600)
	if _, err := validateFileType(jsonPath, "a.json", ""); err == nil {
		t.Fatalf("expected invalid json")
	}
	// Unsupported ext
	if _, err := validateFileType(txtPath, "a.exe", ""); err == nil {
		t.Fatalf("expected unsupported ext")
	}
	// Binary magic bytes: pdf, png, jpg, webp
	pdfPath := filepath.Join(dir, "a.pdf")
	_ = os.WriteFile(pdfPath, []byte("%PDF-1.7 test"), 0o600)
	if m, err := validateFileType(pdfPath, "a.pdf", "application/pdf"); err != nil || m != "application/pdf" {
		t.Fatalf("pdf validate: %q %v", m, err)
	}
	pngBytes := []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0}
	jpgBytes := []byte{0xFF, 0xD8, 0xFF, 0xE0}
	webpBytes := []byte("RIFF\x00\x00\x00\x00WEBP")
	if !matchesMagicBytes(".png", pngBytes) || !matchesMagicBytes(".jpg", jpgBytes) || !matchesMagicBytes(".webp", webpBytes) || matchesMagicBytes(".other", pngBytes) {
		t.Fatalf("matchesMagicBytes unexpected")
	}
	// Office zips
	docxBytes := makeZipBytes(t, map[string]string{"word/document.xml": "<doc/>"})
	xlsxBytes := makeZipBytes(t, map[string]string{"xl/workbook.xml": "<wb/>"})
	pptxBytes := makeZipBytes(t, map[string]string{"ppt/presentation.xml": "<p/>"})
	badZipBytes := makeZipBytes(t, map[string]string{"../evil.xml": "x"})
	docxPath := filepath.Join(dir, "a.docx")
	_ = os.WriteFile(docxPath, docxBytes, 0o600)
	if m, err := validateFileType(docxPath, "a.docx", ""); err != nil || !strings.Contains(m, "wordprocessingml") {
		t.Fatalf("docx validate: %q %v", m, err)
	}
	if err := validateOfficeZipBytes(xlsxBytes, "xl/workbook.xml"); err != nil {
		t.Fatalf("xlsx validate: %v", err)
	}
	if err := validateOfficeZipBytes(pptxBytes, "ppt/presentation.xml"); err != nil {
		t.Fatalf("pptx validate: %v", err)
	}
	if err := validateOfficeZipBytes(badZipBytes, "word/document.xml"); err == nil {
		t.Fatalf("expected bad zip path rejected")
	}

	// validateArtifactMimeType
	for _, tc := range []struct {
		name string
		data []byte
		want string
	}{
		{"a.txt", []byte("hi"), "text/plain"},
		{"a.png", pngBytes, "image/png"},
		{"a.docx", docxBytes, "application/vnd.openxmlformats-officedocument.wordprocessingml.document"},
		{"a.zip", []byte("PK"), "application/zip"},
		{"a.tsv", []byte("a\tb"), "text/tab-separated-values"},
		{"a.tsv", []byte{0xff, 0xfe}, "application/octet-stream"},
		{"a.py", []byte("print(1)"), "text/plain"},
		{"a.bin", []byte{0, 1}, "application/octet-stream"},
	} {
		got, err := validateArtifactMimeType(tc.name, tc.data)
		if err != nil || got != tc.want {
			t.Fatalf("validateArtifactMimeType(%q) = %q, %v; want %q", tc.name, got, err, tc.want)
		}
	}
	if _, err := validateArtifactMimeType("bad.png", []byte("notpng")); err == nil {
		t.Fatalf("expected content mismatch for bad.png")
	}
}

func TestSessionFileServiceFlows(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	sessFound := true
	fileFound := true
	existingMatch := true
	fileName := "a.txt"
	fileMime := "text/plain"
	extStatus := "none"
	extErr := "parse_boom"
	sha := common.SHA256HexString("hello")

	fsOnce.Do(func() { sql.Register("file_svc_mock_pg", &fsDrv{}) })
	fsMu.Lock()
	fsHs[t.Name()] = &fsH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, `from "sessions"`):
				if !sessFound {
					return &fsRows{cols: []string{"id"}}, nil
				}
				return &fsRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			case strings.Contains(ql, "count(*)"):
				return &fsRows{cols: []string{"count"}, data: [][]driver.Value{{int64(1)}}}, nil
			case strings.Contains(ql, "idempotency_key") || strings.Contains(ql, "source_call_id"):
				if !existingMatch {
					return &fsRows{cols: []string{"id"}}, nil
				}
				return &fsRows{
					cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "created_at"},
					data: [][]driver.Value{{"f1", "s1", "u1", "upload", "a.txt", "text/plain", int64(5), sha, "session-files/ab/f1", "none", now}},
				}, nil
			default:
				if !fileFound {
					return &fsRows{cols: []string{"id"}}, nil
				}
				return &fsRows{
					cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "extraction_error_code", "created_at"},
					data: [][]driver.Value{{"f1", "s1", "u1", "upload", fileName, fileMime, int64(5), sha, "session-files/ab/f1", extStatus, extErr, now}},
				}, nil
			}
		},
	}
	fsMu.Unlock()
	t.Cleanup(func() { fsMu.Lock(); delete(fsHs, t.Name()); fsMu.Unlock() })

	sqlDB, _ := sql.Open("file_svc_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), storage.NewObjectStorageService(config.StorageProperties{}))

	// Upload validation & idempotent replay & conflict
	if _, err := svc.Upload(context.Background(), "s1", "u1", "bad key", nil); err == nil {
		t.Fatalf("expected invalid idempotency key")
	}
	if _, err := svc.Upload(context.Background(), "s1", "u1", "ik-1", nil); err == nil {
		t.Fatalf("expected invalid file header")
	}
	fh := makeFileHeader(t, "a.txt", "hello")
	if res, err := svc.Upload(context.Background(), "s1", "u1", "ik-1", fh); err != nil || res.ID != "f1" {
		t.Fatalf("Upload idempotent replay failed: %+v %v", res, err)
	}
	fhDiff := makeFileHeader(t, "a.txt", "different")
	if _, err := svc.Upload(context.Background(), "s1", "u1", "ik-1", fhDiff); err == nil {
		t.Fatalf("expected idempotency conflict")
	}

	// SaveArtifact validation & idempotent replay & conflict
	if _, err := svc.SaveArtifact(context.Background(), "", "u1", "c1", 0, "a.txt", []byte("hi")); err == nil {
		t.Fatalf("expected invalid artifact")
	}
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "c1", 0, "a.txt", nil); err == nil {
		t.Fatalf("expected too large/nil content")
	}
	if res, err := svc.SaveArtifact(context.Background(), "s1", "u1", "c1", 0, "a.txt", []byte("hello")); err != nil || res.ID != "f1" {
		t.Fatalf("SaveArtifact idempotent failed: %+v %v", res, err)
	}
	if _, err := svc.SaveArtifact(context.Background(), "s2", "u1", "c1", 0, "a.txt", []byte("hello")); err == nil {
		t.Fatalf("expected artifact_origin_conflict")
	}

	// List & Get
	if _, err := svc.List("s1", "u1", "", 0); err == nil {
		t.Fatalf("expected invalid limit")
	}
	if list, err := svc.List("s1", "u1", "f1", 10); err != nil || len(list.Items) != 1 {
		t.Fatalf("List failed: %+v %v", list, err)
	}
	if got, err := svc.Get("s1", "u1", "f1"); err != nil || got.ID != "f1" {
		t.Fatalf("Get failed: %+v %v", got, err)
	}

	// OpenPreview unsupported mime
	if _, err := svc.OpenPreview(context.Background(), "s1", "u1", "f1"); err == nil {
		t.Fatalf("expected file_preview_unsupported for text/plain")
	}

	// ReadText error branches & EOF at offset == totalBytes
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", -1, 10); err == nil {
		t.Fatalf("expected range invalid")
	}
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 99, 10); err == nil {
		t.Fatalf("expected offset invalid")
	}
	if res, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 5, 10); err != nil || !res.EOF || res.HasMore {
		t.Fatalf("ReadText at EOF failed: %+v %v", res, err)
	}
	// PDF extraction failed & not ready
	fileName = "a.pdf"
	fileMime = "application/pdf"
	extStatus = "failed"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 10); err == nil {
		t.Fatalf("expected parse_boom")
	}
	extStatus = "pending"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 10); err == nil {
		t.Fatalf("expected file_not_text")
	}
	// Non-text binary
	fileName = "a.png"
	fileMime = "image/png"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 10); err == nil {
		t.Fatalf("expected file_not_text for png")
	}

	// Not found
	fileFound = false
	if _, err := svc.Get("s1", "u1", "f1"); err == nil {
		t.Fatalf("expected not found")
	}
	sessFound = false
	if _, err := svc.List("s1", "u1", "", 10); err == nil {
		t.Fatalf("expected session not found")
	}
}
