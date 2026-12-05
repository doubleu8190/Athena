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

type errS3RT struct{}

func (errS3RT) RoundTrip(*http.Request) (*http.Response, error) {
	return &http.Response{
		StatusCode: 403,
		Header:     http.Header{"Content-Type": []string{"application/xml"}},
		Body:       io.NopCloser(strings.NewReader(`<Error><Code>AccessDenied</Code><Message>denied</Message></Error>`)),
	}, nil
}

func TestObjectStorageServiceErrorBranches(t *testing.T) {
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    errS3RT{},
	})
	if err != nil {
		t.Fatal(err)
	}
	svc := NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	svc.client = mc
	svc.verifiedBucket = "test-bucket"

	ctx := context.Background()
	key := "knowledge/test/err.txt"
	if err := svc.PutBytes(ctx, key, []byte("x"), "text/plain"); err == nil {
		t.Fatal("expected PutBytes error")
	}
	if _, err := svc.GetBytes(ctx, key, 100); err == nil {
		t.Fatal("expected GetBytes error")
	}
	if _, err := svc.GetRange(ctx, key, 0, 10); err == nil {
		t.Fatal("expected GetRange error")
	}
	if _, err := svc.Stat(ctx, key); err == nil {
		t.Fatal("expected Stat error")
	}
	if err := svc.Delete(ctx, key); err == nil {
		t.Fatal("expected Delete error")
	}
	if _, err := svc.List(ctx, "knowledge/", "", 10); err == nil {
		t.Fatal("expected List error")
	}

	// Unconfigured / invalid inputs
	unconf := NewObjectStorageService(config.StorageProperties{})
	if err := unconf.PutBytes(ctx, key, nil, ""); err == nil {
		t.Fatal("expected nil content error")
	}
	if err := unconf.PutStream(ctx, key, strings.NewReader(""), -1, ""); err == nil {
		t.Fatal("expected negative size error")
	}
	if _, err := unconf.GetRange(ctx, key, -1, 10); err == nil {
		t.Fatal("expected range invalid")
	}
	if _, err := unconf.GetBytes(ctx, key, 0); err == nil {
		t.Fatal("expected read limit invalid")
	}
	if _, err := unconf.List(ctx, "invalid/", "", 10); err == nil {
		t.Fatal("expected prefix invalid")
	}
	if _, err := unconf.List(ctx, "knowledge/", "", 0); err == nil {
		t.Fatal("expected list limit invalid")
	}
}
