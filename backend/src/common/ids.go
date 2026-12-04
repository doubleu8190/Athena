package common

import (
	"encoding/hex"
	"strings"

	"github.com/google/uuid"
)

// NewID 生成 32 位无连字符小写 UUIDv4 标识符；prefix 非空时拼接为 "<prefix>_<hex>"。
// 与 Athena_v2/backend/src/common/ids.py 保持完全一致。
func NewID(prefix string) string {
	id := uuid.New()
	raw := hex.EncodeToString(id[:])
	if prefix == "" {
		return raw
	}
	return strings.TrimSuffix(prefix, "_") + "_" + raw
}
