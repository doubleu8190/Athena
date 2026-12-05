"""通用哈希摘要工具类（对应 com.athena.common.Hashes）。"""

from __future__ import annotations

import hashlib
from typing import BinaryIO


class Hashes:
    """统一收口 SHA-256 小写十六进制计算。"""

    STREAM_BUFFER_SIZE = 128 * 1024

    @staticmethod
    def sha256_hex(data: bytes | str) -> str:
        """对字节数组或 UTF-8 字符串计算 SHA-256 小写十六进制摘要。"""
        if isinstance(data, str):
            raw = data.encode("utf-8")
        elif isinstance(data, (bytes, bytearray)):
            raw = bytes(data)
        else:
            raise ValueError("data_null")
        return hashlib.sha256(raw).hexdigest()

    @classmethod
    def sha256_hex_stream(cls, stream: BinaryIO) -> str:
        """分块读取输入流计算 SHA-256 小写十六进制摘要，避免大文件一次性加载进内存。"""
        digest = hashlib.sha256()
        while True:
            chunk = stream.read(cls.STREAM_BUFFER_SIZE)
            if not chunk:
                break
            digest.update(chunk)
        return digest.hexdigest()
