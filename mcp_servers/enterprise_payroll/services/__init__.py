"""企业薪酬异常核查服务层公共辅助函数。"""

from __future__ import annotations

from datetime import datetime


def cents_to_yuan(cents: int | None) -> float | None:
    if cents is None:
        return None
    return round(cents / 100.0, 2)


def yuan_to_cents(yuan: float | None) -> int | None:
    if yuan is None:
        return None
    return int(round(yuan * 100))


def pct_change(curr_cents: int, prev_cents: int | None) -> float | None:
    """分母缺失或为 0 时返回 None，避免伪造百分比。"""
    if prev_cents is None or prev_cents == 0:
        return None
    return round(((curr_cents - prev_cents) / abs(prev_cents)) * 100.0, 2)


def normalize_iso_bound(value: str | None, *, field: str) -> str | None:
    if value is None:
        return None
    cleaned = value.strip()
    if not cleaned:
        return None
    try:
        datetime.fromisoformat(cleaned.replace("Z", "+00:00"))
    except ValueError as exc:
        from mcp_servers.enterprise_payroll.errors import ErrorCode, PayrollError

        raise PayrollError(
            ErrorCode.INVALID_PARAMETER,
            f"{field} 不是有效的 ISO-8601 时间字符串：{cleaned}",
            {"field": field, "value": cleaned},
        ) from exc
    return cleaned
