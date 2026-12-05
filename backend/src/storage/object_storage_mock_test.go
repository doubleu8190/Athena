package storage

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"testing"

	"athena-golang/src/config"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

type memS3Transport struct {
	mu      sync.Mutex
	objects map[string][]byte
	types   map[string]string
}

func newMemS3Transport() *memS3Transport {
	return &memS3Transport{objects: map[string][]byte{}, types: map[string]string{}}
}

func (m *memS3Transport) RoundTrip(req *http.Request) (*http.Response, error) {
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
				sizeHex := strings.Split(string(body[:idx]), ";")[0]
				n, err := strconv.ParseInt(strings.TrimSpace(sizeHex), 16, 64)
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
		ct := req.Header.Get("Content-Type")
		if ct == "" {
			ct = "application/octet-stream"
		}
		m.types[key] = ct
		return &http.Response{StatusCode: 200, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	case http.MethodGet:
		if !hasKey || key == "" {
			prefix := req.URL.Query().Get("prefix")
			var sb strings.Builder
			sb.WriteString(`<?xml version="1.0" encoding="UTF-8"?><ListBucketResult><Name>test-bucket</Name><IsTruncated>false</IsTruncated>`)
			for k, v := range m.objects {
				if strings.HasPrefix(k, prefix) {
					sb.WriteString(fmt.Sprintf(`<Contents><Key>%s</Key><LastModified>2026-01-01T00:00:00.000Z</LastModified><ETag>"abc"</ETag><Size>%d</Size></Contents>`, k, len(v)))
				}
			}
			sb.WriteString(`</ListBucketResult>`)
			xmlStr := sb.String()
			hdr.Set("Content-Type", "application/xml")
			return &http.Response{StatusCode: 200, Header: hdr, ContentLength: int64(len(xmlStr)), Body: io.NopCloser(strings.NewReader(xmlStr))}, nil
		}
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
					hdr.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", s, e, len(data)))
				}
			}
		}
		hdr.Set("Content-Length", strconv.Itoa(len(out)))
		hdr.Set("Content-Type", m.types[key])
		return &http.Response{StatusCode: status, Header: hdr, ContentLength: int64(len(out)), Body: io.NopCloser(bytes.NewReader(out))}, nil
	case http.MethodDelete:
		delete(m.objects, key)
		delete(m.types, key)
		return &http.Response{StatusCode: 204, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	default:
		return &http.Response{StatusCode: 405, Header: hdr, Body: io.NopCloser(strings.NewReader(""))}, nil
	}
}

func TestObjectStorageServiceWithMockMinIO(t *testing.T) {
	rt := newMemS3Transport()
	mc, err := minio.New("mock.local:9000", &minio.Options{
		Creds:        credentials.NewStaticV4(strings.Repeat("a", 8), strings.Repeat("b", 8), ""),
		Secure:       false,
		Region:       "us-east-1",
		BucketLookup: minio.BucketLookupPath,
		Transport:    rt,
	})
	if err != nil {
		t.Fatal(err)
	}
	svc := NewObjectStorageService(config.StorageProperties{Bucket: "test-bucket"})
	svc.client = mc
	svc.verifiedBucket = "test-bucket"

	ctx := context.Background()
	key := "knowledge/test/a.txt"
	if err := svc.PutBytes(ctx, key, []byte("hello world"), ""); err != nil {
		t.Fatalf("PutBytes failed: %v", err)
	}
	got, err := svc.GetBytes(ctx, key, 100)
	if err != nil || string(got) != "hello world" {
		t.Fatalf("GetBytes failed: %q %v", string(got), err)
	}
	if _, err := svc.GetBytes(ctx, key, 3); err == nil {
		t.Fatal("expected object too large")
	}
	rng, err := svc.GetRange(ctx, key, 6, 5)
	if err != nil || string(rng) != "world" {
		t.Fatalf("GetRange failed: %q %v", string(rng), err)
	}
	rc, err := svc.GetStream(ctx, key)
	if err != nil {
		t.Fatalf("GetStream failed: %v", err)
	}
	streamBytes, _ := io.ReadAll(rc)
	_ = rc.Close()
	if string(streamBytes) != "hello world" {
		t.Fatalf("GetStream content: %q", string(streamBytes))
	}
	st, err := svc.Stat(ctx, key)
	if err != nil || st == nil || st.SizeBytes != 11 {
		t.Fatalf("Stat failed: %+v %v", st, err)
	}
	if stMiss, err := svc.Stat(ctx, "knowledge/missing.txt"); err != nil || stMiss != nil {
		t.Fatalf("Stat missing should return nil, nil: %+v %v", stMiss, err)
	}
	items, err := svc.List(ctx, "knowledge/", "", 10)
	if err != nil || len(items) != 1 || items[0].ObjectKey != key {
		t.Fatalf("List failed: %+v %v", items, err)
	}
	if err := svc.Delete(ctx, key); err != nil {
		t.Fatalf("Delete failed: %v", err)
	}
	if err := svc.Delete(ctx, key); err != nil {
		t.Fatalf("Delete missing should succeed: %v", err)
	}
}
