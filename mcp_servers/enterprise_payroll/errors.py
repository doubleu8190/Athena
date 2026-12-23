"""标准化薪酬业务异常与错误码定义。

继承自 ValueError，确保 mcp_servers.common.call_store 可自动将其转译为
MCP ToolError 并输出结构化 JSON 错误载荷。
"""

from __future__ import annotations

import json
from typing import Any


class ErrorCode:
    OPERATOR_MISMATCH = "OPERATOR_MISMATCH"
    OPERATOR_NOT_FOUND = "OPERATOR_NOT_FOUND"
    OPERATOR_INACTIVE = "OPERATOR_INACTIVE"
    PERMISSION_DENIED = "PERMISSION_DENIED"
    PAY_GROUP_SCOPE_DENIED = "PAY_GROUP_SCOPE_DENIED"
    CONFIDENTIAL_SCOPE_DENIED = "CONFIDENTIAL_SCOPE_DENIED"
    DEPARTMENT_SCOPE_DENIED = "DEPARTMENT_SCOPE_DENIED"
    SOD_VIOLATION = "SOD_VIOLATION"
    INVALID_PARAMETER = "INVALID_PARAMETER"
    NOT_FOUND = "NOT_FOUND"


DENIED_ERROR_CODES = frozenset(
    {
        ErrorCode.OPERATOR_MISMATCH,
        ErrorCode.OPERATOR_NOT_FOUND,
        ErrorCode.OPERATOR_INACTIVE,
        ErrorCode.PERMISSION_DENIED,
        ErrorCode.PAY_GROUP_SCOPE_DENIED,
        ErrorCode.CONFIDENTIAL_SCOPE_DENIED,
        ErrorCode.DEPARTMENT_SCOPE_DENIED,
        ErrorCode.SOD_VIOLATION,
    }
)


class PayrollError(ValueError):
    """企业薪酬只读核查系统统一结构化业务异常。"""

    def __init__(
        self,
        error_code: str,
        message: str,
        details: dict[str, Any] | None = None,
    ) -> None:
        from mcp_servers.auth_core import sanitize_sensitive_payload

        self.error_code = error_code
        self.message = message
        self.details = sanitize_sensitive_payload(details or {})
        super().__init__(self.to_json())

    def to_dict(self) -> dict[str, Any]:
        return {
            "error_code": self.error_code,
            "message": self.message,
            "details": self.details,
        }

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)
