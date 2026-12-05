package storage

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"athena-golang/src/config"
	"athena-golang/src/web"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

// AllowedPrefixes 允许的对象键业务域前缀集合。
var AllowedPrefixes = []string{
	"session-files/",
	"session-files-extracted/",
	"session-artifacts/",
	"knowledge/",
	"skills/",
	"skill-logs/",
}

var (
	bucketPattern    = regexp.MustCompile(`^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$`)
	objectKeyPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9._/-]*$`)
)

type ObjectStat struct {
	SizeBytes   int64
	ContentType string
}

type ObjectItem struct {
	ObjectKey    string
	SizeBytes    int64
	LastModified *time.Time
}

// ObjectStorageService 统一单私有桶对象存储服务（基于 MinIO SDK 封装，通过对象键前缀实现业务域隔离）。
type ObjectStorageService struct {
	props          config.StorageProperties
	mu             sync.Mutex
	client         *minio.Client
	verifiedBucket string
}

func NewObjectStorageService(props config.StorageProperties) *ObjectStorageService {
	return &ObjectStorageService{props: props}
}

func (s *ObjectStorageService) PutBytes(ctx context.Context, key string, content []byte, contentType string) error {
	if err := ValidateKey(key); err != nil {
		return err
	}
	if content == nil {
		return web.ErrUnprocessable("file_storage_size_invalid")
	}
	return s.PutStream(ctx, key, bytes.NewReader(content), int64(len(content)), contentType)
}

func (s *ObjectStorageService) PutStream(ctx context.Context, key string, r io.Reader, size int64, contentType string) error {
	if err := ValidateKey(key); err != nil {
		return err
	}
	if size < 0 {
		return web.ErrUnprocessable("file_storage_size_invalid")
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return err
	}
	if strings.TrimSpace(contentType) == "" {
		contentType = "application/octet-stream"
	}
	_, err = client.PutObject(ctx, bucket, key, r, size, minio.PutObjectOptions{
		ContentType: contentType,
	})
	if err != nil {
		return storageUnavailable("putStream", err)
	}
	return nil
}

func (s *ObjectStorageService) GetStream(ctx context.Context, key string) (io.ReadCloser, error) {
	if err := ValidateKey(key); err != nil {
		return nil, err
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return nil, err
	}
	obj, err := client.GetObject(ctx, bucket, key, minio.GetObjectOptions{})
	if err != nil {
		return nil, storageUnavailable("getStream", err)
	}
	return obj, nil
}

func (s *ObjectStorageService) GetRange(ctx context.Context, key string, offset, length int64) ([]byte, error) {
	if err := ValidateKey(key); err != nil {
		return nil, err
	}
	if offset < 0 || length < 1 {
		return nil, web.ErrUnprocessable("file_storage_range_invalid")
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return nil, err
	}
	opts := minio.GetObjectOptions{}
	if err := opts.SetRange(offset, offset+length-1); err != nil {
		return nil, web.ErrUnprocessable("file_storage_range_invalid")
	}
	obj, err := client.GetObject(ctx, bucket, key, opts)
	if err != nil {
		return nil, storageUnavailable("getRange", err)
	}
	defer obj.Close()
	data, err := io.ReadAll(io.LimitReader(obj, length))
	if err != nil {
		return nil, storageUnavailable("getRange", err)
	}
	return data, nil
}

func (s *ObjectStorageService) GetBytes(ctx context.Context, key string, maximumBytes int64) ([]byte, error) {
	if err := ValidateKey(key); err != nil {
		return nil, err
	}
	if maximumBytes < 1 {
		return nil, errors.New("file_storage_read_limit_invalid")
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return nil, err
	}
	obj, err := client.GetObject(ctx, bucket, key, minio.GetObjectOptions{})
	if err != nil {
		return nil, storageUnavailable("getBytes", err)
	}
	defer obj.Close()
	data, err := io.ReadAll(io.LimitReader(obj, maximumBytes+1))
	if err != nil {
		return nil, storageUnavailable("getBytes", err)
	}
	if int64(len(data)) > maximumBytes {
		return nil, web.ErrUnprocessable("file_storage_object_too_large")
	}
	return data, nil
}

func (s *ObjectStorageService) Stat(ctx context.Context, key string) (*ObjectStat, error) {
	if err := ValidateKey(key); err != nil {
		return nil, err
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return nil, err
	}
	info, err := client.StatObject(ctx, bucket, key, minio.StatObjectOptions{})
	if err != nil {
		errResp := minio.ToErrorResponse(err)
		if errResp.Code == "NoSuchKey" || errResp.Code == "NoSuchObject" || errResp.StatusCode == http.StatusNotFound {
			return nil, nil
		}
		return nil, storageUnavailable("stat", err)
	}
	return &ObjectStat{
		SizeBytes:   info.Size,
		ContentType: info.ContentType,
	}, nil
}

func (s *ObjectStorageService) Delete(ctx context.Context, key string) error {
	if err := ValidateKey(key); err != nil {
		return err
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return err
	}
	err = client.RemoveObject(ctx, bucket, key, minio.RemoveObjectOptions{})
	if err != nil {
		errResp := minio.ToErrorResponse(err)
		if errResp.Code == "NoSuchKey" || errResp.Code == "NoSuchObject" || errResp.StatusCode == http.StatusNotFound {
			return nil
		}
		return storageUnavailable("delete", err)
	}
	return nil
}

func (s *ObjectStorageService) List(ctx context.Context, prefix, startAfter string, maxItems int) ([]ObjectItem, error) {
	if !hasAllowedPrefix(prefix) {
		return nil, errors.New("file_storage_prefix_invalid")
	}
	if maxItems < 1 || maxItems > 1000 {
		return nil, errors.New("file_storage_list_limit_invalid")
	}
	client, bucket, err := s.ensureReady(ctx)
	if err != nil {
		return nil, err
	}
	opts := minio.ListObjectsOptions{
		Prefix:     prefix,
		StartAfter: startAfter,
		Recursive:  true,
		MaxKeys:    maxItems,
	}
	items := make([]ObjectItem, 0, maxItems)
	for obj := range client.ListObjects(ctx, bucket, opts) {
		if obj.Err != nil {
			return nil, storageUnavailable("list", obj.Err)
		}
		var lm *time.Time
		if !obj.LastModified.IsZero() {
			t := obj.LastModified.UTC()
			lm = &t
		}
		items = append(items, ObjectItem{
			ObjectKey:    obj.Key,
			SizeBytes:    obj.Size,
			LastModified: lm,
		})
		if len(items) >= maxItems {
			break
		}
	}
	return items, nil
}

func ValidateKey(key string) error {
	if len(key) > 1023 || !objectKeyPattern.MatchString(key) || strings.Contains(key, "//") {
		return errors.New("file_storage_key_invalid")
	}
	for _, part := range strings.Split(key, "/") {
		if part == "" || part == "." || part == ".." {
			return errors.New("file_storage_key_invalid")
		}
	}
	if !hasAllowedPrefix(key) {
		return errors.New("file_storage_key_invalid")
	}
	return nil
}

func hasAllowedPrefix(s string) bool {
	for _, p := range AllowedPrefixes {
		if strings.HasPrefix(s, p) {
			return true
		}
	}
	return false
}

func (s *ObjectStorageService) ensureReady(ctx context.Context) (*minio.Client, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.client != nil && s.verifiedBucket != "" {
		return s.client, s.verifiedBucket, nil
	}
	endpoint := strings.TrimSpace(s.props.Endpoint)
	accessKey := strings.TrimSpace(s.props.AccessKey)
	secretKey := strings.TrimSpace(s.props.SecretKey)
	bucket := strings.TrimSpace(s.props.Bucket)
	if endpoint == "" || accessKey == "" || secretKey == "" || bucket == "" || !isValidBucket(bucket) {
		return nil, "", web.ErrServiceUnavailable("file_storage_unavailable")
	}
	secure := s.props.Secure
	if strings.HasPrefix(endpoint, "https://") {
		secure = true
		endpoint = strings.TrimPrefix(endpoint, "https://")
	} else if strings.HasPrefix(endpoint, "http://") {
		secure = false
		endpoint = strings.TrimPrefix(endpoint, "http://")
	}
	client, err := minio.New(endpoint, &minio.Options{
		Creds:  credentials.NewStaticV4(accessKey, secretKey, ""),
		Secure: secure,
	})
	if err != nil {
		return nil, "", storageUnavailable("ensureReady", err)
	}
	exists, err := client.BucketExists(ctx, bucket)
	if err != nil {
		return nil, "", storageUnavailable("ensureReady", err)
	}
	if !exists {
		log.Printf("file_storage_bucket_missing bucket=%s", bucket)
		return nil, "", web.ErrServiceUnavailable("file_storage_unavailable")
	}
	s.client = client
	s.verifiedBucket = bucket
	return s.client, s.verifiedBucket, nil
}

func isValidBucket(bucket string) bool {
	return bucketPattern.MatchString(bucket) && !strings.Contains(bucket, "..")
}

func storageUnavailable(op string, cause error) error {
	log.Printf("file_storage_operation_failed operation=%s err=%v", op, cause)
	return web.ErrServiceUnavailable("file_storage_unavailable")
}
