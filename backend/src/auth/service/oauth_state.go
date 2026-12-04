package auth

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	goredis "github.com/redis/go-redis/v9"

	"athena-golang/src/common"
)

const (
	defaultOAuthStateTTL       = 300 * time.Second
	defaultOAuthStateKeyPrefix = "athena:oauth:state:"
	maxReturnToLength          = 1024
	maxOAuthStateLength        = 256
	maxInMemoryStates          = 2048
)

// OAuthStatePayload 一次性 OAuth state 绑定的提供方与校验后的站内回跳路径。
type OAuthStatePayload struct {
	Provider string `json:"provider"`
	ReturnTo string `json:"return_to"`
}

// OAuthStateStore 一次性 OAuth state 签发与原子消费接口。
type OAuthStateStore interface {
	Issue(ctx context.Context, provider, returnTo string) (string, error)
	Consume(ctx context.Context, state, provider string) (*OAuthStatePayload, error)
}

// ValidateSafeReturnTo 校验登录后跳转路径，仅允许单斜杠开头的站内相对路径，防止开放重定向与头注入。
func ValidateSafeReturnTo(returnTo string) (string, error) {
	if returnTo == "" {
		return "/", nil
	}
	if len(returnTo) > maxReturnToLength {
		return "", common.NewDomainError(http.StatusBadRequest, "invalid_return_to")
	}
	if strings.ContainsRune(returnTo, '\\') {
		return "", common.NewDomainError(http.StatusBadRequest, "invalid_return_to")
	}
	for _, r := range returnTo {
		if r < 32 || r == 127 {
			return "", common.NewDomainError(http.StatusBadRequest, "invalid_return_to")
		}
	}
	if !strings.HasPrefix(returnTo, "/") || strings.HasPrefix(returnTo, "//") {
		return "", common.NewDomainError(http.StatusBadRequest, "invalid_return_to")
	}
	u, err := url.Parse(returnTo)
	if err != nil || u.Scheme != "" || u.Host != "" {
		return "", common.NewDomainError(http.StatusBadRequest, "invalid_return_to")
	}
	return returnTo, nil
}

func isValidStateToken(state string) bool {
	if state == "" || len(state) > maxOAuthStateLength {
		return false
	}
	for _, r := range state {
		if r <= 32 || r == 127 {
			return false
		}
	}
	return true
}

func generateRandomState() (string, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

type memoryStateEntry struct {
	payload   OAuthStatePayload
	expiresAt time.Time
}

// MemoryOAuthStateStore 单进程内存一次性 state 存储（供单测与无 Redis 本地开发使用）。
type MemoryOAuthStateStore struct {
	ttl     time.Duration
	nowFn   func() time.Time
	mu      sync.Mutex
	entries map[string]memoryStateEntry
}

// NewMemoryOAuthStateStore 创建内存 OAuth state 存储。
func NewMemoryOAuthStateStore(ttl time.Duration) *MemoryOAuthStateStore {
	if ttl <= 0 {
		ttl = defaultOAuthStateTTL
	}
	return &MemoryOAuthStateStore{
		ttl:     ttl,
		nowFn:   time.Now,
		entries: make(map[string]memoryStateEntry),
	}
}

func (s *MemoryOAuthStateStore) Issue(_ context.Context, provider, returnTo string) (string, error) {
	safeReturnTo, err := ValidateSafeReturnTo(returnTo)
	if err != nil {
		return "", err
	}
	state, err := generateRandomState()
	if err != nil {
		return "", err
	}
	now := s.nowFn()
	s.mu.Lock()
	defer s.mu.Unlock()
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
	s.entries[state] = memoryStateEntry{
		payload:   OAuthStatePayload{Provider: provider, ReturnTo: safeReturnTo},
		expiresAt: now.Add(s.ttl),
	}
	return state, nil
}

func (s *MemoryOAuthStateStore) Consume(_ context.Context, state, provider string) (*OAuthStatePayload, error) {
	if !isValidStateToken(state) {
		return nil, nil
	}
	now := s.nowFn()
	s.mu.Lock()
	entry, ok := s.entries[state]
	if ok {
		delete(s.entries, state)
	}
	s.mu.Unlock()
	if !ok || !now.Before(entry.expiresAt) || entry.payload.Provider != provider {
		return nil, nil
	}
	p := entry.payload
	return &p, nil
}

// RedisOAuthStateStore 基于 Redis SET EX + GETDEL 的原子一次性 state 存储。
type RedisOAuthStateStore struct {
	client    *goredis.Client
	ttl       time.Duration
	keyPrefix string
}

// NewRedisOAuthStateStore 创建 Redis OAuth state 存储。
func NewRedisOAuthStateStore(client *goredis.Client, ttl time.Duration) *RedisOAuthStateStore {
	if ttl <= 0 {
		ttl = defaultOAuthStateTTL
	}
	return &RedisOAuthStateStore{
		client:    client,
		ttl:       ttl,
		keyPrefix: defaultOAuthStateKeyPrefix,
	}
}

func (s *RedisOAuthStateStore) Issue(ctx context.Context, provider, returnTo string) (string, error) {
	safeReturnTo, err := ValidateSafeReturnTo(returnTo)
	if err != nil {
		return "", err
	}
	state, err := generateRandomState()
	if err != nil {
		return "", err
	}
	raw, err := json.Marshal(OAuthStatePayload{Provider: provider, ReturnTo: safeReturnTo})
	if err != nil {
		return "", err
	}
	opCtx, cancel := context.WithTimeout(ctx, defaultRedisTimeout)
	defer cancel()
	if err := s.client.Set(opCtx, s.keyPrefix+state, string(raw), s.ttl).Err(); err != nil {
		return "", common.NewDomainError(http.StatusServiceUnavailable, "oauth_state_unavailable")
	}
	return state, nil
}

func (s *RedisOAuthStateStore) Consume(ctx context.Context, state, provider string) (*OAuthStatePayload, error) {
	if !isValidStateToken(state) {
		return nil, nil
	}
	opCtx, cancel := context.WithTimeout(ctx, defaultRedisTimeout)
	defer cancel()
	raw, err := s.client.GetDel(opCtx, s.keyPrefix+state).Result()
	if err == goredis.Nil {
		return nil, nil
	}
	if err != nil {
		return nil, common.NewDomainError(http.StatusServiceUnavailable, "oauth_state_unavailable")
	}
	var payload OAuthStatePayload
	if err := json.Unmarshal([]byte(raw), &payload); err != nil || payload.Provider != provider {
		return nil, nil
	}
	return &payload, nil
}
