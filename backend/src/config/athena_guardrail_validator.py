"""启动期生产安全护栏校验器（对应 com.athena.config.AthenaGuardrailValidator）。"""

from __future__ import annotations

from config.athena_properties import AthenaProperties


class AthenaGuardrailValidator:
    """Fail-Fast 校验生产环境关键密钥、Redis、飞书与远程沙盒安全护栏。"""

    def __init__(self, properties: AthenaProperties) -> None:
        self._properties = properties

    def validate(self) -> None:
        if not self._properties.guardrails.enabled or not self._properties.is_production:
            return
        if self._properties.auth_mock_enabled:
            raise RuntimeError("auth_mock_forbidden_in_production")
        if not self._properties.redis.url.strip():
            raise RuntimeError("redis_required_in_production")
        if self._properties.feishu.enabled:
            if (
                not self._properties.feishu.app_id.strip()
                or not self._properties.feishu.app_secret.strip()
                or not self._properties.feishu.redirect_uri.strip()
            ):
                raise RuntimeError("feishu_config_incomplete_in_production")
            if not self._properties.cookie_secure:
                raise RuntimeError("cookie_secure_required_in_production")
        if self._properties.sandbox.mode.strip().lower() != "remote":
            raise RuntimeError("sandbox_remote_required_in_production")
        if (
            not self._properties.sandbox.endpoint.strip()
            or not self._properties.sandbox.auth_token.strip()
        ):
            raise RuntimeError("sandbox_config_incomplete_in_production")
