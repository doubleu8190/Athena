"""基于 Argon2id 的密码哈希实现（对应 com.athena.security.crypto.Argon2PasswordHasher）。"""

from __future__ import annotations

from pwdlib import PasswordHash
from pwdlib.hashers.argon2 import Argon2Hasher


class Argon2PasswordHasher:
    """使用 Argon2id 对本地应急管理员或测试账号密码进行哈希与恒定时间校验。"""

    def __init__(self) -> None:
        self._hasher = PasswordHash((Argon2Hasher(),))
        # 未知账号校验使用的固定哈希，防止通过响应耗时差异枚举注册邮箱。
        self._dummy_hash = self._hasher.hash("athena-login-timing-equalizer-not-a-real-password")

    @property
    def dummy_hash(self) -> str:
        return self._dummy_hash

    def hash_password(self, password: str) -> str:
        if password is None:
            raise ValueError("password_null")
        return self._hasher.hash(password)

    def verify_password(self, password: str | None, password_hash: str | None) -> bool:
        if not password or not password_hash:
            return False
        try:
            return bool(self._hasher.verify(password, password_hash))
        except Exception:
            return False
