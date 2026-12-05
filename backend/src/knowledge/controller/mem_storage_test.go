package controller

import (
	"bytes"
	"io"
	"net/http"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"unsafe"

	"athena-golang/src/config"
	"athena-golang/src/storage"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

type memS3RT struct {
	mu      sync.Mutex
	objects map[string][]byte
	types   map[string]string
}

func (m *memS3RT) RoundTrip(req *http.Request) (*http.Response, error) {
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
		hdr.Set("Content-Length", strconv.Itoa(len(data)))
		hdr.Set("Content-Type", m.types[key])
		return &http.Response{StatusCode: 200, Header: hdr, ContentLength: int64(len(data)), Body: io.NopCloser(bytes.NewReader(data))}, nil
	case http.MethodDelete:
		delete(m.objects, key)
		return &http.Response{StatusCode: 204, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	default:
		return &http.Response{StatusCode: 405, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
}

func newTestMemStorage(t *testing.T) *storage.ObjectStorageService {
	t.Helper()
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    &memS3RT{objects: map[string][]byte{}, types: map[string]string{}},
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
