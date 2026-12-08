"""AES-256-GCM 秘密封装器（对应 com.athena.security.crypto.SecretCipher）。"""

from __future__ import annotations

import base64
import json
import os
import secrets
from collections.abc import Mapping
from dataclasses import dataclass

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from common.secret_cipher_exception import SecretCipherException
from common.secret_purpose import SecretPurpose


@dataclass(frozen=True, slots=True)
class SealedSecrets:
    ciphertext: bytes
    nonce: bytes
    key_version: int


class SecretCipher:
    """为 MCP 凭据与 LLM API Key 提供 12 字节随机 Nonce + 用途绑定 AAD 的 AES-256-GCM 封装。"""

    MAX_SECRET_BYTES = 16 * 1024
    KEY_BYTES = 32
    NONCE_BYTES = 12

    def __init__(self, key: bytes, key_version: int) -> None:
        if not isinstance(key, (bytes, bytearray)) or len(key) != self.KEY_BYTES or key_version < 1:
            raise SecretCipherException("mcp_secret_key_invalid")
        self._aesgcm = AESGCM(bytes(key))
        self._key_version = key_version

    @classmethod
    def from_encoded_key(cls, encoded_key: str | None, key_version: int) -> SecretCipher:
        if not encoded_key or not encoded_key.strip():
            raise SecretCipherException("mcp_secret_key_missing")
        if key_version < 1:
            raise SecretCipherException("mcp_secret_key_invalid")
        try:
            decoded = base64.b64decode(encoded_key.strip(), validate=True)
        except Exception as exc:
            raise SecretCipherException("mcp_secret_key_invalid") from exc
        return cls(decoded, key_version)

    @classmethod
    def from_environment(cls) -> SecretCipher:
        encoded = os.environ.get("ATHENA_MCP_SECRET_KEY", "")
        raw_ver = os.environ.get("ATHENA_MCP_SECRET_KEY_VERSION", "1")
        if not encoded:
            raise SecretCipherException("mcp_secret_key_missing")
        try:
            version = int(raw_ver.strip()) if raw_ver.strip() else 1
        except ValueError as exc:
            raise SecretCipherException("mcp_secret_key_invalid") from exc
        return cls.from_encoded_key(encoded, version)

    @property
    def key_version(self) -> int:
        return self._key_version

    def seal(
        self,
        owner_id: str,
        purpose: SecretPurpose,
        values: Mapping[str, str],
    ) -> SealedSecrets:
        if not owner_id or purpose is None or values is None:
            raise SecretCipherException("mcp_secret_payload_invalid")
        sorted_map: dict[str, str] = {}
        for k in sorted(values.keys()):
            v = values[k]
            if not isinstance(k, str) or not isinstance(v, str) or "\x00" in k or "\x00" in v:
                raise SecretCipherException("mcp_secret_payload_invalid")
            sorted_map[k] = v
        plaintext = json.dumps(
            sorted_map, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
        if len(plaintext) > self.MAX_SECRET_BYTES:
            raise SecretCipherException("mcp_secret_payload_invalid")
        nonce = secrets.token_bytes(self.NONCE_BYTES)
        aad = self._associated_data(owner_id, purpose, self._key_version)
        try:
            ciphertext = self._aesgcm.encrypt(nonce, plaintext, aad)
        except Exception as exc:
            raise SecretCipherException("mcp_secret_payload_invalid") from exc
        return SealedSecrets(ciphertext=ciphertext, nonce=nonce, key_version=self._key_version)

    def open(
        self,
        owner_id: str,
        purpose: SecretPurpose,
        ciphertext: bytes,
        nonce: bytes,
        key_version: int,
    ) -> dict[str, str]:
        if (
            not owner_id
            or purpose is None
            or not ciphertext
            or not nonce
            or key_version != self._key_version
            or len(nonce) != self.NONCE_BYTES
        ):
            raise SecretCipherException("mcp_secret_decrypt_failed")
        aad = self._associated_data(owner_id, purpose, key_version)
        try:
            plaintext = self._aesgcm.decrypt(nonce, ciphertext, aad)
            if len(plaintext) > self.MAX_SECRET_BYTES:
                raise SecretCipherException("mcp_secret_decrypt_failed")
            parsed = json.loads(plaintext.decode("utf-8"))
        except SecretCipherException:
            raise
        except Exception as exc:
            raise SecretCipherException("mcp_secret_decrypt_failed") from exc
        if not isinstance(parsed, dict) or any(
            not isinstance(k, str) or not isinstance(v, str) for k, v in parsed.items()
        ):
            raise SecretCipherException("mcp_secret_decrypt_failed")
        return dict(parsed)

    @staticmethod
    def _associated_data(owner_id: str, purpose: SecretPurpose, key_version: int) -> bytes:
        return f"athena:mcp-secret:{owner_id}:{purpose.value}:{key_version}".encode()
