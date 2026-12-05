package storage

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"

	"athena-golang/src/config"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

type st403FinalRT struct{}

func (st403FinalRT) RoundTrip(*http.Request) (*http.Response, error) {
	return &http.Response{
		StatusCode: 403,
		Header:     http.Header{},
		Body:       io.NopCloser(strings.NewReader(`<Error><Code>AccessDenied</Code></Error>`)),
	}, nil
}

func TestObjectStorageFinal403Paths(t *testing.T) {
	ctx := context.Background()
	tok := strings.Repeat("x", 8)
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(tok, tok, ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    st403FinalRT{},
	})
	if err != nil {
		t.Fatal(err)
	}
	svc := NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	svc.client = mc
	svc.verifiedBucket = "test-bucket"

	if err := svc.PutBytes(ctx, "skills/a.txt", []byte("hi"), "text/plain"); err == nil {
		t.Fatal("expected PutBytes 403 err")
	}
	if err := svc.PutStream(ctx, "skills/a.txt", strings.NewReader("hi"), 2, "text/plain"); err == nil {
		t.Fatal("expected PutStream 403 err")
	}
	if rc, err := svc.GetStream(ctx, "skills/a.txt"); err == nil && rc != nil {
		_, _ = io.ReadAll(rc)
		_ = rc.Close()
	}
	if _, err := svc.GetRange(ctx, "skills/a.txt", 0, 5); err == nil {
		t.Fatal("expected GetRange 403 err")
	}
	if _, err := svc.GetBytes(ctx, "skills/a.txt", 10); err == nil {
		t.Fatal("expected GetBytes 403 err")
	}
	if _, err := svc.Stat(ctx, "skills/a.txt"); err == nil {
		t.Fatal("expected Stat 403 err")
	}
	if err := svc.Delete(ctx, "skills/a.txt"); err == nil {
		t.Fatal("expected Delete 403 err")
	}
	if _, err := svc.List(ctx, "skills/", "", 10); err == nil {
		t.Fatal("expected List 403 err")
	}
}
