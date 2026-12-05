package config

import (
	"errors"
	"strings"
)

// ValidateGuardrails 对应 AthenaGuardrailValidator，启动期 Fail-Fast 校验生产环境安全护栏。
func ValidateGuardrails(props *AthenaProperties) error {
	if props == nil || !props.Guardrails.Enabled || !props.IsProduction() {
		return nil
	}

	if props.AuthMockEnabled {
		return errors.New("auth_mock_forbidden_in_production")
	}

	if strings.TrimSpace(props.Redis.URL) == "" {
		return errors.New("redis_required_in_production")
	}

	if props.Feishu.Enabled {
		if strings.TrimSpace(props.Feishu.AppID) == "" ||
			strings.TrimSpace(props.Feishu.AppSecret) == "" ||
			strings.TrimSpace(props.Feishu.RedirectURI) == "" {
			return errors.New("feishu_config_incomplete_in_production")
		}
		if !props.CookieSecure {
			return errors.New("cookie_secure_required_in_production")
		}
	}

	sandboxMode := strings.TrimSpace(props.Sandbox.Mode)
	if !strings.EqualFold(sandboxMode, "remote") {
		return errors.New("sandbox_remote_required_in_production")
	}
	if strings.TrimSpace(props.Sandbox.Endpoint) == "" ||
		strings.TrimSpace(props.Sandbox.AuthToken) == "" {
		return errors.New("sandbox_config_incomplete_in_production")
	}

	return nil
}
