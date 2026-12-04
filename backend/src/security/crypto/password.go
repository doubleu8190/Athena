package security

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"strconv"
	"strings"

	"golang.org/x/crypto/argon2"
)

const (
	// 与 pwdlib[argon2] 推荐参数保持一致（RFC 9106 / argon2-cffi 默认）。
	argon2Time    uint32 = 3
	argon2Memory  uint32 = 65536
	argon2Threads uint8  = 4
	argon2KeyLen  uint32 = 32
	argon2SaltLen int    = 16
)

// Argon2PasswordHasher 实现与 Python pwdlib[argon2] 100% 互通的 PHC Argon2id 哈希与校验。
type Argon2PasswordHasher struct {
	dummyHash string
}

// NewArgon2PasswordHasher 初始化密码哈希器并生成固定的防时序攻击 dummyHash。
func NewArgon2PasswordHasher() *Argon2PasswordHasher {
	h := &Argon2PasswordHasher{}
	dummy, err := h.HashPassword("athena-login-timing-equalizer-not-a-real-password")
	if err != nil {
		panic(err)
	}
	h.dummyHash = dummy
	return h
}

// DummyHash 返回未知账号校验使用的固定 Argon2 哈希。
func (h *Argon2PasswordHasher) DummyHash() string {
	return h.dummyHash
}

// HashPassword 生成标准 PHC 格式的 Argon2id 哈希（$argon2id$v=19$m=...,t=...,p=...$<salt>$<hash>）。
func (h *Argon2PasswordHasher) HashPassword(password string) (string, error) {
	salt := make([]byte, argon2SaltLen)
	if _, err := io.ReadFull(rand.Reader, salt); err != nil {
		return "", err
	}
	hash := argon2.IDKey([]byte(password), salt, argon2Time, argon2Memory, argon2Threads, argon2KeyLen)
	b64Salt := base64.RawStdEncoding.EncodeToString(salt)
	b64Hash := base64.RawStdEncoding.EncodeToString(hash)
	return fmt.Sprintf(
		"$argon2id$v=%d$m=%d,t=%d,p=%d$%s$%s",
		argon2.Version,
		argon2Memory,
		argon2Time,
		argon2Threads,
		b64Salt,
		b64Hash,
	), nil
}

// VerifyPassword 校验明文密码与 PHC Argon2id 哈希；损坏或非 Argon2id 格式直接返回 false。
func (h *Argon2PasswordHasher) VerifyPassword(password, encodedHash string) bool {
	params, salt, expectedHash, err := decodeArgon2idPHC(encodedHash)
	if err != nil {
		return false
	}
	actualHash := argon2.IDKey([]byte(password), salt, params.time, params.memory, params.threads, uint32(len(expectedHash)))
	return subtle.ConstantTimeCompare(actualHash, expectedHash) == 1
}

type argon2Params struct {
	memory  uint32
	time    uint32
	threads uint8
}

func decodeArgon2idPHC(encoded string) (argon2Params, []byte, []byte, error) {
	parts := strings.Split(encoded, "$")
	if len(parts) != 6 || parts[0] != "" || parts[1] != "argon2id" {
		return argon2Params{}, nil, nil, errors.New("invalid argon2id phc")
	}
	var version int
	if _, err := fmt.Sscanf(parts[2], "v=%d", &version); err != nil || version != argon2.Version {
		return argon2Params{}, nil, nil, errors.New("unsupported argon2 version")
	}
	var params argon2Params
	for _, kv := range strings.Split(parts[3], ",") {
		pair := strings.SplitN(kv, "=", 2)
		if len(pair) != 2 {
			return argon2Params{}, nil, nil, errors.New("invalid argon2 params")
		}
		val, err := strconv.ParseUint(pair[1], 10, 32)
		if err != nil {
			return argon2Params{}, nil, nil, errors.New("invalid argon2 param value")
		}
		switch pair[0] {
		case "m":
			params.memory = uint32(val)
		case "t":
			params.time = uint32(val)
		case "p":
			params.threads = uint8(val)
		}
	}
	if params.memory == 0 || params.time == 0 || params.threads == 0 {
		return argon2Params{}, nil, nil, errors.New("incomplete argon2 params")
	}
	salt, err := base64.RawStdEncoding.DecodeString(parts[4])
	if err != nil || len(salt) == 0 {
		return argon2Params{}, nil, nil, errors.New("invalid argon2 salt")
	}
	hash, err := base64.RawStdEncoding.DecodeString(parts[5])
	if err != nil || len(hash) == 0 {
		return argon2Params{}, nil, nil, errors.New("invalid argon2 hash")
	}
	return params, salt, hash, nil
}
