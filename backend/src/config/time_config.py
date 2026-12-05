"""统一 UTC 时钟配置（对应 com.athena.config.TimeConfig）。"""

from __future__ import annotations

from datetime import UTC, datetime


class TimeConfig:
    """提供统一 UTC 当前时间与时区规范化方法。"""

    @staticmethod
    def utc_now() -> datetime:
        return datetime.now(UTC)

    @staticmethod
    def as_utc(dt: datetime) -> datetime:
        if dt.tzinfo is None:
            return dt.replace(tzinfo=UTC)
        return dt.astimezone(UTC)
