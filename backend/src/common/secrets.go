package common

import "errors"

// MaxSecretBytes 为单个加密凭据 JSON 明文的最大允许字节数（16 KiB）。
const MaxSecretBytes = 16 * 1024

// SecretPurpose 区分不同业务用途的密文，用于构造不可跨用途复用的 AAD。
type SecretPurpose string

const (
	SecretPurposeHTTPHeaders      SecretPurpose = "http_headers"
	SecretPurposeStdioEnvironment SecretPurpose = "stdio_environment"
	SecretPurposeLLMAPIKey        SecretPurpose = "llm_api_key"
)

// Valid 判断 SecretPurpose 是否为受支持的合法用途。
func (p SecretPurpose) Valid() bool {
	switch p {
	case SecretPurposeHTTPHeaders, SecretPurposeStdioEnvironment, SecretPurposeLLMAPIKey:
		return true
	default:
		return false
	}
}

// 统一秘密加解密稳定错误码，避免泄露密钥或密文细节。
var (
	ErrSecretKeyMissing     = errors.New("mcp_secret_key_missing")
	ErrSecretKeyInvalid     = errors.New("mcp_secret_key_invalid")
	ErrSecretPayloadInvalid = errors.New("mcp_secret_payload_invalid")
	ErrSecretDecryptFailed  = errors.New("mcp_secret_decrypt_failed")
)
