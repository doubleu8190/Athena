package service

import (
	"archive/zip"
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"image"
	"image/png"
	"io"
	"mime/multipart"
	"net/http"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	"athena-golang/src/config"
	filerepository "athena-golang/src/file/repository"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type fsMemRT struct {
	mu      sync.Mutex
	objects map[string][]byte
	types   map[string]string
}

func (m *fsMemRT) RoundTrip(req *http.Request) (*http.Response, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	trimmed := strings.TrimPrefix(req.URL.Path, "/")
	_, key, hasKey := strings.Cut(trimmed, "/")
	hdr := make(http.Header)
	hdr.Set("ETag", `"deadbeef"`)
	hdr.Set("Last-Modified", "Mon, 01 Jan 2026 00:00:00 GMT")
	switch req.Method {
	case http.MethodHead:
		if !hasKey || key == "" {
			return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
		}
		data, ok := m.objects[key]
		if !ok {
			return &http.Response{StatusCode: 404, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
		}
		hdr.Set("Content-Length", strconv.Itoa(len(data)))
		hdr.Set("Content-Type", m.types[key])
		return &http.Response{StatusCode: 200, Header: hdr, ContentLength: int64(len(data)), Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodPut:
		body, _ := io.ReadAll(req.Body)
		if req.Header.Get("X-Amz-Content-Sha256") == "STREAMING-AWS4-HMAC-SHA256-PAYLOAD" {
			var out []byte
			for len(body) > 0 {
				idx := bytes.Index(body, []byte("\r\n"))
				if idx < 0 {
					break
				}
				n, err := strconv.ParseInt(strings.TrimSpace(strings.Split(string(body[:idx]), ";")[0]), 16, 64)
				body = body[idx+2:]
				if err != nil || n == 0 || int(n) > len(body) {
					break
				}
				out = append(out, body[:n]...)
				body = body[n:]
				if bytes.HasPrefix(body, []byte("\r\n")) {
					body = body[2:]
				}
			}
			body = out
		}
		m.objects[key] = body
		m.types[key] = req.Header.Get("Content-Type")
		return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodGet:
		data, ok := m.objects[key]
		if !ok {
			return &http.Response{StatusCode: 404, Header: hdr, Body: io.NopCloser(strings.NewReader(`<Error><Code>NoSuchKey</Code></Error>`))}, nil
		}
		out := data
		status := 200
		if rng := req.Header.Get("Range"); strings.HasPrefix(rng, "bytes=") {
			parts := strings.Split(strings.TrimPrefix(rng, "bytes="), "-")
			if len(parts) == 2 {
				s, _ := strconv.Atoi(parts[0])
				e, _ := strconv.Atoi(parts[1])
				if s >= 0 && s < len(data) {
					if e >= len(data) {
						e = len(data) - 1
					}
					out = data[s : e+1]
					status = 206
					hdr.Set("Content-Range", "bytes "+strconv.Itoa(s)+"-"+strconv.Itoa(e)+"/"+strconv.Itoa(len(data)))
				}
			}
		}
		hdr.Set("Content-Length", strconv.Itoa(len(out)))
		hdr.Set("Content-Type", m.types[key])
		return &http.Response{StatusCode: status, Header: hdr, ContentLength: int64(len(out)), Body: io.NopCloser(bytes.NewReader(out))}, nil
	case http.MethodDelete:
		delete(m.objects, key)
		return &http.Response{StatusCode: 204, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	default:
		return &http.Response{StatusCode: 405, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
}

func newFileTestStorage(t *testing.T) *storage.ObjectStorageService {
	t.Helper()
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    &fsMemRT{objects: map[string][]byte{}, types: map[string]string{}},
	})
	if err != nil {
		t.Fatal(err)
	}
	svc := storage.NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	v := reflect.ValueOf(svc).Elem()
	fc := v.FieldByName("client")
	reflect.NewAt(fc.Type(), unsafe.Pointer(fc.UnsafeAddr())).Elem().Set(reflect.ValueOf(mc))
	fb := v.FieldByName("verifiedBucket")
	reflect.NewAt(fb.Type(), unsafe.Pointer(fb.UnsafeAddr())).Elem().SetString("test-bucket")
	return svc
}

func makeFileHeaderBytes(t *testing.T, filename string, content []byte) *multipart.FileHeader {
	t.Helper()
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)
	fw, err := mw.CreateFormFile("file", filename)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = fw.Write(content)
	_ = mw.Close()
	form, err := multipart.NewReader(&buf, mw.Boundary()).ReadForm(10 << 20)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = form.RemoveAll() })
	return form.File["file"][0]
}

type fsxRes struct{ n int64 }

func (r fsxRes) LastInsertId() (int64, error) { return 0, nil }
func (r fsxRes) RowsAffected() (int64, error) { return r.n, nil }

type fsxRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *fsxRows) Columns() []string { return r.cols }
func (r *fsxRows) Close() error      { return nil }
func (r *fsxRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

type fsxH struct {
	queryFn func(string, []driver.NamedValue) (driver.Rows, error)
}

var (
	fsxOnce sync.Once
	fsxMu   sync.Mutex
	fsxHs   = map[string]*fsxH{}
)

type fsxDrv struct{}

func (d *fsxDrv) Open(dsn string) (driver.Conn, error) {
	fsxMu.Lock()
	h := fsxHs[dsn]
	fsxMu.Unlock()
	return &fsxConn{h: h}, nil
}

type fsxConn struct{ h *fsxH }

func (c *fsxConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *fsxConn) Close() error                        { return nil }
func (c *fsxConn) Begin() (driver.Tx, error)           { return &fsxTx{}, nil }
func (c *fsxConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fsxTx{}, nil
}
func (c *fsxConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return fsxRes{n: 1}, nil
}
func (c *fsxConn) QueryContext(_ context.Context, q string, a []driver.NamedValue) (driver.Rows, error) {
	if c.h != nil && c.h.queryFn != nil {
		return c.h.queryFn(q, a)
	}
	return &fsxRows{}, nil
}

type fsxTx struct{}

func (t *fsxTx) Commit() error   { return nil }
func (t *fsxTx) Rollback() error { return nil }

func TestSessionFileServiceWithStorage(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	store := newFileTestStorage(t)
	_ = store.PutBytes(context.Background(), "session-files/s1/f1.txt", []byte("你好世界 Hello World"), "text/plain")
	var pngBuf bytes.Buffer
	_ = png.Encode(&pngBuf, image.NewRGBA(image.Rect(0, 0, 2, 2)))
	_ = store.PutBytes(context.Background(), "session-files/s1/img.png", pngBuf.Bytes(), "image/png")

	curObjKey := "session-files/s1/f1.txt"
	curMime := "text/plain"
	curSize := int64(len("你好世界 Hello World"))
	curFileFound := false

	fsxOnce.Do(func() { sql.Register("file_svc_extra_mock_pg", &fsxDrv{}) })
	fsxMu.Lock()
	fsxHs[t.Name()] = &fsxH{
		queryFn: func(q string, _ []driver.NamedValue) (driver.Rows, error) {
			ql := strings.ToLower(q)
			switch {
			case strings.Contains(ql, "count(*)"):
				return &fsxRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
			case strings.Contains(ql, `from "sessions"`):
				return &fsxRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
			case strings.Contains(ql, "session_files"):
				if !curFileFound {
					return &fsxRows{cols: []string{"id"}}, nil
				}
				return &fsxRows{
					cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "sha256", "object_key", "extraction_status", "created_at"},
					data: [][]driver.Value{{"f1", "s1", "u1", "upload", "a.txt", curMime, curSize, "abc", curObjKey, "none", now}},
				}, nil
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

	// Upload text file
	resTxt, err := svc.Upload(context.Background(), "s1", "u1", "idem-txt-1", makeFileHeaderBytes(t, "notes.txt", []byte("hello text")))
	if err != nil || resTxt.Filename != "notes.txt" {
		t.Fatalf("Upload txt failed: %+v %v", resTxt, err)
	}

	// Upload PNG image
	resImg, err := svc.Upload(context.Background(), "s1", "u1", "idem-png-1", makeFileHeaderBytes(t, "pic.png", pngBuf.Bytes()))
	if err != nil || resImg.MimeType != "image/png" {
		t.Fatalf("Upload png failed: %+v %v", resImg, err)
	}

	// Upload DOCX zip
	var docxBuf bytes.Buffer
	zw := zip.NewWriter(&docxBuf)
	fw, _ := zw.Create("word/document.xml")
	_, _ = fw.Write([]byte(`<w:document/>`))
	_ = zw.Close()
	resDocx, err := svc.Upload(context.Background(), "s1", "u1", "idem-docx-1", makeFileHeaderBytes(t, "doc.docx", docxBuf.Bytes()))
	if err != nil || !strings.Contains(resDocx.MimeType, "wordprocessingml") {
		t.Fatalf("Upload docx failed: %+v %v", resDocx, err)
	}

	// SaveArtifact (text & binary)
	art1, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "report.csv", []byte("a,b\n1,2\n"))
	if err != nil || art1.Source != "artifact" {
		t.Fatalf("SaveArtifact csv failed: %+v %v", art1, err)
	}
	art2, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 1, "chart.png", pngBuf.Bytes())
	if err != nil || art2.MimeType != "image/png" {
		t.Fatalf("SaveArtifact png failed: %+v %v", art2, err)
	}

	// OpenDownload & ReadText & OpenPreview
	curFileFound = true
	dl, err := svc.OpenDownload(context.Background(), "s1", "u1", "f1")
	if err != nil || dl == nil {
		t.Fatalf("OpenDownload failed: %v", err)
	}
	got, _ := io.ReadAll(dl.Stream)
	_ = dl.Stream.Close()
	if string(got) != "你好世界 Hello World" {
		t.Fatalf("OpenDownload content: %q", string(got))
	}

	rd, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 7)
	if err != nil || rd.Content == "" {
		t.Fatalf("ReadText failed: %+v %v", rd, err)
	}
	// Invalid continuation byte offset -> file_offset_invalid
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 1, 7); err == nil {
		t.Fatal("expected file_offset_invalid for mid-rune offset")
	}

	curObjKey = "session-files/s1/img.png"
	curMime = "image/png"
	curSize = int64(pngBuf.Len())
	pv, err := svc.OpenPreview(context.Background(), "s1", "u1", "f1")
	if err != nil || pv == nil {
		t.Fatalf("OpenPreview failed: %v", err)
	}
	_ = pv.Stream.Close()
}
