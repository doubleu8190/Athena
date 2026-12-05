package service

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"strings"
	"testing"
	"time"

	filerepository "athena-golang/src/file/repository"
	sessrepository "athena-golang/src/session/repository"

	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func TestSessionFileServiceFinalBranches(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	store := newFileTestStorage(t)
	_ = store.PutBytes(context.Background(), "session-files/s1/bad.txt", []byte{0xff, 0xfe, 0xfd, 0xfc}, "text/plain")
	_ = store.PutBytes(context.Background(), "session-files/s1/ext.txt", []byte("extracted pdf text"), "text/plain")

	sessFound := true
	fileCount := int64(0)
	existingFile := false
	existingOwner := "u1"
	listMulti := false
	curFilename := "a.pdf"
	curExtStatus := "failed"
	curExtErr := "parse_boom"
	curExtKey := "session-files/s1/ext.txt"
	curExtBytes := int64(len("extracted pdf text"))
	curObjKey := "session-files/s1/bad.txt"
	curSize := int64(4)
	curMime := "application/pdf"

	fsxOnce.Do(func() { sql.Register("file_svc_extra_mock_pg", &fsxDrv{}) })
	fsxMu.Lock()
	fsxHs[t.Name()] = &fsxH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &fsxRows{cols: []string{"count"}, data: [][]driver.Value{{fileCount}}}, nil
			case strings.Contains(ql, "session_files"):
				if listMulti {
					return &fsxRows{
						cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "created_at"},
						data: [][]driver.Value{
							{"f1", "s1", "u1", "upload", "a.txt", "text/plain", int64(5), "h1", "k1", "none", now},
							{"f2", "s1", "u1", "upload", "b.txt", "text/plain", int64(5), "h2", "k2", "none", now.Add(time.Second)},
						},
					}, nil
				}
				if !existingFile {
					return &fsxRows{cols: []string{"id"}}, nil
				}
				return &fsxRows{
					cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "extraction_error_code", "extracted_text_key", "extracted_text_bytes", "created_at"},
					data: [][]driver.Value{{"f1", "s1", existingOwner, "upload", curFilename, curMime, curSize, "diffsha", curObjKey, curExtStatus, curExtErr, curExtKey, curExtBytes, now}},
				}, nil
			case strings.Contains(ql, `from "sessions"`):
				if !sessFound {
					return &fsxRows{cols: []string{"id"}}, nil
				}
				return &fsxRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			default:
				return &fsxRows{}, nil
			}
		},
	}
	fsxMu.Unlock()
	t.Cleanup(func() { fsxMu.Lock(); delete(fsxHs, t.Name()); fsxMu.Unlock() })

	sqlDB, _ := sql.Open("file_svc_extra_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), store)

	// Upload validation & error paths
	if _, err := svc.Upload(context.Background(), "s1", "u1", "bad key with space", nil); err == nil {
		t.Fatal("expected idempotency key invalid")
	}
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", nil); err == nil {
		t.Fatal("expected nil fh error")
	}
	fh := makeFileHeaderBytes(t, "a.txt", []byte("hi"))
	sessFound = false
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", fh); err == nil {
		t.Fatal("expected session_not_found")
	}
	sessFound = true
	existingFile = true
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", fh); err == nil {
		t.Fatal("expected idempotency_conflict")
	}
	existingFile = false
	fileCount = MaxSessionFiles
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", fh); err == nil {
		t.Fatal("expected session_file_quota_exceeded")
	}
	fileCount = 0

	// SaveArtifact validation, origin conflict, quota, and fallback artifact extensions
	if _, err := svc.SaveArtifact(context.Background(), "", "u1", "tc1", 0, "a.txt", []byte("x")); err == nil {
		t.Fatal("expected file_artifact_invalid")
	}
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", nil); err == nil {
		t.Fatal("expected document_file_too_large on nil")
	}
	existingFile = true
	existingOwner = "other"
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("x")); err == nil {
		t.Fatal("expected artifact_origin_conflict")
	}
	existingOwner = "u1"
	if got, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("x")); err != nil || got.ID != "f1" {
		t.Fatalf("expected idempotent artifact replay, got %+v %v", got, err)
	}
	existingFile = false
	fileCount = MaxSessionFiles
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("x")); err == nil {
		t.Fatal("expected quota exceeded on SaveArtifact")
	}
	fileCount = 0
	for _, tc := range []struct {
		name string
		data []byte
		mime string
	}{
		{"a.zip", []byte("PK\x03\x04"), "application/zip"},
		{"a.tsv", []byte("a\tb\n"), "text/tab-separated-values"},
		{"b.tsv", []byte{0xff, 0xfe}, "application/octet-stream"},
		{"script.py", []byte("print(1)\n"), "text/plain"},
		{"raw.bin", []byte{1, 2, 3}, "application/octet-stream"},
	} {
		got, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc_"+tc.name, 0, tc.name, tc.data)
		if err != nil || got.MimeType != tc.mime {
			t.Fatalf("SaveArtifact(%s) got %+v %v", tc.name, got, err)
		}
	}

	// List pagination & cursor errors
	if _, err := svc.List("s1", "u1", "", 0); err == nil {
		t.Fatal("expected page invalid")
	}
	if _, err := svc.List("s1", "u1", "missing_cursor", 10); err == nil {
		t.Fatal("expected cursor invalid")
	}
	listMulti = true
	if lr, err := svc.List("s1", "u1", "f1", 1); err != nil || lr.NextAfterFileID == nil {
		t.Fatalf("List with cursor+hasMore failed: %+v %v", lr, err)
	}
	listMulti = false

	// ReadText: invalid range, failed extraction, pending extraction, ready extraction, unsupported ext, bad UTF-8
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", -1, 10); err == nil {
		t.Fatal("expected range invalid")
	}
	existingFile = true
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 100); err == nil {
		t.Fatal("expected parse_boom on failed extraction")
	}
	curExtStatus = "pending"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 100); err == nil {
		t.Fatal("expected file_not_text on pending extraction")
	}
	curExtStatus = "ready"
	if rd, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 100); err != nil || rd.SourceKind != "extracted_document" {
		t.Fatalf("ReadText extracted failed: %+v %v", rd, err)
	}
	curFilename = "pic.png"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 100); err == nil {
		t.Fatal("expected file_not_text on png")
	}
	curFilename = "bad.txt"
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 100, 10); err == nil {
		t.Fatal("expected file_offset_invalid")
	}
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 10); err == nil {
		t.Fatal("expected file_content_not_text for invalid utf8")
	}
	// OpenPreview unsupported mime
	if _, err := svc.OpenPreview(context.Background(), "s1", "u1", "f1"); err == nil {
		t.Fatal("expected file_preview_unsupported")
	}

	// Helpers: checkOfficeZipFiles traversal/missing marker, matchesMagicBytes, validateDeclaredMime, validateTextBytes
	var zBuf bytes.Buffer
	zw := zip.NewWriter(&zBuf)
	fw, _ := zw.Create("../evil.xml")
	_, _ = fw.Write([]byte("x"))
	_ = zw.Close()
	if err := validateOfficeZipBytes(zBuf.Bytes(), "word/document.xml"); err == nil {
		t.Fatal("expected zip traversal error")
	}
	if err := validateTextBytes(".json", []byte("{bad")); err == nil {
		t.Fatal("expected json mismatch")
	}
	if err := validateDeclaredMime("image/png", map[string]bool{"text/plain": true}); err == nil {
		t.Fatal("expected mime mismatch")
	}
	if !matchesMagicBytes(".pdf", []byte("%PDF-1.7")) || !matchesMagicBytes(".jpg", []byte{0xFF, 0xD8, 0xFF}) || !matchesMagicBytes(".webp", []byte("RIFF1234WEBP")) || matchesMagicBytes(".exe", []byte("MZ")) {
		t.Fatal("matchesMagicBytes unexpected")
	}
}
