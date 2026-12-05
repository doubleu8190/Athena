package common

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
)

const streamBufferSize = 128 * 1024

// SHA256HexBytes 对字节数组计算 SHA-256 小写十六进制摘要。
func SHA256HexBytes(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// SHA256HexString 对字符串按 UTF-8 编码计算 SHA-256 小写十六进制摘要。
func SHA256HexString(text string) string {
	return SHA256HexBytes([]byte(text))
}

// SHA256HexReader 对输入流分块读取并计算 SHA-256 小写十六进制摘要，避免大文件一次性加载进内存。
func SHA256HexReader(r io.Reader) (string, error) {
	if r == nil {
		return "", errors.New("input_stream_null")
	}
	h := sha256.New()
	buf := make([]byte, streamBufferSize)
	if _, err := io.CopyBuffer(h, r, buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}
