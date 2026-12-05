package common

// SecretPurpose 秘密集合绑定的业务用途枚举，用于构造不可跨用途复用的 AES-GCM AAD。
type SecretPurpose string

const (
	SecretPurposeHTTPHeaders      SecretPurpose = "http_headers"
	SecretPurposeStdioEnvironment SecretPurpose = "stdio_environment"
	SecretPurposeLLMAPIKey        SecretPurpose = "llm_api_key"
)

func (p SecretPurpose) Value() string {
	return string(p)
}

// SecretCipherError 秘密封装、密钥配置或解封失败异常（仅包含固定安全错误码，绝不泄露密钥或明文）。
type SecretCipherError struct {
	Code  string
	Cause error
}

func NewSecretCipherError(code string, cause error) *SecretCipherError {
	return &SecretCipherError{Code: code, Cause: cause}
}

func (e *SecretCipherError) Error() string {
	if e == nil {
		return ""
	}
	return e.Code
}

func (e *SecretCipherError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.Cause
}
