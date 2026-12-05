package crypto

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"

	"athena-golang/src/common"
)

func TestArgon2PasswordHasher(t *testing.T) {
	h := NewArgon2PasswordHasher()
	if h.DummyHash() == "" {
		t.Fatalf("expected non-empty DummyHash")
	}
	encoded, err := h.HashPassword("StrongPass!123")
	if err != nil {
		t.Fatalf("HashPassword failed: %v", err)
	}
	if !h.VerifyPassword("StrongPass!123", encoded) {
		t.Fatalf("VerifyPassword should succeed for matching password")
	}
	if h.VerifyPassword("wrong", encoded) {
		t.Fatalf("VerifyPassword should fail for wrong password")
	}

	// Padded base64 should also decode
	parts := strings.Split(encoded, "$")
	saltRaw, _ := base64.RawStdEncoding.DecodeString(parts[4])
	hashRaw, _ := base64.RawStdEncoding.DecodeString(parts[5])
	padded := "$argon2id$" + parts[2] + "$" + parts[3] + "$" +
		base64.StdEncoding.EncodeToString(saltRaw) + "$" +
		base64.StdEncoding.EncodeToString(hashRaw)
	if !h.VerifyPassword("StrongPass!123", padded) {
		t.Fatalf("VerifyPassword should accept padded base64")
	}

	// Invalid hash formats
	invalidHashes := []string{
		"",
		"not-a-hash",
		"$bcrypt$v=19$m=16384,t=2,p=1$abc$def",
		"$argon2id$v=99$m=16384,t=2,p=1$abc$def",
		"$argon2id$v=bad$m=16384,t=2,p=1$abc$def",
		"$argon2id$v=19$badparams$abc$def",
		"$argon2id$v=19$m=16384,t=2,p=1$!!!$def",
		"$argon2id$v=19$m=16384,t=2,p=1$$def",
		"$argon2id$v=19$m=16384,t=2,p=1$YWJj$!!!",
		"$argon2id$v=19$m=16384,t=2,p=1$YWJj$",
	}
	for _, bad := range invalidHashes {
		if h.VerifyPassword("pw", bad) {
			t.Fatalf("expected VerifyPassword false for %q", bad)
		}
	}
}

func TestSecretCipher(t *testing.T) {
	key := bytes.Repeat([]byte{0x42}, 32)
	encKey := base64.StdEncoding.EncodeToString(key)

	if _, err := NewSecretCipher([]byte("short"), 1); err == nil {
		t.Fatalf("expected error for short key")
	}
	if _, err := NewSecretCipher(key, 0); err == nil {
		t.Fatalf("expected error for invalid version")
	}
	if _, err := FromEncodedKey("  ", 1); err == nil {
		t.Fatalf("expected error for empty encoded key")
	}
	if _, err := FromEncodedKey(encKey, 0); err == nil {
		t.Fatalf("expected error for version 0")
	}
	if _, err := FromEncodedKey("not-base64!!!", 1); err == nil {
		t.Fatalf("expected error for invalid base64")
	}

	t.Setenv("ATHENA_MCP_SECRET_KEY", "")
	if _, err := FromEnvironment(); err == nil {
		t.Fatalf("expected error when env key missing")
	}
	t.Setenv("ATHENA_MCP_SECRET_KEY", encKey)
	t.Setenv("ATHENA_MCP_SECRET_KEY_VERSION", "notanint")
	if _, err := FromEnvironment(); err == nil {
		t.Fatalf("expected error for bad version env")
	}
	t.Setenv("ATHENA_MCP_SECRET_KEY_VERSION", "2")
	c, err := FromEnvironment()
	if err != nil || c.KeyVersion() != 2 {
		t.Fatalf("FromEnvironment failed: %v", err)
	}

	// Seal validation errors
	if _, err := c.Seal("", common.SecretPurposeLLMAPIKey, map[string]string{"k": "v"}); err == nil {
		t.Fatalf("expected error for empty ownerID")
	}
	if _, err := c.Seal("u1", "", map[string]string{"k": "v"}); err == nil {
		t.Fatalf("expected error for empty purpose")
	}
	if _, err := c.Seal("u1", common.SecretPurposeLLMAPIKey, nil); err == nil {
		t.Fatalf("expected error for nil values")
	}
	if _, err := c.Seal("u1", common.SecretPurposeLLMAPIKey, map[string]string{"k\x00": "v"}); err == nil {
		t.Fatalf("expected error for NUL in key")
	}
	if _, err := c.Seal("u1", common.SecretPurposeLLMAPIKey, map[string]string{"k": strings.Repeat("a", MaxSecretBytes+10)}); err == nil {
		t.Fatalf("expected error for oversized payload")
	}

	// Seal & Open happy path
	sealed, err := c.Seal("u1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "sk-123"})
	if err != nil {
		t.Fatalf("Seal failed: %v", err)
	}
	opened, err := c.Open("u1", common.SecretPurposeLLMAPIKey, sealed.Ciphertext, sealed.Nonce, sealed.KeyVersion)
	if err != nil || opened["api_key"] != "sk-123" {
		t.Fatalf("Open failed: %+v %v", opened, err)
	}

	// Open error paths
	if _, err := c.Open("", common.SecretPurposeLLMAPIKey, sealed.Ciphertext, sealed.Nonce, sealed.KeyVersion); err == nil {
		t.Fatalf("expected error for empty owner")
	}
	if _, err := c.Open("u1", common.SecretPurposeLLMAPIKey, nil, sealed.Nonce, sealed.KeyVersion); err == nil {
		t.Fatalf("expected error for empty ciphertext")
	}
	if _, err := c.Open("u1", common.SecretPurposeLLMAPIKey, sealed.Ciphertext, []byte("short"), sealed.KeyVersion); err == nil {
		t.Fatalf("expected error for short nonce")
	}
	if _, err := c.Open("u1", common.SecretPurposeLLMAPIKey, sealed.Ciphertext, sealed.Nonce, 99); err == nil {
		t.Fatalf("expected error for mismatched version")
	}
	// Wrong purpose (AAD mismatch)
	if _, err := c.Open("u1", common.SecretPurposeHTTPHeaders, sealed.Ciphertext, sealed.Nonce, sealed.KeyVersion); err == nil {
		t.Fatalf("expected error for AAD mismatch")
	}
}
