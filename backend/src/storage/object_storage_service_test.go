package storage

import (
	"context"
	"strings"
	"testing"

	"athena-golang/src/config"
)

func TestValidateKeyAndConfigErrors(t *testing.T) {
	for _, k := range []string{
		"session-files/s1/f1.txt",
		"session-files-extracted/s1/f1.txt",
		"session-artifacts/s1/a1.png",
		"knowledge/kb1/doc.pdf",
		"skills/sk1/v1.zip",
		"skill-logs/exec1.log",
	} {
		if err := ValidateKey(k); err != nil {
			t.Fatalf("expected valid key %q, got %v", k, err)
		}
	}
	for _, k := range []string{"", "other/a.txt", "skills//a.txt", "skills/../a.txt", "skills/./a.txt", "skills/A.txt", "skills/" + strings.Repeat("a", 1030)} {
		if err := ValidateKey(k); err == nil {
			t.Fatalf("expected invalid key %q", k)
		}
	}
	if !isValidBucket("athena-bucket") || isValidBucket("BAD") || isValidBucket("a..b") {
		t.Fatalf("isValidBucket unexpected")
	}
	ctx := context.Background()
	svc := NewObjectStorageService(config.StorageProperties{})
	if err := svc.PutBytes(ctx, "skills/a.txt", nil, ""); err == nil {
		t.Fatalf("expected nil bytes error")
	}
	if err := svc.PutStream(ctx, "skills/a.txt", strings.NewReader("x"), -1, ""); err == nil {
		t.Fatalf("expected negative size error")
	}
	if err := svc.PutBytes(ctx, "skills/a.txt", []byte("x"), ""); err == nil {
		t.Fatalf("expected unconfigured storage error")
	}
	if _, err := svc.GetStream(ctx, "skills/a.txt"); err == nil {
		t.Fatalf("expected unconfigured error")
	}
	if _, err := svc.GetRange(ctx, "skills/a.txt", -1, 1); err == nil {
		t.Fatalf("expected range error")
	}
	if _, err := svc.GetRange(ctx, "skills/a.txt", 0, 2); err == nil {
		t.Fatalf("expected unconfigured error")
	}
	if _, err := svc.GetBytes(ctx, "skills/a.txt", 0); err == nil {
		t.Fatalf("expected limit error")
	}
	if _, err := svc.GetBytes(ctx, "skills/a.txt", 10); err == nil {
		t.Fatalf("expected unconfigured error")
	}
	if _, err := svc.Stat(ctx, "skills/a.txt"); err == nil {
		t.Fatalf("expected unconfigured error")
	}
	if err := svc.Delete(ctx, "skills/a.txt"); err == nil {
		t.Fatalf("expected unconfigured error")
	}
	if _, err := svc.List(ctx, "bad/", "", 10); err == nil {
		t.Fatalf("expected prefix error")
	}
	if _, err := svc.List(ctx, "skills/", "", 0); err == nil {
		t.Fatalf("expected limit error")
	}
	if _, err := svc.List(ctx, "skills/", "", 10); err == nil {
		t.Fatalf("expected unconfigured error")
	}
}
