package config

import (
	"context"
	"fmt"

	goredis "github.com/redis/go-redis/v9"
)

// NewRedisClient 根据 Redis URL 初始化客户端；当 url 为空时返回 (nil, nil) 表示未启用 Redis。
func NewRedisClient(ctx context.Context, rawURL string) (*goredis.Client, error) {
	if rawURL == "" {
		return nil, nil
	}
	opts, err := goredis.ParseURL(rawURL)
	if err != nil {
		return nil, fmt.Errorf("parse redis url: %w", err)
	}
	client := goredis.NewClient(opts)
	if err := client.Ping(ctx).Err(); err != nil {
		_ = client.Close()
		return nil, fmt.Errorf("ping redis: %w", err)
	}
	return client, nil
}
