package service

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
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

type fsErr403RT struct{}

func (fsErr403RT) RoundTrip(*http.Request) (*http.Response, error) {
	return &http.Response{
		StatusCode: 403,
		Header:     http.Header{},
		Body:       io.NopCloser(strings.NewReader(`<Error><Code>AccessDenied</Code></Error>`)),
	}, nil
}

func newFailingStorageForFileTest(t *testing.T) *storage.ObjectStorageService {
	t.Helper()
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    fsErr403RT{},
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

var (
	fsErrOnce sync.Once
	fsErrMu   sync.Mutex
	fsErrHs   = map[string]func(bool, string) (driver.Rows, error){}
)

type fsErrDrv struct{}

func (d *fsErrDrv) Open(dsn string) (driver.Conn, error) {
	fsErrMu.Lock()
	fn := fsErrHs[dsn]
	fsErrMu.Unlock()
	return &fsErrConn{fn: fn}, nil
}

type fsErrConn struct {
	fn func(isExec bool, q string) (driver.Rows, error)
}

func (c *fsErrConn) Prepare(string) (driver.Stmt, error) { return nil, errors.New("unsupported") }
func (c *fsErrConn) Close() error                        { return nil }
func (c *fsErrConn) Begin() (driver.Tx, error)           { return &fsxTx{}, nil }
func (c *fsErrConn) BeginTx(context.Context, driver.TxOptions) (driver.Tx, error) {
	return &fsxTx{}, nil
}
func (c *fsErrConn) ExecContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Result, error) {
	if c.fn != nil {
		if _, err := c.fn(true, q); err != nil {
			return nil, err
		}
	}
	return fsxRes{n: 1}, nil
}
func (c *fsErrConn) QueryContext(_ context.Context, q string, _ []driver.NamedValue) (driver.Rows, error) {
	if c.fn != nil {
		return c.fn(false, q)
	}
	return &fsxRows{}, nil
}

func TestSessionFileServiceDBAndStorageErrors(t *testing.T) {
	fsErrOnce.Do(func() { sql.Register("file_svc_err2_pg", &fsErrDrv{}) })
	dbErr := errors.New("db boom")
	mode := "err"

	fsErrMu.Lock()
	fsErrHs[t.Name()] = func(isExec bool, q string) (driver.Rows, error) {
		if mode == "err" {
			return nil, dbErr
		}
		ql := strings.ToLower(q)
		if strings.Contains(ql, `from "sessions"`) {
			return &fsxRows{cols: []string{"id", "owner_id"}, data: [][]driver.Value{{"s1", "u1"}}}, nil
		}
		return &fsxRows{cols: []string{"id"}}, nil
	}
	fsErrMu.Unlock()
	t.Cleanup(func() { fsErrMu.Lock(); delete(fsErrHs, t.Name()); fsErrMu.Unlock() })

	sqlDB, _ := sql.Open("file_svc_err2_pg", t.Name())
	defer sqlDB.Close()
	db, _ := gorm.Open(postgres.New(postgres.Config{Conn: sqlDB, PreferSimpleProtocol: true}), &gorm.Config{
		Logger: logger.Discard, SkipDefaultTransaction: true,
	})
	svc := NewSessionFileService(db, filerepository.NewSessionFileRepository(db), sessrepository.NewSessionRepository(db), newFailingStorageForFileTest(t))

	// Invalid filename & unsupported file type
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "..", []byte("x"))); err == nil {
		t.Fatal("expected file_name_invalid")
	}
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", makeFileHeaderBytes(t, "bad.exe", []byte("MZ"))); err == nil {
		t.Fatal("expected file_type_unsupported")
	}

	// DB errors
	fh := makeFileHeaderBytes(t, "a.txt", []byte("hi"))
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", fh); err == nil {
		t.Fatal("expected db err on Upload")
	}
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("hi")); err == nil {
		t.Fatal("expected db err on SaveArtifact")
	}
	if _, err := svc.List("s1", "u1", "", 10); err == nil {
		t.Fatal("expected db err on List")
	}
	if _, err := svc.Get("s1", "u1", "f1"); err == nil {
		t.Fatal("expected db err on Get")
	}
	if _, err := svc.OpenDownload(context.Background(), "s1", "u1", "f1"); err == nil {
		t.Fatal("expected db err on OpenDownload")
	}
	if _, err := svc.OpenPreview(context.Background(), "s1", "u1", "f1"); err == nil {
		t.Fatal("expected db err on OpenPreview")
	}
	if _, err := svc.ReadText(context.Background(), "s1", "u1", "f1", 0, 10); err == nil {
		t.Fatal("expected db err on ReadText")
	}

	// Storage 403 error on Upload & SaveArtifact
	mode = "ok"
	if _, err := svc.Upload(context.Background(), "s1", "u1", "k1", fh); err == nil {
		t.Fatal("expected storage err on Upload")
	}
	if _, err := svc.SaveArtifact(context.Background(), "s1", "u1", "tc1", 0, "a.txt", []byte("hi")); err == nil {
		t.Fatal("expected storage err on SaveArtifact")
	}
}
