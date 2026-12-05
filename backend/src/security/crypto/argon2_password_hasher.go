package crypto

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"strings"

	"golang.org/x/crypto/argon2"
)

// Argon2PasswordHasher 基于 Argon2id 的密码哈希实现（兼容 Spring Security v5.8 / pwdlib 标准 PHC 格式）。
type Argon2PasswordHasher struct {
	memory    uint32
	time      uint32
	threads   uint8
	saltLen   uint32
	keyLen    uint32
	dummyHash string
}

func NewArgon2PasswordHasher() *Argon2PasswordHasher {
	h := &Argon2PasswordHasher{
		memory:  16384, // Spring Security v5.8 defaults: 16MB, t=2, p=1, salt=16, key=32
		time:    2,
		threads: 1,
		saltLen: 16,
		keyLen:  32,
	}
	h.dummyHash, _ = h.HashPassword("athena-login-timing-equalizer-not-a-real-password")
	return h
}

func (h *Argon2PasswordHasher) DummyHash() string {
	return h.dummyHash
}

func (h *Argon2PasswordHasher) HashPassword(password string) (string, error) {
	salt := make([]byte, h.saltLen)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	hash := argon2.IDKey([]byte(password), salt, h.time, h.memory, h.threads, h.keyLen)
	b64Salt := base64.RawStdEncoding.EncodeToString(salt)
	b64Hash := base64.RawStdEncoding.EncodeToString(hash)
	return fmt.Sprintf("$argon2id$v=%d$m=%d,t=%d,p=%d$%s$%s",
		argon2.Version, h.memory, h.time, h.threads, b64Salt, b64Hash), nil
}

func (h *Argon2PasswordHasher) VerifyPassword(password, encodedHash string) bool {
	if encodedHash == "" {
		return false
	}
	parts := strings.Split(encodedHash, "$")
	if len(parts) != 6 || parts[1] != "argon2id" {
		return false
	}
	var version int
	if _, err := fmt.Sscanf(parts[2], "v=%d", &version); err != nil || version != argon2.Version {
		return false
	}
	var memory, iterations uint32
	var parallelism uint8
	if _, err := fmt.Sscanf(parts[3], "m=%d,t=%d,p=%d", &memory, &iterations, &parallelism); err != nil {
		return false
	}
	salt, err := decodeBase64NoPadOrPad(parts[4])
	if err != nil {
		return false
	}
	expected, err := decodeBase64NoPadOrPad(parts[5])
	if err != nil || len(expected) == 0 {
		return false
	}
	actual := argon2.IDKey([]byte(password), salt, iterations, memory, parallelism, uint32(len(expected)))
	return subtle.ConstantTimeCompare(actual, expected) == 1
}

func decodeBase64NoPadOrPad(s string) ([]byte, error) {
	if s == "" {
		return nil, errors.New("empty_b64")
	}
	if b, err := base64.RawStdEncoding.DecodeString(s); err == nil {
		return b, nil
	}
	return base64.StdEncoding.DecodeString(s)
}
