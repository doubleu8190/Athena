package common

import (
	"errors"
	"fmt"
	"net/http"
)

// DomainError 统一领域错误，携带 HTTP 状态码、稳定错误码及可选安全定位字段。
type DomainError struct {
	HTTPStatus int
	Code       string
	Field      string
	MemberPath string
}

func (e *DomainError) Error() string {
	return e.Code
}

// NewDomainError 构造通用领域错误。
func NewDomainError(status int, code string) *DomainError {
	return &DomainError{HTTPStatus: status, Code: code}
}

// NewFieldError 构造带安全字段定位的 422 校验错误（不回显用户输入内容）。
func NewFieldError(code, field string) *DomainError {
	return &DomainError{
		HTTPStatus: http.StatusUnprocessableEntity,
		Code:       code,
		Field:      field,
	}
}

// NewMemberPathError 构造带包成员路径定位的 422 校验错误。
func NewMemberPathError(code, memberPath string) *DomainError {
	return &DomainError{
		HTTPStatus: http.StatusUnprocessableEntity,
		Code:       code,
		MemberPath: memberPath,
	}
}

// AsDomainError 从错误链中提取 DomainError。
func AsDomainError(err error) (*DomainError, bool) {
	var de *DomainError
	if errors.As(err, &de) {
		return de, true
	}
	return nil, false
}

// DetailPayload 生成与 FastAPI HTTPException 100% 一致的 detail 载荷。
func (e *DomainError) DetailPayload() any {
	if e.Field != "" {
		return map[string]string{
			"code":  e.Code,
			"field": e.Field,
		}
	}
	if e.MemberPath != "" {
		return map[string]string{
			"code":        e.Code,
			"member_path": e.MemberPath,
		}
	}
	return e.Code
}

// FormatErrorCode 安全提取错误码文本。
func FormatErrorCode(err error, fallback string) string {
	if de, ok := AsDomainError(err); ok && de.Code != "" {
		return de.Code
	}
	if err != nil && err.Error() != "" {
		return fmt.Sprintf("%s", err.Error())
	}
	return fallback
}
