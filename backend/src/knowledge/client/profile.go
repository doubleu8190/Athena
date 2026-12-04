package embedding

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
)

const MaxProfileIDLength = 128

// RemoteEmbeddingProfileID 由远程 OpenAI 兼容模型名与向量维度生成稳定的知识库档案标识。
// 与 Athena_v2/backend/src/infrastructure/embedding/profile.py 100% 一致。
func RemoteEmbeddingProfileID(model string, dimensions int) (string, error) {
	normalized := strings.TrimSpace(model)
	if normalized == "" {
		return "", errors.New("embedding_model_invalid")
	}
	if dimensions < 1 {
		return "", errors.New("embedding_dimensions_invalid")
	}
	candidate := fmt.Sprintf("openai_compatible:%s:%d", normalized, dimensions)
	if len(candidate) <= MaxProfileIDLength {
		return candidate, nil
	}
	sum := sha256.Sum256([]byte(candidate))
	digest := hex.EncodeToString(sum[:])[:32]
	return fmt.Sprintf("openai_compatible:sha256:%s:%d", digest, dimensions), nil
}
