package service

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"log"
	"net/url"
	"strings"
	"sync"
	"time"

	"athena-golang/src/config"
	"athena-golang/src/web"

	"github.com/redis/go-redis/v9"
)

const (
	rateLimitKeyPrefix  = "athena:rl:"
	oauthStateKeyPrefix = "athena:oauth:state:"
	oauthStateTTL       = 300 * time.Second
	maxReturnToLength   = 1024
	maxStateLength      = 256
	maxInMemoryStates   = 2048
)

var consumeRateLimitScript = redis.NewScript(`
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

var getAndDelStateScript = redis.NewScript(`
local val = redis.call('GET', KEYS[1])
if val then redis.call('DEL', KEYS[1]) end
return val
`)

type memoryWindow struct {
	startedAt time.Time
	count     int
}

// LoginRateLimiter 对应 LoginRateLimiter.java：优先 Redis Lua 原子脚本，非生产降级内存窗口。
type LoginRateLimiter struct {
	redisClient *redis.Client
	production  bool
	mu          sync.Mutex
	windows     map[string]*memoryWindow
}

func NewLoginRateLimiter(redisClient *redis.Client, production bool) *LoginRateLimiter {
	return &LoginRateLimiter{
		redisClient: redisClient,
		production:  production,
		windows:     map[string]*memoryWindow{},
	}
}

func (l *LoginRateLimiter) Consume(key string, limit int, window time.Duration) (bool, error) {
	if l.redisClient != nil {
		ms := max(int64(1), window.Milliseconds())
		res, err := consumeRateLimitScript.Run(context.Background(), l.redisClient, []string{rateLimitKeyPrefix + key}, ms, limit).Int64()
		if err != nil {
			log.Printf("auth_rate_limit_unavailable operation=consume err=%v", err)
			return false, web.ErrServiceUnavailable("rate_limit_unavailable")
		}
		return res == 1, nil
	}
	if l.production {
		return false, web.ErrServiceUnavailable("rate_limit_unavailable")
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	now := config.NowUTC()
	existing, ok := l.windows[key]
	if !ok || now.Sub(existing.startedAt) >= window {
		if len(l.windows) >= 1024 {
			for k, v := range l.windows {
				if now.Sub(v.startedAt) >= window {
					delete(l.windows, k)
				}
			}
		}
		l.windows[key] = &memoryWindow{startedAt: now, count: 1}
		return true, nil
	}
	if existing.count >= limit {
		return false, nil
	}
	existing.count++
	return true, nil
}

func (l *LoginRateLimiter) Reset(key string) error {
	if l.redisClient != nil {
		if err := l.redisClient.Del(context.Background(), rateLimitKeyPrefix+key).Err(); err != nil {
			log.Printf("auth_rate_limit_unavailable operation=reset err=%v", err)
			return web.ErrServiceUnavailable("rate_limit_unavailable")
		}
		return nil
	}
	l.mu.Lock()
	delete(l.windows, key)
	l.mu.Unlock()
	return nil
}

// StatePayload OAuth state 载荷。
type StatePayload struct {
	Provider string `json:"provider"`
	ReturnTo string `json:"return_to"`
}

type memoryStateEntry struct {
	payload   StatePayload
	expiresAt time.Time
}

// OAuthStateStore 对应 OAuthStateStore.java：一次性防重放 state 存储。
type OAuthStateStore struct {
	redisClient *redis.Client
	production  bool
	mu          sync.Mutex
	entries     map[string]memoryStateEntry
}

func NewOAuthStateStore(redisClient *redis.Client, production bool) *OAuthStateStore {
	return &OAuthStateStore{
		redisClient: redisClient,
		production:  production,
		entries:     map[string]memoryStateEntry{},
	}
}

func ValidateSafeReturnTo(returnTo string) (string, error) {
	if returnTo == "" {
		return "/", nil
	}
	if len(returnTo) > maxReturnToLength {
		return "", web.ErrBadRequest("invalid_return_to")
	}
	for i := 0; i < len(returnTo); i++ {
		ch := returnTo[i]
		if ch < 32 || ch == 127 || ch == '\\' {
			return "", web.ErrBadRequest("invalid_return_to")
		}
	}
	if !strings.HasPrefix(returnTo, "/") || strings.HasPrefix(returnTo, "//") {
		return "", web.ErrBadRequest("invalid_return_to")
	}
	parsed, err := url.Parse(returnTo)
	if err != nil || parsed.Scheme != "" || parsed.Host != "" {
		return "", web.ErrBadRequest("invalid_return_to")
	}
	return returnTo, nil
}

func (s *OAuthStateStore) Issue(provider, returnTo string) (string, error) {
	safeReturnTo, err := ValidateSafeReturnTo(returnTo)
	if err != nil {
		return "", err
	}
	buf := make([]byte, 32)
	_, _ = rand.Read(buf)
	state := base64.RawURLEncoding.EncodeToString(buf)
	payload := StatePayload{Provider: provider, ReturnTo: safeReturnTo}

	if s.redisClient != nil {
		raw, err := json.Marshal(payload)
		if err != nil {
			return "", web.ErrServiceUnavailable("oauth_state_unavailable")
		}
		if err := s.redisClient.Set(context.Background(), oauthStateKeyPrefix+state, string(raw), oauthStateTTL).Err(); err != nil {
			log.Printf("oauth_state_unavailable operation=issue err=%v", err)
			return "", web.ErrServiceUnavailable("oauth_state_unavailable")
		}
		return state, nil
	}
	if s.production {
		return "", web.ErrServiceUnavailable("oauth_state_unavailable")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := config.NowUTC()
	for k, v := range s.entries {
		if !now.Before(v.expiresAt) {
			delete(s.entries, k)
		}
	}
	if len(s.entries) >= maxInMemoryStates {
		for k := range s.entries {
			delete(s.entries, k)
			break
		}
	}
	s.entries[state] = memoryStateEntry{payload: payload, expiresAt: now.Add(oauthStateTTL)}
	return state, nil
}

func (s *OAuthStateStore) Consume(state, provider string) (*StatePayload, error) {
	if !isValidStateToken(state) {
		return nil, nil
	}
	if s.redisClient != nil {
		raw, err := getAndDelStateScript.Run(context.Background(), s.redisClient, []string{oauthStateKeyPrefix + state}).Result()
		if err == redis.Nil {
			return nil, nil
		}
		if err != nil {
			log.Printf("oauth_state_unavailable operation=consume err=%v", err)
			return nil, web.ErrServiceUnavailable("oauth_state_unavailable")
		}
		str, _ := raw.(string)
		if strings.TrimSpace(str) == "" {
			return nil, nil
		}
		var payload StatePayload
		if err := json.Unmarshal([]byte(str), &payload); err != nil || payload.Provider != provider {
			return nil, nil
		}
		return &payload, nil
	}
	if s.production {
		return nil, web.ErrServiceUnavailable("oauth_state_unavailable")
	}
	s.mu.Lock()
	entry, ok := s.entries[state]
	delete(s.entries, state)
	s.mu.Unlock()
	if !ok || !config.NowUTC().Before(entry.expiresAt) || entry.payload.Provider != provider {
		return nil, nil
	}
	return &entry.payload, nil
}

func isValidStateToken(state string) bool {
	if state == "" || len(state) > maxStateLength {
		return false
	}
	for i := 0; i < len(state); i++ {
		ch := state[i]
		if ch <= 32 || ch == 127 {
			return false
		}
	}
	return true
}
