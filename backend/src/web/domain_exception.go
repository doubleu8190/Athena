package web

import "net/http"

// DomainError 统一领域业务异常（映射为约定 HTTP 状态码与稳定错误码 detail）。
type DomainError struct {
	Status     int
	Code       string
	Field      string
	MemberPath string
}

func NewDomainError(status int, code string) *DomainError {
	return &DomainError{Status: status, Code: code}
}

func NewFieldDomainError(status int, code, field, memberPath string) *DomainError {
	return &DomainError{
		Status:     status,
		Code:       code,
		Field:      field,
		MemberPath: memberPath,
	}
}

func (e *DomainError) Error() string {
	if e == nil {
		return ""
	}
	return e.Code
}

func ErrBadRequest(code string) *DomainError {
	return NewDomainError(http.StatusBadRequest, code)
}

func ErrUnauthorized(code string) *DomainError {
	return NewDomainError(http.StatusUnauthorized, code)
}

func ErrForbidden(code string) *DomainError {
	return NewDomainError(http.StatusForbidden, code)
}

func ErrNotFound(code string) *DomainError {
	return NewDomainError(http.StatusNotFound, code)
}

func ErrConflict(code string) *DomainError {
	return NewDomainError(http.StatusConflict, code)
}

func ErrUnprocessable(code string) *DomainError {
	return NewDomainError(http.StatusUnprocessableEntity, code)
}

func ErrTooManyRequests(code string) *DomainError {
	return NewDomainError(http.StatusTooManyRequests, code)
}

func ErrServiceUnavailable(code string) *DomainError {
	return NewDomainError(http.StatusServiceUnavailable, code)
}
