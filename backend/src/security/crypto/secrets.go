package security

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"sort"
	"strconv"
	"strings"

	"athena-golang/src/common"
)

const (
	secretKeyEnv     = "ATHENA_MCP_SECRET_KEY"
	secretVersionEnv = "ATHENA_MCP_SECRET_KEY_VERSION"
	maxNonceBytes    = 12
)

// SealedSecrets 仅含持久化所需的认证密文材料。
type SealedSecrets struct {
	Ciphertext []byte
	Nonce      []byte
	KeyVersion int
}

// SecretCipher 使用固定版本应用主密钥对不同用途的凭据字典执行 AES-256-GCM 认证加密。
// 与 Athena_v2/backend/src/infrastructure/security/secrets.py 字节级 100% 互通。
type SecretCipher struct {
	key        []byte
	keyVersion int
}

// NewSecretCipher 校验 256-bit AES 密钥与正整数版本。
func NewSecretCipher(key []byte, keyVersion int) (*SecretCipher, error) {
	if len(key) != 32 || keyVersion < 1 {
		return nil, common.ErrSecretKeyInvalid
	}
	copied := make([]byte, 32)
	copy(copied, key)
	return &SecretCipher{
		key:        copied,
		keyVersion: keyVersion,
	}, nil
}

// NewSecretCipherFromEnv 从环境变量载入 Base64 32-byte 主密钥与版本。
func NewSecretCipherFromEnv() (*SecretCipher, error) {
	encodedKey := os.Getenv(secretKeyEnv)
	if encodedKey == "" {
		return nil, common.ErrSecretKeyMissing
	}
	key, err := base64.StdEncoding.DecodeString(encodedKey)
	if err != nil {
		return nil, common.ErrSecretKeyInvalid
	}
	rawVersion := os.Getenv(secretVersionEnv)
	if rawVersion == "" {
		rawVersion = "1"
	}
	version, err := strconv.Atoi(rawVersion)
	if err != nil || version < 1 {
		return nil, common.ErrSecretKeyInvalid
	}
	return NewSecretCipher(key, version)
}

// KeyVersion 返回当前密钥版本。
func (c *SecretCipher) KeyVersion() int {
	return c.keyVersion
}

// Seal 使用随机 12B Nonce 与用途绑定 AAD 加密 secrets 映射。
func (c *SecretCipher) Seal(ownerID string, purpose common.SecretPurpose, values map[string]string) (SealedSecrets, error) {
	if !purpose.Valid() {
		return SealedSecrets{}, common.ErrSecretPayloadInvalid
	}
	plaintext, err := encodeDeterministicSecretJSON(values)
	if err != nil {
		return SealedSecrets{}, err
	}

	block, err := aes.NewCipher(c.key)
	if err != nil {
		return SealedSecrets{}, common.ErrSecretKeyInvalid
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return SealedSecrets{}, common.ErrSecretKeyInvalid
	}

	nonce := make([]byte, maxNonceBytes)
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return SealedSecrets{}, common.ErrSecretPayloadInvalid
	}
	aad := c.associatedData(ownerID, purpose)
	ciphertext := gcm.Seal(nil, nonce, plaintext, aad)
	return SealedSecrets{
		Ciphertext: ciphertext,
		Nonce:      nonce,
		KeyVersion: c.keyVersion,
	}, nil
}

// Open 验证 keyVersion、AAD 和 GCM Tag 后解封 secrets。
func (c *SecretCipher) Open(ownerID string, purpose common.SecretPurpose, ciphertext, nonce []byte, keyVersion int) (map[string]string, error) {
	if !purpose.Valid() || keyVersion != c.keyVersion || len(nonce) != maxNonceBytes {
		return nil, common.ErrSecretDecryptFailed
	}
	block, err := aes.NewCipher(c.key)
	if err != nil {
		return nil, common.ErrSecretDecryptFailed
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, common.ErrSecretDecryptFailed
	}
	plaintext, err := gcm.Open(nil, nonce, ciphertext, c.associatedData(ownerID, purpose))
	if err != nil {
		return nil, common.ErrSecretDecryptFailed
	}
	if len(plaintext) > common.MaxSecretBytes {
		return nil, common.ErrSecretDecryptFailed
	}
	var out map[string]string
	if err := json.Unmarshal(plaintext, &out); err != nil || out == nil {
		return nil, common.ErrSecretDecryptFailed
	}
	return out, nil
}

func (c *SecretCipher) associatedData(ownerID string, purpose common.SecretPurpose) []byte {
	return []byte(fmt.Sprintf("athena:mcp-secret:%s:%s:%d", ownerID, purpose, c.keyVersion))
}

// encodeDeterministicSecretJSON 严格复刻 Python json.dumps(..., ensure_ascii=False, separators=(",", ":"), sort_keys=True)。
func encodeDeterministicSecretJSON(values map[string]string) ([]byte, error) {
	keys := make([]string, 0, len(values))
	for k, v := range values {
		if strings.ContainsRune(k, '\x00') || strings.ContainsRune(v, '\x00') {
			return nil, common.ErrSecretPayloadInvalid
		}
		keys = append(keys, k)
	}
	sort.Strings(keys)

	var buf bytes.Buffer
	buf.WriteByte('{')
	for i, k := range keys {
		if i > 0 {
			buf.WriteByte(',')
		}
		kb, err := marshalCompactString(k)
		if err != nil {
			return nil, common.ErrSecretPayloadInvalid
		}
		vb, err := marshalCompactString(values[k])
		if err != nil {
			return nil, common.ErrSecretPayloadInvalid
		}
		buf.Write(kb)
		buf.WriteByte(':')
		buf.Write(vb)
	}
	buf.WriteByte('}')

	out := buf.Bytes()
	if len(out) > common.MaxSecretBytes {
		return nil, common.ErrSecretPayloadInvalid
	}
	return out, nil
}

func marshalCompactString(s string) ([]byte, error) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(s); err != nil {
		return nil, err
	}
	b := buf.Bytes()
	if len(b) > 0 && b[len(b)-1] == '\n' {
		b = b[:len(b)-1]
	}
	return b, nil
}
