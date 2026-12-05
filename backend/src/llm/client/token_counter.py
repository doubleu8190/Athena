"""基于 tiktoken 的 Token 计数器（对应 TokenCounter.java，离线环境自动降级估算）。"""

from __future__ import annotations

import tiktoken


class TokenCounter:
    """按编码名称缓存 tiktoken 编码器并计算文本 Token 占用；离线无法下载词表时回退保守估算。"""

    def __init__(self, default_encoding: str = "cl100k_base") -> None:
        self._default_encoding = default_encoding
        self._encodings: dict[str, tiktoken.Encoding | None] = {}

    def count_tokens(self, text: str | None, encoding_name: str | None = None) -> int:
        if not text:
            return 0
        name = (encoding_name or self._default_encoding).strip() or self._default_encoding
        if name not in self._encodings:
            try:
                self._encodings[name] = tiktoken.get_encoding(name)
            except Exception:
                try:
                    self._encodings[name] = tiktoken.get_encoding("cl100k_base")
                except Exception:
                    self._encodings[name] = None
        enc = self._encodings[name]
        if enc is None:
            return max(1, (len(text.encode("utf-8")) + 2) // 3)
        return len(enc.encode_ordinary(text))
