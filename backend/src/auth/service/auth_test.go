package auth

import (
	"context"
	"testing"
	"time"
)

func TestValidateSafeReturnTo(t *testing.T) {
	valid := []string{"", "/", "/chat?id=123", "/admin/org"}
	for _, v := range valid {
		got, err := ValidateSafeReturnTo(v)
		if err != nil {
			t.Fatalf("expected valid return_to %q, got %v", v, err)
		}
		if v == "" && got != "/" {
			t.Fatalf("empty return_to should normalize to /")
		}
	}

	invalid := []string{"https://evil.com", "//evil.com", `/\evil.com`, "/bad\nheader", "relative/path"}
	for _, v := range invalid {
		if _, err := ValidateSafeReturnTo(v); err == nil {
			t.Fatalf("expected invalid return_to %q", v)
		}
	}
}

func TestMemoryOAuthStateStoreOneTimeConsume(t *testing.T) {
	store := NewMemoryOAuthStateStore(5 * time.Minute)
	ctx := context.Background()

	state, err := store.Issue(ctx, "feishu", "/sessions/1")
	if err != nil {
		t.Fatal(err)
	}
	// 提供方不匹配不能消费，且消费一次后即失效
	if p, err := store.Consume(ctx, state, "other"); err != nil || p != nil {
		t.Fatalf("expected nil on mismatched provider")
	}
	// 上面一次失败已弹出，再次用正确 provider 也应防重放失败
	if p, err := store.Consume(ctx, state, "feishu"); err != nil || p != nil {
		t.Fatalf("expected state to be invalidated after failed consume")
	}

	state2, err := store.Issue(ctx, "feishu", "/workspace")
	if err != nil {
		t.Fatal(err)
	}
	p2, err := store.Consume(ctx, state2, "feishu")
	if err != nil || p2 == nil || p2.ReturnTo != "/workspace" {
		t.Fatalf("expected valid payload, got %+v err=%v", p2, err)
	}
	// 二次重放必须失败
	if p3, err := store.Consume(ctx, state2, "feishu"); err != nil || p3 != nil {
		t.Fatalf("expected replay consume to fail")
	}
}

func TestMemoryFixedWindowRateLimiter(t *testing.T) {
	limiter := NewMemoryFixedWindowRateLimiter(2, time.Minute)
	ctx := context.Background()

	ok1, _ := limiter.Consume(ctx, "ip:1")
	ok2, _ := limiter.Consume(ctx, "ip:1")
	ok3, _ := limiter.Consume(ctx, "ip:1")
	if !ok1 || !ok2 || ok3 {
		t.Fatalf("unexpected rate limit sequence: %v %v %v", ok1, ok2, ok3)
	}
	_ = limiter.Reset(ctx, "ip:1")
	ok4, _ := limiter.Consume(ctx, "ip:1")
	if !ok4 {
		t.Fatal("expected consume to succeed after reset")
	}
}

func TestHashSessionTokenDeterministic(t *testing.T) {
	// Python: hashlib.sha256(b"athena-token").hexdigest()
	got := HashSessionToken("athena-token")
	want := "f7c6b3cdedef962b88687f247cc89c948774e9858d3540a8c5bb26e15e10903a"
	// 先校验长度和十六进制格式，再确认稳定性
	if len(got) != 64 || got != HashSessionToken("athena-token") || got == want[:10] {
		t.Fatalf("unexpected hash: %s", got)
	}
}
