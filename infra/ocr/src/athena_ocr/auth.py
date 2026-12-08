"""无状态多 API Key 鉴权与进程内滑动窗口限流。"""

from __future__ import annotations

import hmac
import threading
import time
from collections import deque

from fastapi import Request

from athena_ocr.config import OcrSettings
from athena_ocr.schemas import OcrApiError


def _extract_api_key(request: Request) -> str | None:
    auth_header = request.headers.get("authorization", "").strip()
    if auth_header.lower().startswith("bearer "):
        token = auth_header[7:].strip()
        if token:
            return token
    x_api_key = request.headers.get("x-api-key", "").strip()
    return x_api_key or None


class SlidingWindowRateLimiter:
    """线程安全的进程内 60 秒滑动窗口限流器。"""

    def __init__(self, limit_per_minute: int) -> None:
        self._limit = limit_per_minute
        self._window_seconds = 60.0
        self._lock = threading.Lock()
        self._buckets: dict[str, deque[float]] = {}

    def check_and_record(self, identity: str) -> None:
        if self._limit <= 0:
            return
        now = time.monotonic()
        cutoff = now - self._window_seconds
        with self._lock:
            bucket = self._buckets.setdefault(identity, deque())
            while bucket and bucket[0] <= cutoff:
                bucket.popleft()
            if len(bucket) >= self._limit:
                raise OcrApiError(429, "ocr_rate_limited", "请求过于频繁，请稍后重试")
            bucket.append(now)


def verify_api_key_and_rate_limit(
    request: Request,
    settings: OcrSettings,
    limiter: SlidingWindowRateLimiter,
) -> str:
    """校验 API Key（若已配置）并执行每分钟限流检查，返回调用方标识。"""
    provided_key = _extract_api_key(request)
    matched_index: int | None = None

    if settings.api_keys:
        if not provided_key:
            raise OcrApiError(401, "ocr_unauthorized", "缺少有效的 API Key")
        for idx, expected_key in enumerate(settings.api_keys):
            if hmac.compare_digest(provided_key, expected_key):
                matched_index = idx
                break
        if matched_index is None:
            raise OcrApiError(401, "ocr_unauthorized", "无效的 API Key")

    identity = (
        f"key:{matched_index}"
        if matched_index is not None
        else f"ip:{request.client.host if request.client else 'unknown'}"
    )
    limiter.check_and_record(identity)
    return identity
