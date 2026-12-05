"""秘密封装、密钥配置或解封失败异常（对应 com.athena.common.SecretCipherException）。"""

from __future__ import annotations


class SecretCipherException(RuntimeError):
    """异常消息仅包含固定安全错误码，绝不泄露密钥或明文。"""

    def __init__(self, code: str) -> None:
        self.code = code
        super().__init__(code)
