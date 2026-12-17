"""无状态多 API Key 鉴权与进程内滑动窗口限流。"""

from __future__ import annotations

import hmac
import logging
import threading
import time
from collections import OrderedDict, deque

from fastapi import Request

from athena_ocr.config import OcrSettings
from athena_ocr.schemas import OcrApiError

logger = logging.getLogger(__name__)


def _extract_api_key(request: Request) -> str | None:
    auth_header = request.headers.get("authorization", "").strip()
    if auth_header.lower().startswith("bearer "):
        token = auth_header[7:].strip()
        if token:
            return token
    x_api_key = request.headers.get("x-api-key", "").strip()
    return x_api_key or None


class SlidingWindowRateLimiter:
    """线程安全的进程内滑动窗口限流器（按最近活跃时间有序，自动清理过期桶并限制最大桶数）。"""

    def __init__(
        self,
        limit_per_minute: int,
        *,
        window_seconds: float = 60.0,
        max_buckets: int = 10_000,
        eviction_log_interval_seconds: float = 60.0,
    ) -> None:
        if window_seconds <= 0:
            raise ValueError("window_seconds must be positive")
        self._limit = limit_per_minute
        self._window_seconds = window_seconds
        self._max_buckets = max(1, max_buckets)
        self._eviction_log_interval_seconds = max(0.0, eviction_log_interval_seconds)
        self._lock = threading.Lock()
        self._buckets: OrderedDict[str, deque[float]] = OrderedDict()
        self._evicted_bucket_count = 0
        self._evicted_since_last_log = 0
        self._last_eviction_log_at: float | None = None

    @property
    def bucket_count(self) -> int:
        with self._lock:
            return len(self._buckets)

    @property
    def evicted_bucket_count(self) -> int:
        with self._lock:
            return self._evicted_bucket_count

    def _purge_expired_locked(self, cutoff: float) -> None:
        # OrderedDict 按最近活跃时间升序排列，头部桶的最后时间戳 <= cutoff 即已完全过期
        while self._buckets:
            _, oldest_bucket = next(iter(self._buckets.items()))
            if not oldest_bucket or oldest_bucket[-1] <= cutoff:
                self._buckets.popitem(last=False)
            else:
                break

    def check_and_record(self, identity: str) -> None:
        if self._limit <= 0:
            return
        now = time.monotonic()
        cutoff = now - self._window_seconds
        eviction_log_payload: tuple[int, int] | None = None
        with self._lock:
            self._purge_expired_locked(cutoff)

            bucket = self._buckets.get(identity)
            if bucket is None:
                evicted = 0
                while len(self._buckets) >= self._max_buckets:
                    self._buckets.popitem(last=False)
                    evicted += 1
                if evicted > 0:
                    self._evicted_bucket_count += evicted
                    self._evicted_since_last_log += evicted
                    if (
                        self._last_eviction_log_at is None
                        or (now - self._last_eviction_log_at)
                        >= self._eviction_log_interval_seconds
                    ):
                        eviction_log_payload = (
                            self._evicted_since_last_log,
                            self._evicted_bucket_count,
                        )
                        self._evicted_since_last_log = 0
                        self._last_eviction_log_at = now
                bucket = deque()
                self._buckets[identity] = bucket
            else:
                while bucket and bucket[0] <= cutoff:
                    bucket.popleft()

            if len(bucket) >= self._limit:
                raise OcrApiError(429, "ocr_rate_limited", "请求过于频繁，请稍后重试")
            bucket.append(now)
            self._buckets.move_to_end(identity)

        if eviction_log_payload is not None:
            evicted_batch, total_evicted = eviction_log_payload
            logger.warning(
                "ocr_rate_limiter_bucket_evicted evicted=%d total_evicted=%d max_buckets=%d",
                evicted_batch,
                total_evicted,
                self._max_buckets,
            )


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
