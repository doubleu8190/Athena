"""SlidingWindowRateLimiter 过期桶清理与容量上限单元测试。"""

from __future__ import annotations

import logging

import pytest

from athena_ocr import auth
from athena_ocr.auth import SlidingWindowRateLimiter
from athena_ocr.schemas import OcrApiError


def test_purges_expired_buckets_automatically(monkeypatch: pytest.MonkeyPatch) -> None:
    clock = [100.0]
    monkeypatch.setattr(auth.time, "monotonic", lambda: clock[0])

    limiter = SlidingWindowRateLimiter(limit_per_minute=2, window_seconds=60.0)
    limiter.check_and_record("ip:10.0.0.1")
    limiter.check_and_record("ip:10.0.0.2")
    assert limiter.bucket_count == 2

    # 推进时间超过窗口后，新请求应顺带清理已过期的旧桶
    clock[0] = 161.0
    limiter.check_and_record("ip:10.0.0.3")
    assert limiter.bucket_count == 1


def test_evicts_least_recently_active_bucket_at_max_capacity(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    clock = [10.0]
    monkeypatch.setattr(auth.time, "monotonic", lambda: clock[0])

    limiter = SlidingWindowRateLimiter(
        limit_per_minute=2, window_seconds=60.0, max_buckets=2
    )
    limiter.check_and_record("ip:1")
    clock[0] = 11.0
    limiter.check_and_record("ip:2")
    # 再次访问 ip:1，使其成为最近活跃桶，ip:2 变为最久未活跃桶
    clock[0] = 12.0
    limiter.check_and_record("ip:1")
    assert limiter.bucket_count == 2

    # 插入 ip:3 时应淘汰 ip:2，保留 ip:1 的限流计数
    clock[0] = 13.0
    limiter.check_and_record("ip:3")
    assert limiter.bucket_count == 2
    assert limiter.evicted_bucket_count == 1

    with pytest.raises(OcrApiError) as exc_info:
        limiter.check_and_record("ip:1")
    assert exc_info.value.status_code == 429
    assert exc_info.value.code == "ocr_rate_limited"


def test_non_positive_limit_disables_rate_limiting() -> None:
    limiter = SlidingWindowRateLimiter(limit_per_minute=0)
    for idx in range(5):
        limiter.check_and_record(f"ip:{idx}")
    assert limiter.bucket_count == 0


def test_rate_limited_requests_do_not_break_expiration_order(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    clock = [10.0]
    monkeypatch.setattr(auth.time, "monotonic", lambda: clock[0])

    limiter = SlidingWindowRateLimiter(limit_per_minute=1, window_seconds=60.0)
    limiter.check_and_record("ip:1")

    clock[0] = 40.0
    limiter.check_and_record("ip:2")

    # ip:1 触发 429 时不应刷新其在 OrderedDict 中的活跃位置
    clock[0] = 50.0
    with pytest.raises(OcrApiError) as exc_info:
        limiter.check_and_record("ip:1")
    assert exc_info.value.status_code == 429

    # t=71 时 ip:1 已过期（10 <= 11），ip:2 未过期（40 > 11），新请求应清理 ip:1 并仅保留 ip:2 与 ip:3
    clock[0] = 71.0
    limiter.check_and_record("ip:3")
    assert limiter.bucket_count == 2


def test_eviction_counter_and_throttled_warning_log(
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    clock = [10.0]
    monkeypatch.setattr(auth.time, "monotonic", lambda: clock[0])

    limiter = SlidingWindowRateLimiter(
        limit_per_minute=2,
        window_seconds=60.0,
        max_buckets=2,
        eviction_log_interval_seconds=30.0,
    )
    with caplog.at_level(logging.WARNING, logger="athena_ocr.auth"):
        limiter.check_and_record("ip:1")
        limiter.check_and_record("ip:2")

        # 第一次触及上限驱逐 ip:1，应记录第 1 条告警日志
        clock[0] = 11.0
        limiter.check_and_record("ip:3")
        # 节流窗口内再次驱逐 ip:2，计数累加但不重复输出日志
        clock[0] = 12.0
        limiter.check_and_record("ip:4")

        assert limiter.evicted_bucket_count == 2
        assert len(caplog.records) == 1
        assert "evicted=1 total_evicted=1 max_buckets=2" in caplog.records[0].message

        # 超过节流间隔（>= 30s）但仍在限流窗口（< 60s）内再次驱逐，应输出第 2 条日志且携带累计批次数
        clock[0] = 42.0
        limiter.check_and_record("ip:5")
        assert limiter.evicted_bucket_count == 3
        assert len(caplog.records) == 2
        assert "evicted=2 total_evicted=3 max_buckets=2" in caplog.records[1].message

        # 推进时间超过窗口期，过期清理不计入容量驱逐次数
        clock[0] = 105.0
        limiter.check_and_record("ip:6")
        assert limiter.bucket_count == 1
        assert limiter.evicted_bucket_count == 3


@pytest.mark.parametrize("invalid_window", [0, 0.0, -1, -0.5])
def test_non_positive_window_seconds_raises_value_error(invalid_window: float) -> None:
    with pytest.raises(ValueError, match="window_seconds must be positive"):
        SlidingWindowRateLimiter(limit_per_minute=10, window_seconds=invalid_window)
