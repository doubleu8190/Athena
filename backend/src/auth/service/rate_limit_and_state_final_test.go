package service

import (
	"bufio"
	"context"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
)

func newErrPipeRedis(t *testing.T, reply string) *redis.Client {
	t.Helper()
	return redis.NewClient(&redis.Options{
		Addr:       "pipe:6379",
		Protocol:   2,
		MaxRetries: 0,
		Dialer: func(ctx context.Context, _, _ string) (net.Conn, error) {
			c1, c2 := net.Pipe()
			go func() {
				defer c2.Close()
				r := bufio.NewReader(c2)
				for {
					line, err := r.ReadString('\n')
					if err != nil {
						return
					}
					if strings.HasPrefix(line, "*") {
						n := 0
						for _, ch := range strings.TrimSpace(line[1:]) {
							n = n*10 + int(ch-'0')
						}
						var args []string
						for i := 0; i < n; i++ {
							_, _ = r.ReadString('\n')
							val, _ := r.ReadString('\n')
							args = append(args, strings.TrimRight(val, "\r\n"))
						}
						if len(args) == 0 {
							continue
						}
						switch strings.ToUpper(args[0]) {
						case "HELLO":
							_, _ = c2.Write([]byte("-ERR unknown command\r\n"))
						case "CLIENT":
							_, _ = c2.Write([]byte("+OK\r\n"))
						default:
							_, _ = c2.Write([]byte(reply))
						}
					}
				}
			}()
			return c1, nil
		},
	})
}

func TestRateLimiterAndOAuthStateFinal(t *testing.T) {
	// 1. Production mode with nil redis -> unavailable
	prodRL := NewLoginRateLimiter(nil, true)
	if _, err := prodRL.Consume("k1", 5, time.Minute); err == nil {
		t.Fatal("expected rate_limit_unavailable in prod without redis")
	}
	prodState := NewOAuthStateStore(nil, true)
	if _, err := prodState.Issue("feishu", "/"); err == nil {
		t.Fatal("expected oauth_state_unavailable in prod without redis")
	}
	if _, err := prodState.Consume("validtoken123", "feishu"); err == nil {
		t.Fatal("expected oauth_state_unavailable on consume in prod")
	}

	// 2. Memory eviction when >= 1024 windows / >= 2048 states
	memRL := NewLoginRateLimiter(nil, false)
	oldTime := time.Now().Add(-2 * time.Hour)
	for i := 0; i < 1025; i++ {
		memRL.windows[strings.Repeat("k", 1)+string(rune('a'+i%26))+time.Duration(i).String()] = &memoryWindow{startedAt: oldTime, count: 1}
	}
	if ok, err := memRL.Consume("fresh", 2, time.Minute); err != nil || !ok {
		t.Fatalf("expected consume after eviction ok, got %v %v", ok, err)
	}
	memState := NewOAuthStateStore(nil, false)
	exp := time.Now().Add(-time.Minute)
	future := time.Now().Add(time.Hour)
	memState.entries["expired_1"] = memoryStateEntry{payload: StatePayload{Provider: "feishu"}, expiresAt: exp}
	for i := 0; i < maxInMemoryStates; i++ {
		memState.entries["live_"+time.Duration(i).String()] = memoryStateEntry{payload: StatePayload{Provider: "feishu"}, expiresAt: future}
	}
	if st, err := memState.Issue("feishu", "/app"); err != nil || st == "" {
		t.Fatalf("Issue after cap failed: %v", err)
	}

	// 3. ValidateSafeReturnTo edge cases
	for _, bad := range []string{strings.Repeat("/a", 600), "/bad\x01path", "/bad\\path", "//evil.com", "https://evil.com"} {
		if _, err := ValidateSafeReturnTo(bad); err == nil {
			t.Fatalf("expected invalid_return_to for %q", bad)
		}
	}

	// 4. Redis error paths on LoginRateLimiter & OAuthStateStore
	errRdb := newErrPipeRedis(t, "-ERR redis down\r\n")
	defer errRdb.Close()
	redisRL := NewLoginRateLimiter(errRdb, true)
	if _, err := redisRL.Consume("k1", 5, time.Minute); err == nil {
		t.Fatal("expected redis consume error")
	}
	if err := redisRL.Reset("k1"); err == nil {
		t.Fatal("expected redis reset error")
	}
	redisState := NewOAuthStateStore(errRdb, true)
	if _, err := redisState.Issue("feishu", "/ok"); err == nil {
		t.Fatal("expected redis issue error")
	}
	if _, err := redisState.Consume("valid_state_token", "feishu"); err == nil {
		t.Fatal("expected redis consume error")
	}

	// 5. Redis Nil reply on OAuthStateStore.Consume
	nilRdb := newErrPipeRedis(t, "$-1\r\n")
	defer nilRdb.Close()
	nilState := NewOAuthStateStore(nilRdb, true)
	if p, err := nilState.Consume("valid_state_token", "feishu"); err != nil || p != nil {
		t.Fatalf("expected nil payload on redis.Nil, got %+v %v", p, err)
	}
}
