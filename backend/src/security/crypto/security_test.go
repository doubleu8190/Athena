package security

import (
	"encoding/base64"
	"reflect"
	"testing"

	"athena-golang/src/common"
)

func TestSecretCipherPythonInterop(t *testing.T) {
	key, err := base64.StdEncoding.DecodeString("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=")
	if err != nil {
		t.Fatal(err)
	}
	cipher, err := NewSecretCipher(key, 1)
	if err != nil {
		t.Fatal(err)
	}

	// 使用 Athena_v2 Python 真实加密输出验证 Go 端字节级解封兼容性。
	ct, _ := base64.StdEncoding.DecodeString("vMcZoGJwqF6gn3g+E2CxFgvjmrJtlzm75b+x+jiGnOCWcYZ0uWQvfqhuGHccOieP+tW0z7on70TJCAtCqoh4E4rMU1cJLREOTLI=")
	nonce, _ := base64.StdEncoding.DecodeString("R/dEbNqSAoqboMim")

	got, err := cipher.Open("srv_123", common.SecretPurposeHTTPHeaders, ct, nonce, 1)
	if err != nil {
		t.Fatalf("failed to decrypt python ciphertext: %v", err)
	}
	want := map[string]string{
		"Authorization": "Bearer 中文token&<>",
		"X-Custom":      "abc",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %+v, want %+v", got, want)
	}

	// AAD 用途不匹配必须失败
	if _, err := cipher.Open("srv_123", common.SecretPurposeLLMAPIKey, ct, nonce, 1); err == nil {
		t.Fatal("expected decrypt failure on mismatched purpose")
	}

	// Go 端 Seal -> Open 往返
	sealed, err := cipher.Seal("model_v1", common.SecretPurposeLLMAPIKey, map[string]string{"api_key": "sk-test-中文"})
	if err != nil {
		t.Fatal(err)
	}
	opened, err := cipher.Open("model_v1", common.SecretPurposeLLMAPIKey, sealed.Ciphertext, sealed.Nonce, sealed.KeyVersion)
	if err != nil {
		t.Fatal(err)
	}
	if opened["api_key"] != "sk-test-中文" {
		t.Fatalf("unexpected api_key: %q", opened["api_key"])
	}
}

func TestArgon2PasswordHasherPythonInterop(t *testing.T) {
	hasher := NewArgon2PasswordHasher()

	// 使用 Athena_v2 pwdlib 生成的真实 Argon2id 哈希验证 Go 端兼容性。
	pyHash := "$argon2id$v=19$m=65536,t=3,p=4$XrzsOqMPwZTftC/MRySnYg$DB6kUL8coJYvmdnboH/DfTe9aJren/ZzmFCWL6r/Vds"
	if !hasher.VerifyPassword("Athena#2026!", pyHash) {
		t.Fatal("failed to verify python pwdlib argon2id hash")
	}
	if hasher.VerifyPassword("wrong-password", pyHash) {
		t.Fatal("unexpected verify pass for wrong password")
	}

	goHash, err := hasher.HashPassword("GoAthena#2026!")
	if err != nil {
		t.Fatal(err)
	}
	if !hasher.VerifyPassword("GoAthena#2026!", goHash) {
		t.Fatal("failed to verify go argon2id hash")
	}
}
