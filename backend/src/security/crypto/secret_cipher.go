package crypto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"strconv"
	"strings"

	"athena-golang/src/common"
)

const (
	MaxSecretBytes = 16 * 1024
	keyBytes       = 32
	nonceBytes     = 12
)

// SealedSecrets 仅含持久化所需的认证密文材料。
type SealedSecrets struct {
	Ciphertext []byte
	Nonce      []byte
	KeyVersion int
}

// SecretCipher 为 MCP 凭据与 LLM API Key 等敏感配置提供通用 AES-256-GCM 秘密封装。
type SecretCipher struct {
	key        []byte
	keyVersion int
}

func NewSecretCipher(key []byte, keyVersion int) (*SecretCipher, error) {
	if len(key) != keyBytes || keyVersion < 1 {
		return nil, common.NewSecretCipherError("mcp_secret_key_invalid", nil)
	}
	cp := make([]byte, len(key))
	copy(cp, key)
	return &SecretCipher{key: cp, keyVersion: keyVersion}, nil
}

func FromEncodedKey(encodedKey string, keyVersion int) (*SecretCipher, error) {
	trimmed := strings.TrimSpace(encodedKey)
	if trimmed == "" {
		return nil, common.NewSecretCipherError("mcp_secret_key_missing", nil)
	}
	if keyVersion < 1 {
		return nil, common.NewSecretCipherError("mcp_secret_key_invalid", nil)
	}
	decoded, err := base64.StdEncoding.DecodeString(trimmed)
	if err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_key_invalid", err)
	}
	return NewSecretCipher(decoded, keyVersion)
}

func FromEnvironment() (*SecretCipher, error) {
	encodedKey := os.Getenv("ATHENA_MCP_SECRET_KEY")
	if encodedKey == "" {
		return nil, common.NewSecretCipherError("mcp_secret_key_missing", nil)
	}
	version := 1
	if rawVersion := strings.TrimSpace(os.Getenv("ATHENA_MCP_SECRET_KEY_VERSION")); rawVersion != "" {
		parsed, err := strconv.Atoi(rawVersion)
		if err != nil {
			return nil, common.NewSecretCipherError("mcp_secret_key_invalid", err)
		}
		version = parsed
	}
	return FromEncodedKey(encodedKey, version)
}

func (c *SecretCipher) KeyVersion() int {
	return c.keyVersion
}

func (c *SecretCipher) Seal(ownerID string, purpose common.SecretPurpose, values map[string]string) (*SealedSecrets, error) {
	if ownerID == "" || purpose == "" || values == nil {
		return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", nil)
	}
	for k, v := range values {
		if strings.ContainsRune(k, '\x00') || strings.ContainsRune(v, '\x00') {
			return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", nil)
		}
	}
	// Go encoding/json.Marshal 对 map[string]string 自动按键字典序输出紧凑 JSON
	plaintext, err := json.Marshal(values)
	if err != nil || len(plaintext) > MaxSecretBytes {
		return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", err)
	}
	block, err := aes.NewCipher(c.key)
	if err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", err)
	}
	nonce := make([]byte, nonceBytes)
	if _, err := rand.Read(nonce); err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_payload_invalid", err)
	}
	aad := c.associatedData(ownerID, purpose)
	ciphertext := gcm.Seal(nil, nonce, plaintext, aad)
	return &SealedSecrets{
		Ciphertext: ciphertext,
		Nonce:      nonce,
		KeyVersion: c.keyVersion,
	}, nil
}

func (c *SecretCipher) Open(ownerID string, purpose common.SecretPurpose, ciphertext, nonce []byte, keyVersion int) (map[string]string, error) {
	if ownerID == "" || purpose == "" || len(ciphertext) == 0 || len(nonce) != nonceBytes || keyVersion != c.keyVersion {
		return nil, common.NewSecretCipherError("mcp_secret_decrypt_failed", nil)
	}
	block, err := aes.NewCipher(c.key)
	if err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_decrypt_failed", err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, common.NewSecretCipherError("mcp_secret_decrypt_failed", err)
	}
	plaintext, err := gcm.Open(nil, nonce, ciphertext, c.associatedData(ownerID, purpose))
	if err != nil || len(plaintext) > MaxSecretBytes {
		return nil, common.NewSecretCipherError("mcp_secret_decrypt_failed", err)
	}
	var parsed map[string]string
	if err := json.Unmarshal(plaintext, &parsed); err != nil || parsed == nil {
		return nil, common.NewSecretCipherError("mcp_secret_decrypt_failed", err)
	}
	return parsed, nil
}

func (c *SecretCipher) associatedData(ownerID string, purpose common.SecretPurpose) []byte {
	return []byte(fmt.Sprintf("athena:mcp-secret:%s:%s:%d", ownerID, purpose.Value(), c.keyVersion))
}
