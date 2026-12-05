"""秘密集合绑定的业务用途枚举（对应 com.athena.common.SecretPurpose）。"""

from __future__ import annotations

from enum import StrEnum


class SecretPurpose(StrEnum):
    """用于构造不可跨用途复用的 AES-GCM AAD。"""

    HTTP_HEADERS = "http_headers"
    STDIO_ENVIRONMENT = "stdio_environment"
    LLM_API_KEY = "llm_api_key"
