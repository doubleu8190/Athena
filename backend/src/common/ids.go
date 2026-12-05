package common

import (
	"strings"

	"github.com/google/uuid"
)

// NewID 生成带前缀的唯一标识符：{prefix}_{32位小写hex}；若前缀为空则返回 32 位小写 hex。
func NewID(prefix string) string {
	hexStr := strings.ReplaceAll(uuid.NewString(), "-", "")
	if prefix == "" {
		return hexStr
	}
	return prefix + "_" + hexStr
}
