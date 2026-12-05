package model

import (
	"fmt"
	"strings"
	"time"
	"unicode"

	"athena-golang/src/web"
)

const (
	MaxCustomInstructionsLength = 4000
	MinUserMemoryContentLength  = 1
	MaxUserMemoryContentLength  = 500
	MaxUserMemoriesPerUser      = 50
)

type UserMemorySource string

const (
	UserMemorySourceManual       UserMemorySource = "manual"
	UserMemorySourceChatExplicit UserMemorySource = "chat_explicit"
)

func (s UserMemorySource) Value() string { return string(s) }

func ParseUserMemorySource(raw string) (UserMemorySource, error) {
	switch UserMemorySource(raw) {
	case UserMemorySourceManual, UserMemorySourceChatExplicit:
		return UserMemorySource(raw), nil
	default:
		return "", fmt.Errorf("user_memory_source_invalid: %s", raw)
	}
}

type UpdateUserWorkProfileRequest struct {
	CustomInstructions *string `json:"custom_instructions"`
	MemoryEnabled      *bool   `json:"memory_enabled"`
}

type UserWorkProfileResponse struct {
	CustomInstructions string     `json:"custom_instructions"`
	MemoryEnabled      bool       `json:"memory_enabled"`
	UpdatedAt          *time.Time `json:"updated_at"`
}

type CreateUserMemoryRequest struct {
	Content *string `json:"content"`
}

type UpdateUserMemoryRequest struct {
	Content *string `json:"content"`
}

type UserMemoryResponse struct {
	ID        string           `json:"id"`
	Content   string           `json:"content"`
	Source    UserMemorySource `json:"source"`
	CreatedAt time.Time        `json:"created_at"`
	UpdatedAt time.Time        `json:"updated_at"`
}

type UserMemoryListResponse struct {
	Items []UserMemoryResponse `json:"items"`
	Total int                  `json:"total"`
	Limit int                  `json:"limit"`
}

type PreferenceContext struct {
	CustomInstructions string
	MemoryEnabled      bool
	Memories           []UserMemoryResponse
}

func HasForbiddenControlChar(value string) bool {
	for _, r := range value {
		if unicode.IsControl(r) && r != '\n' && r != '\r' && r != '\t' {
			return true
		}
	}
	return false
}

func ValidateCustomInstructions(value *string) (string, error) {
	if value == nil || HasForbiddenControlChar(*value) {
		return "", web.ErrUnprocessable("custom_instructions_invalid")
	}
	norm := strings.TrimSpace(*value)
	if len([]rune(norm)) > MaxCustomInstructionsLength {
		return "", web.ErrUnprocessable("custom_instructions_invalid")
	}
	return norm, nil
}

func ValidateUserMemoryContent(value *string) (string, error) {
	if value == nil || HasForbiddenControlChar(*value) {
		return "", web.ErrUnprocessable("user_memory_content_invalid")
	}
	norm := strings.TrimSpace(*value)
	n := len([]rune(norm))
	if n < MinUserMemoryContentLength || n > MaxUserMemoryContentLength {
		return "", web.ErrUnprocessable("user_memory_content_invalid")
	}
	return norm, nil
}
