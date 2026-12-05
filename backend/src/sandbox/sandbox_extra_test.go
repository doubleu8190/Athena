package sandbox

import (
	"bytes"
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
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
	fileservice "athena-golang/src/file/service"
	sessrepository "athena-golang/src/session/repository"
	"athena-golang/src/storage"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

type sbMemRT struct {
	mu      sync.Mutex
	objects map[string][]byte
}

func (m *sbMemRT) RoundTrip(req *http.Request) (*http.Response, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	trimmed := strings.TrimPrefix(req.URL.Path, "/")
	_, key, _ := strings.Cut(trimmed, "/")
	hdr := make(http.Header)
	hdr.Set("ETag", `"deadbeef"`)
	hdr.Set("Last-Modified", "Mon, 01 Jan 2026 00:00:00 GMT")
	switch req.Method {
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
		return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodGet:
		data, ok := m.objects[key]
		if !ok {
			return &http.Response{StatusCode: 404, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
		}
		hdr.Set("Content-Length", strconv.Itoa(len(data)))
		return &http.Response{StatusCode: 200, Header: hdr, ContentLength: int64(len(data)), Body: io.NopCloser(bytes.NewReader(data))}, nil
	default:
		return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
}

type sbRes struct{ n int64 }

func (r sbRes) LastInsertId() (int64, error) { return 0, nil }
func (r sbRes) RowsAffected() (int64, error) { return r.n, nil }

type sbRows struct {
	cols []string
	data [][]driver.Value
	idx  int
}

func (r *sbRows) Columns() []string { return r.cols }
func (r *sbRows) Close() error      { return nil }
func (r *sbRows) Next(dest []driver.Value) error {
	if r.idx >= len(r.data) {
		return io.EOF
	}
	copy(dest, r.data[r.idx])
	r.idx++
	return nil
}

var (
	sbOnce sync.Once
	sbMu   sync.Mutex
	sbFns  = map[string]func(string) (driver.Rows, error){}
)

type sbDrv struct{}

func (sbDrv) Open(dsn string) (driver.Conn, error) {
	sbMu.Lock()
	fn := sbFns[dsn]
	sbMu.Unlock()
	return &sbConn{fn: fn}, nil
}

type sbConn struct{ fn func(string) (driver.Rows, error) }

func (c *sbConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("x") }
func (c *sbConn) Close() error                        { return nil }
func (c *sbConn) Begin() (driver.Tx, error)           { return &sbTx{}, nil }
func (c *sbConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &sbTx{}, nil
}
func (c *sbConn) ExecContext(context.Context, string, []driver.NamedValue) (driver.Result, error) {
	return sbRes{n: 1}, nil
}
func (c *sbConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(q)
	}
	return &sbRows{}, nil
}

type sbTx struct{}

func (sbTx) Commit() error   { return nil }
func (sbTx) Rollback() error { return nil }

func TestSandboxWorkspaceCollectAndPersist(t *testing.T) {
	now := time.Now().UTC().Truncate(time.Second)
	mc, _ := minio.New("mock.local:9000", &minio.Options{
		Creds: credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""), Secure: false,
		Region: "us-east-1", BucketLookup: minio.BucketLookupPath, Transport: &sbMemRT{objects: map[string][]byte{}},
	})
	store := storage.NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	v := reflect.ValueOf(store).Elem()
	fc := v.FieldByName("client")
	reflect.NewAt(fc.Type(), unsafe.Pointer(fc.UnsafeAddr())).Elem().Set(reflect.ValueOf(mc))
	fb := v.FieldByName("verifiedBucket")
	reflect.NewAt(fb.Type(), unsafe.Pointer(fb.UnsafeAddr())).Elem().SetString("test-bucket")
	_ = store.PutBytes(context.Background(), "session-files/in.txt", []byte("input-data"), "text/plain")

	sbOnce.Do(func() { sql.Register("sandbox_ws_mock_pg", sbDrv{}) })
	sbMu.Lock()
	sbFns[t.Name()] = func(q string) (driver.Rows, error) {
		ql := strings.ToLower(q)
		switch {
		case strings.Contains(ql, "count(*)"):
			return &sbRows{cols: []string{"count"}, data: [][]driver.Value{{int64(0)}}}, nil
		case strings.Contains(ql, `from "sessions"`):
			return &sbRows{cols: []string{"id", "owner_id", "created_at", "updated_at"}, data: [][]driver.Value{{"s1", "u1", now, now}}}, nil
		case strings.Contains(ql, "session_files"):
			if strings.Contains(ql, "source_call_id") {
				return &sbRows{cols: []string{"id"}}, nil
			}
			return &sbRows{
				cols: []string{"id", "session_id", "owner_id", "source", "filename", "mime_type", "size_bytes", "object_key", "extraction_status", "created_at"},
				data: [][]driver.Value{{"f1", "s1", "u1", "upload", "in.txt", "text/plain", int64(10), "session-files/in.txt", "none", now}},
			}, nil
		default:
			return &sbRows{}, nil
		}
	}
	sbMu.Unlock()
	t.Cleanup(func() { sbMu.Lock(); delete(sbFns, t.Name()); sbMu.Unlock() })

	sqlDB, _ := sql.Open("sandbox_ws_mock_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	fileSvc := fileservice.NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), store)
	ws := NewSandboxWorkspaceService(fileSvc, &config.AthenaProperties{})

	inputs, err := ws.CollectInputFiles(context.Background(), "s1", "u1", []string{"f1"})
	if err != nil || len(inputs) != 1 || string(inputs[0].Content) != "input-data" {
		t.Fatalf("CollectInputFiles failed: %+v %v", inputs, err)
	}
	arts, err := ws.PersistArtifacts(context.Background(), "s1", "u1", "tc1", []SandboxArtifactFile{{Filename: "out.txt", Content: []byte("result")}})
	if err != nil || len(arts) != 1 || arts[0]["filename"] != "out.txt" {
		t.Fatalf("PersistArtifacts failed: %+v %v", arts, err)
	}

	remote := NewRemoteHTTPSandboxClient(&config.AthenaProperties{Sandbox: config.SandboxProperties{Endpoint: "https://sbx.local", AuthToken: "tok"}})
	if !remote.IsRemote() {
		t.Fatal("expected IsRemote true")
	}
}
