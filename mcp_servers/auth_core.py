"""公共鉴权、请求级身份上下文、HMAC-SHA256 网关验签与递归脱敏底座。"""

from __future__ import annotations

import hashlib
import hmac
import json
import sqlite3
import time
from collections.abc import Callable
from contextvars import ContextVar, Token
from typing import Any

HEADER_OPERATOR_ID = "X-Athena-Operator-Id"
HEADER_TIMESTAMP = "X-Athena-Timestamp"
HEADER_SIGNATURE = "X-Athena-Signature"
HEADER_IDEMPOTENCY_KEY = "X-Idempotency-Key"
DEFAULT_TIMESTAMP_WINDOW_SECONDS = 300

SENSITIVE_KEY_EXACT = frozenset(
    {
        "bank_account",
        "bank_account_number",
        "bank_account_hash",
        "bank_card",
        "id_card",
        "id_card_number",
        "phone",
        "mobile",
        "email",
        "address",
        "home_address",
    }
)
ALLOWED_SENSITIVE_KEY_EXACT = frozenset(
    {"bank_account_last4", "bank_account_changed_flag"}
)

_REQUEST_OPERATOR_ID: ContextVar[str | None] = ContextVar(
    "mcp_request_operator_id", default=None
)
_REQUEST_IDEMPOTENCY_KEY: ContextVar[str | None] = ContextVar(
    "mcp_request_idempotency_key", default=None
)


class SignatureVerificationError(ValueError):
    """HMAC 网关操作人签名校验失败。"""


def set_request_operator(operator_id: str) -> Token[str | None]:
    return _REQUEST_OPERATOR_ID.set(operator_id)


def reset_request_operator(token: Token[str | None]) -> None:
    _REQUEST_OPERATOR_ID.reset(token)


def get_request_operator() -> str | None:
    value = _REQUEST_OPERATOR_ID.get()
    if value is None:
        return None
    stripped = value.strip()
    return stripped or None


def set_request_idempotency_key(idempotency_key: str | None) -> Token[str | None]:
    return _REQUEST_IDEMPOTENCY_KEY.set(idempotency_key)


def reset_request_idempotency_key(token: Token[str | None]) -> None:
    _REQUEST_IDEMPOTENCY_KEY.reset(token)


def get_request_idempotency_key() -> str | None:
    value = _REQUEST_IDEMPOTENCY_KEY.get()
    if value is None:
        return None
    stripped = value.strip()
    return stripped or None


def resolve_effective_operator(
    provided_operator_id: str | None,
    *,
    bound_operator: str | None = None,
) -> tuple[str | None, str | None]:
    """解析生效操作人与期望强绑定身份（优先级：请求级验签身份 > 进程 bound_operator）。"""
    trusted = get_request_operator() or (
        bound_operator.strip() if bound_operator and bound_operator.strip() else None
    )
    provided = (provided_operator_id or "").strip() or None
    if trusted is not None:
        if provided is not None and provided != trusted:
            return provided, trusted
        return trusted, trusted
    return provided, None


def _signature_payload(
    *, operator_id: str, timestamp: int, method: str, route_path: str
) -> bytes:
    normalized_path = (route_path or "/").strip() or "/"
    if not normalized_path.startswith("/"):
        normalized_path = "/" + normalized_path
    return f"{timestamp}:{operator_id}:{method.upper()}:{normalized_path}".encode(
        "utf-8"
    )


def compute_operator_signature(
    secret: str,
    *,
    operator_id: str,
    timestamp: int,
    method: str,
    route_path: str,
) -> str:
    if not secret or not secret.strip():
        raise ValueError("identity_signing_secret 不能为空")
    payload = _signature_payload(
        operator_id=operator_id,
        timestamp=timestamp,
        method=method,
        route_path=route_path,
    )
    return hmac.new(secret.encode("utf-8"), payload, hashlib.sha256).hexdigest()


def verify_operator_signature(
    secret: str,
    *,
    operator_id: str | None,
    timestamp_raw: str | None,
    signature: str | None,
    method: str,
    route_path: str,
    window_seconds: int = DEFAULT_TIMESTAMP_WINDOW_SECONDS,
    now_ts: int | None = None,
) -> str:
    op_id = (operator_id or "").strip()
    ts_text = (timestamp_raw or "").strip()
    sig = (signature or "").strip().lower()
    if not op_id:
        raise SignatureVerificationError(f"缺少请求头 {HEADER_OPERATOR_ID}")
    if not ts_text:
        raise SignatureVerificationError(f"缺少请求头 {HEADER_TIMESTAMP}")
    if not sig:
        raise SignatureVerificationError(f"缺少请求头 {HEADER_SIGNATURE}")
    try:
        timestamp = int(ts_text)
    except ValueError as exc:
        raise SignatureVerificationError(
            f"{HEADER_TIMESTAMP} 须为整数 Unix 秒"
        ) from exc

    current_ts = int(time.time()) if now_ts is None else int(now_ts)
    if abs(current_ts - timestamp) > window_seconds:
        raise SignatureVerificationError("操作人签名时间戳已过期或超出允许窗口")

    expected = compute_operator_signature(
        secret,
        operator_id=op_id,
        timestamp=timestamp,
        method=method,
        route_path=route_path,
    )
    if not hmac.compare_digest(sig, expected):
        raise SignatureVerificationError("操作人签名校验失败")
    return op_id


def verify_employee_row(
    conn: sqlite3.Connection,
    *,
    operator_id: str | None,
    allowed_roles: set[str] | frozenset[str] | tuple[str, ...],
    bound_operator: str | None,
    raise_error: Callable[[str, str, dict[str, Any]], None],
) -> tuple[sqlite3.Row, frozenset[str]]:
    """统一校验操作人强绑定、防伪造、存在性、在职状态与 RBAC 角色交集。"""
    effective_op, trusted_op = resolve_effective_operator(
        operator_id, bound_operator=bound_operator
    )
    if not effective_op:
        raise_error(
            "INVALID_PARAMETER", "operator_id 不能为空。", {"field": "operator_id"}
        )

    assert effective_op is not None
    if trusted_op is not None and effective_op != trusted_op:
        raise_error(
            "OPERATOR_MISMATCH",
            f"当前请求已绑定操作人 {trusted_op}，拒绝使用 {effective_op} 调用。",
            {"bound_operator": trusted_op, "provided_operator": effective_op},
        )

    row = conn.execute(
        "SELECT * FROM employees WHERE employee_id = ?",
        (effective_op,),
    ).fetchone()
    if row is None:
        raise_error(
            "OPERATOR_NOT_FOUND",
            f"员工工号 {effective_op} 不存在。",
            {"operator_id": effective_op},
        )
    if row["employment_status"] != "ACTIVE":
        raise_error(
            "OPERATOR_INACTIVE",
            f"员工 {effective_op} 当前状态为 {row['employment_status']}，无权操作。",
            {
                "operator_id": effective_op,
                "employment_status": row["employment_status"],
            },
        )

    roles = frozenset(json.loads(row["roles_json"]))
    allowed_set = frozenset(allowed_roles)
    if allowed_set and roles.isdisjoint(allowed_set):
        raise_error(
            "PERMISSION_DENIED",
            f"员工 {effective_op}（角色 {sorted(roles)}）无权执行此操作，所需角色：{sorted(allowed_set)}。",
            {
                "operator_id": effective_op,
                "operator_roles": sorted(roles),
                "required_roles": sorted(allowed_set),
            },
        )
    return row, roles


def expand_department_subtree(
    conn: sqlite3.Connection,
    root_dept_ids: frozenset[str],
    *,
    require_exists: bool = False,
    on_missing: Callable[[str], None] | None = None,
) -> frozenset[str]:
    """展开部门树，返回给定根部门集合及其全部下属子部门 ID。"""
    if not root_dept_ids:
        return frozenset()
    all_depts = conn.execute(
        "SELECT department_id, parent_department_id FROM departments"
    ).fetchall()
    children_map: dict[str, list[str]] = {}
    existing: set[str] = set()
    for row in all_depts:
        dept_id = row["department_id"]
        existing.add(dept_id)
        parent = row["parent_department_id"]
        if parent:
            children_map.setdefault(parent, []).append(dept_id)

    if require_exists and on_missing is not None:
        for root_id in sorted(root_dept_ids):
            if root_id not in existing:
                on_missing(root_id)

    result = set(root_dept_ids)
    queue = list(root_dept_ids)
    while queue:
        curr = queue.pop(0)
        for child in children_map.get(curr, []):
            if child not in result:
                result.add(child)
                queue.append(child)
    return frozenset(result)


def sanitize_sensitive_payload(
    value: Any,
    *,
    pseudonymize_employee_id: bool = False,
    mask_employee_id_fn: Callable[[str], str] | None = None,
    redact_employee_name: bool = False,
    phone_mask_fn: Callable[[str], str | None] | None = None,
    email_mask_fn: Callable[[str], str | None] | None = None,
) -> Any:
    """递归脱敏字典/列表中的敏感字段，并支持按角色假名化员工标识。"""
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for k, v in value.items():
            key_lower = k.lower()
            if key_lower in ALLOWED_SENSITIVE_KEY_EXACT:
                sanitized[k] = v
                continue
            if (
                key_lower in ("phone", "mobile")
                and phone_mask_fn is not None
                and isinstance(v, str)
            ):
                sanitized[k] = phone_mask_fn(v)
                continue
            if (
                key_lower == "email"
                and email_mask_fn is not None
                and isinstance(v, str)
            ):
                sanitized[k] = email_mask_fn(v)
                continue
            if key_lower in SENSITIVE_KEY_EXACT or (
                "bank" in key_lower
                and "last4" not in key_lower
                and "changed" not in key_lower
            ):
                sanitized[k] = "***REDACTED***"
                continue
            if pseudonymize_employee_id and mask_employee_id_fn is not None:
                if key_lower == "employee_id" and isinstance(v, str):
                    sanitized[k] = mask_employee_id_fn(v)
                    continue
                if key_lower == "employee_ids" and isinstance(v, list):
                    sanitized[k] = [
                        mask_employee_id_fn(item) if isinstance(item, str) else item
                        for item in v
                    ]
                    continue
            if (
                redact_employee_name
                and key_lower in ("employee_name", "name")
                and isinstance(v, str)
            ):
                sanitized[k] = None
                continue
            sanitized[k] = sanitize_sensitive_payload(
                v,
                pseudonymize_employee_id=pseudonymize_employee_id,
                mask_employee_id_fn=mask_employee_id_fn,
                redact_employee_name=redact_employee_name,
                phone_mask_fn=phone_mask_fn,
                email_mask_fn=email_mask_fn,
            )
        return sanitized
    if isinstance(value, list):
        return [
            sanitize_sensitive_payload(
                item,
                pseudonymize_employee_id=pseudonymize_employee_id,
                mask_employee_id_fn=mask_employee_id_fn,
                redact_employee_name=redact_employee_name,
                phone_mask_fn=phone_mask_fn,
                email_mask_fn=email_mask_fn,
            )
            for item in value
        ]
    return value


__all__ = [
    "ALLOWED_SENSITIVE_KEY_EXACT",
    "DEFAULT_TIMESTAMP_WINDOW_SECONDS",
    "HEADER_IDEMPOTENCY_KEY",
    "HEADER_OPERATOR_ID",
    "HEADER_SIGNATURE",
    "HEADER_TIMESTAMP",
    "SENSITIVE_KEY_EXACT",
    "SignatureVerificationError",
    "compute_operator_signature",
    "expand_department_subtree",
    "get_request_idempotency_key",
    "get_request_operator",
    "reset_request_idempotency_key",
    "reset_request_operator",
    "resolve_effective_operator",
    "sanitize_sensitive_payload",
    "set_request_idempotency_key",
    "set_request_operator",
    "verify_employee_row",
    "verify_operator_signature",
]
