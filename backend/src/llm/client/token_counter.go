package client

import (
	"strings"
	"sync"

	"github.com/tiktoken-go/tokenizer"
)

// TokenCounter 基于 tiktoken-go 的精确 Token 计数器（支持 cl100k_base 与 o200k_base）。
type TokenCounter struct {
	mu     sync.Mutex
	cl100k tokenizer.Codec
	o200k  tokenizer.Codec
}

func NewTokenCounter() *TokenCounter {
	c1, _ := tokenizer.Get(tokenizer.Cl100kBase)
	c2, _ := tokenizer.Get(tokenizer.O200kBase)
	return &TokenCounter{
		cl100k: c1,
		o200k:  c2,
	}
}

func (tc *TokenCounter) CountTokens(text, tokenizerEncoding string) int {
	if text == "" {
		return 0
	}
	codec := tc.o200k
	if strings.EqualFold(tokenizerEncoding, "cl100k_base") {
		codec = tc.cl100k
	}
	if codec == nil {
		return max(1, len([]rune(text))/3)
	}
	ids, _, err := codec.Encode(text)
	if err != nil {
		return max(1, len([]rune(text))/3)
	}
	return len(ids)
}

func (tc *TokenCounter) CountTokensDefault(text string) int {
	return tc.CountTokens(text, "o200k_base")
}

func (tc *TokenCounter) CountMessageTokens(role, content, tokenizerEncoding string) int {
	return 4 + tc.CountTokens(role, tokenizerEncoding) + tc.CountTokens(content, tokenizerEncoding)
}
