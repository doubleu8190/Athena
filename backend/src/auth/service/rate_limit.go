package auth

import (
	"context"
	"net/http"
	"sync"
	"time"

	goredis "github.com/redis/go-redis/v9"

	"athena-golang/src/common"
)

const (
	defaultRateLimitKeyPrefix = "athena:rl:"
	defaultRedisTimeout       = time.Second
)

// 复刻 Athena_v2 的原子 Lua 固定窗口限流脚本：
// 1. 避免 INCR 与 PEXPIRE 分两步执行时崩溃导致键永久封禁；
// 2. 达到上限后不继续递增，并对异常无 TTL 键自愈；
// 3. 返回 1 放行，0 拒绝。
var consumeLuaScript = goredis.NewScript(`
local limit = tonumber(ARGV[2])
local current = tonumber(redis.call('GET', KEYS[1]) or '0')
if current >= limit then
  if redis.call('PTTL', KEYS[1]) < 0 then
    redis.call('PEXPIRE', KEYS[1], ARGV[1])
  end
  return 0
end
current = redis.call('INCR', KEYS[1])
if current == 1 or redis.call('PTTL', KEYS[1]) < 0 then
  redis.call('PEXPIRE', KEYS[1], ARGV[1])
end
return 1
`)

// RateLimiter 认证入口限流接口。
type RateLimiter interface {
	Consume(ctx context.Context, key string) (bool, error)
	Reset(ctx context.Context, key string) error
}

type windowEntry struct {
	startedAt time.Time
	count     int
}

// MemoryFixedWindowRateLimiter 单进程内存固定窗口限流器（供单测与无 Redis 本地开发使用）。
type MemoryFixedWindowRateLimiter struct {
	limit   int
	window  time.Duration
	nowFn   func() time.Time
	mu      sync.Mutex
	windows map[string]*windowEntry
}

// NewMemoryFixedWindowRateLimiter 创建内存固定窗口限流器。
func NewMemoryFixedWindowRateLimiter(limit int, window time.Duration) *MemoryFixedWindowRateLimiter {
	if limit < 1 {
		limit = 1
	}
	if window <= 0 {
		window = time.Minute
	}
	return &MemoryFixedWindowRateLimiter{
		limit:   limit,
		window:  window,
		nowFn:   time.Now,
		windows: make(map[string]*windowEntry),
	}
}

func (l *MemoryFixedWindowRateLimiter) Consume(_ context.Context, key string) (bool, error) {
	now := l.nowFn()
	l.mu.Lock()
	defer l.mu.Unlock()

	entry, ok := l.windows[key]
	if !ok || !now.Before(entry.startedAt.Add(l.window)) {
		l.windows[key] = &windowEntry{startedAt: now, count: 1}
		l.purgeExpired(now)
		return true, nil
	}
	if entry.count >= l.limit {
		return false, nil
	}
	entry.count++
	return true, nil
}

func (l *MemoryFixedWindowRateLimiter) Reset(_ context.Context, key string) error {
	l.mu.Lock()
	delete(l.windows, key)
	l.mu.Unlock()
	return nil
}

func (l *MemoryFixedWindowRateLimiter) purgeExpired(now time.Time) {
	if len(l.windows) < 1024 {
		return
	}
	for k, v := range l.windows {
		if !now.Before(v.startedAt.Add(l.window)) {
			delete(l.windows, k)
		}
	}
}

// RedisFixedWindowRateLimiter 基于 Redis Lua 脚本的分布式固定窗口限流器。
type RedisFixedWindowRateLimiter struct {
	client    *goredis.Client
	limit     int
	windowMs  int64
	keyPrefix string
}

// NewRedisFixedWindowRateLimiter 创建 Redis 限流器。
func NewRedisFixedWindowRateLimiter(client *goredis.Client, limit int, window time.Duration) *RedisFixedWindowRateLimiter {
	return &RedisFixedWindowRateLimiter{
		client:    client,
		limit:     limit,
		windowMs:  window.Milliseconds(),
		keyPrefix: defaultRateLimitKeyPrefix,
	}
}

func (l *RedisFixedWindowRateLimiter) Consume(ctx context.Context, key string) (bool, error) {
	opCtx, cancel := context.WithTimeout(ctx, defaultRedisTimeout)
	defer cancel()

	res, err := consumeLuaScript.Run(opCtx, l.client, []string{l.keyPrefix + key}, l.windowMs, l.limit).Int64()
	if err != nil {
		return false, common.NewDomainError(http.StatusServiceUnavailable, "rate_limit_unavailable")
	}
	return res == 1, nil
}

func (l *RedisFixedWindowRateLimiter) Reset(ctx context.Context, key string) error {
	opCtx, cancel := context.WithTimeout(ctx, defaultRedisTimeout)
	defer cancel()

	if err := l.client.Del(opCtx, l.keyPrefix+key).Err(); err != nil {
		return common.NewDomainError(http.StatusServiceUnavailable, "rate_limit_unavailable")
	}
	return nil
}
