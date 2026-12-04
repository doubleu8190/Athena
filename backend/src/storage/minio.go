package storage

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"time"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"

	"athena-golang/src/config"
)

// Client 封装单桶按业务前缀隔离的对象存储操作（knowledge/、session-files/、skills/ 等）。
type Client struct {
	minio  *minio.Client
	bucket string
}

// NewClient 根据统一对象存储配置创建 MinIO/S3 客户端。
func NewClient(cfg *config.ObjectStorageConfig) (*Client, error) {
	if cfg == nil {
		return nil, fmt.Errorf("storage_config_invalid")
	}
	mc, err := minio.New(cfg.Endpoint, &minio.Options{
		Creds:  credentials.NewStaticV4(cfg.AccessKey, cfg.SecretKey, ""),
		Secure: cfg.Secure,
	})
	if err != nil {
		return nil, fmt.Errorf("init minio client: %w", err)
	}
	return &Client{
		minio:  mc,
		bucket: cfg.Bucket,
	}, nil
}

// Bucket 返回当前配置的存储桶名称。
func (c *Client) Bucket() string {
	return c.bucket
}

// EnsureBucket 确保目标存储桶存在（仅在开发/测试初始化时按需调用）。
func (c *Client) EnsureBucket(ctx context.Context) error {
	exists, err := c.minio.BucketExists(ctx, c.bucket)
	if err != nil {
		return err
	}
	if !exists {
		return c.minio.MakeBucket(ctx, c.bucket, minio.MakeBucketOptions{})
	}
	return nil
}

// PutBytes 上传字节切片至指定对象键。
func (c *Client) PutBytes(ctx context.Context, objectKey string, data []byte, contentType string) error {
	if contentType == "" {
		contentType = "application/octet-stream"
	}
	_, err := c.minio.PutObject(
		ctx,
		c.bucket,
		objectKey,
		bytes.NewReader(data),
		int64(len(data)),
		minio.PutObjectOptions{ContentType: contentType},
	)
	return err
}

// GetObject 打开对象读取流，调用方负责 Close。
func (c *Client) GetObject(ctx context.Context, objectKey string) (io.ReadCloser, minio.ObjectInfo, error) {
	obj, err := c.minio.GetObject(ctx, c.bucket, objectKey, minio.GetObjectOptions{})
	if err != nil {
		return nil, minio.ObjectInfo{}, err
	}
	info, err := obj.Stat()
	if err != nil {
		_ = obj.Close()
		return nil, minio.ObjectInfo{}, err
	}
	return obj, info, nil
}

// DeleteObject 删除指定对象键。
func (c *Client) DeleteObject(ctx context.Context, objectKey string) error {
	return c.minio.RemoveObject(ctx, c.bucket, objectKey, minio.RemoveObjectOptions{})
}

// StoredObjectMeta 列举对象时返回的最小元数据。
type StoredObjectMeta struct {
	Key          string
	LastModified time.Time
}

// ListObjects 按前缀列举对象元数据（用于离线孤儿文件回收）。
func (c *Client) ListObjects(ctx context.Context, prefix string) ([]StoredObjectMeta, error) {
	ch := c.minio.ListObjects(ctx, c.bucket, minio.ListObjectsOptions{
		Prefix:    prefix,
		Recursive: true,
	})
	var out []StoredObjectMeta
	for obj := range ch {
		if obj.Err != nil {
			return nil, obj.Err
		}
		out = append(out, StoredObjectMeta{
			Key:          obj.Key,
			LastModified: obj.LastModified,
		})
	}
	return out, nil
}
