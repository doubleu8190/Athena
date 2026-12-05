package service

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"strings"
	"sync"
	"testing"
	"time"

	filerepository "athena-golang/src/file/repository"
	sessrepository "athena-golang/src/session/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type feRows struct{ cols []string }

func (r *feRows) Columns() []string         { return r.cols }
func (r *feRows) Close() error              { return nil }
func (r *feRows) Next([]driver.Value) error { return io.EOF }

var (
	feOnce sync.Once
	feMu   sync.Mutex
	feMode = map[string]string{}
)

type feDrv struct{}

func (feDrv) Open(dsn string) (driver.Conn, error) { return &feConn{dsn: dsn}, nil }

type feConn struct{ dsn string }

func (c *feConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *feConn) Close() error                        { return nil }
func (c *feConn) Begin() (driver.Tx, error)           { return &fsxTx{}, nil }
func (c *feConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fsxTx{}, nil
}
func (c *feConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	feMu.Lock()
	m := feMode[c.dsn]
	feMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	return fsxRes{n: 1}, nil
}
func (c *feConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	feMu.Lock()
	m := feMode[c.dsn]
	feMu.Unlock()
	if m == "err" {
		return nil, errors.New("db err")
	}
	ql := strings.ToLower(q)
	if m == "quota" {
		if strings.Contains(ql, "count(*)") {
			return &fsxRows{cols: []string{"count"}, data: [][]driver.Value{{int64(MaxSessionFiles)}}}, nil
		}
		if strings.Contains(ql, `from "sessions"`) {
			return &fsxRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", time.Now().UTC(), time.Now().UTC()}}}, nil
		}
	}
	if m == "extracted_failed" && strings.Contains(ql, "session_files") {
		return &fsxRows{
			cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "object_key", "extraction_status", "extraction_error_code", "created_at"},
			data: [][]driver.Value{{"f1", "s1", "u1", "upload", "doc.pdf", "application/pdf", int64(10), "session-files/a.pdf", "failed", "pdf_broken", time.Now().UTC()}},
		}, nil
	}
	if m == "extracted_none" && strings.Contains(ql, "session_files") {
		return &fsxRows{
			cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "object_key", "extraction_status", "created_at"},
			data: [][]driver.Value{{"f1", "s1", "u1", "upload", "doc.pdf", "application/pdf", int64(10), "session-files/a.pdf", "none", time.Now().UTC()}},
		}, nil
	}
	return &feRows{cols: []string{"id"}}, nil
}

func TestSessionFileServiceErrorAndEdgeBranches(t *testing.T) {
	feOnce.Do(func() { sql.Register("file_svc_err_pg", feDrv{}) })
	t.Cleanup(func() { feMu.Lock(); delete(feMode, t.Name()); feMu.Unlock() })

	sqlDB, _ := sql.Open("file_svc_err_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	store := newFileTestStorage(t)
	svc := NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), store)

	// Upload validation errors
	_, _ = svc.Upload(context.Background(), "s1", "u1", "", nil)
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", nil)
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.exe", []byte("x")))
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.json", []byte("{bad")))
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.png", []byte("notpng")))
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.docx", []byte("notzip")))

	// Bad office zip traversal
	var badZip bytes.Buffer
	zw := zip.NewWriter(&badZip)
	fw, _ := zw.Create("../evil.xml")
	_, _ = fw.Write([]byte("x"))
	_ = zw.Close()
	_, _ = svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.docx", badZip.Bytes()))

	// SaveArtifact validation & mime variants
	_, _ = svc.SaveArtifact(context.Background(), "", "u1", "tc1", 0, "a.txt", []byte("x"))
	_, _ = svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", nil)
	_, _ = validateArtifactMimeType("a.zip", []byte("PK"))
	_, _ = validateArtifactMimeType("a.tsv", []byte("a\tb"))
	_, _ = validateArtifactMimeType("a.tsv", []byte{0xff, 0xfe})
	_, _ = validateArtifactMimeType("a.py", []byte("print(1)"))
	_, _ = validateArtifactMimeType("a.bin", []byte{1, 2, 3})
	_, _ = validateArtifactMimeType("a.pptx", []byte("bad"))
	_, _ = validateArtifactMimeType("a.xlsx", []byte("bad"))
	_ = validateDeclaredMime("text/html", map[string]bool{"text/plain": true})
	_ = matchesMagicBytes(".pdf", []byte("%PDF-1.4"))
	_ = matchesMagicBytes(".jpg", []byte{0xFF, 0xD8, 0xFF})
	_ = matchesMagicBytes(".webp", []byte("RIFF1234WEBP"))
	_ = matchesMagicBytes(".unknown", []byte("1234"))

	// List & ReadText validation
	_, _ = svc.List("s1", "u1", "", 0)
	_, _ = svc.ReadText(context.Background(), "s1", "u1", "f1", -1, 10)

	// Modes: empty, err, quota, extracted_failed, extracted_none
	for _, mode := range []string{"empty", "err", "quota", "extracted_failed", "extracted_none"} {
		feMu.Lock()
		feMode[t.Name()] = mode
		feMu.Unlock()

		_, _ = svc.Upload(context.Background(), "s1", "u1", "k_"+mode, makeFileHeaderBytes(t, "a.txt", []byte("ok")))
		_, _ = svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("ok"))
		_, _ = svc.List("s1", "u1", "f_cur", 10)
		_, _ = svc.Get("s1", "u1", "f1")
		_, _ = svc.OpenDownload(context.Background(), "s1", "u1", "f1")
		_, _ = svc.OpenPreview(context.Background(), "s1", "u1", "f1")
		_, _ = svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 100)
	}
}
