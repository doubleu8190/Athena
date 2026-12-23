"""标准化业务异常与错误码定义。

所有业务异常继承自 ValueError，确保通过 mcp_servers.common.call_store
自动转译为 MCP ToolError，并输出结构化 JSON 错误载荷。
"""

from __future__ import annotations

import json
from typing import Any


class ErrorCode:
    """全系统标准化业务错误码集合。"""

    # 身份、权限与治理
    OPERATOR_MISMATCH = "OPERATOR_MISMATCH"
    OPERATOR_NOT_FOUND = "OPERATOR_NOT_FOUND"
    OPERATOR_INACTIVE = "OPERATOR_INACTIVE"
    PERMISSION_DENIED = "PERMISSION_DENIED"
    DEPARTMENT_SCOPE_DENIED = "DEPARTMENT_SCOPE_DENIED"
    SOD_VIOLATION = "SOD_VIOLATION"
    IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT"

    # 通用校验
    INVALID_PARAMETER = "INVALID_PARAMETER"
    NOT_FOUND = "NOT_FOUND"
    INVALID_STATE_TRANSITION = "INVALID_STATE_TRANSITION"

    # 编制与需求
    HC_EXHAUSTED = "HC_EXHAUSTED"
    REQ_NOT_OPEN = "REQ_NOT_OPEN"
    DEPARTMENT_HC_FROZEN = "DEPARTMENT_HC_FROZEN"

    # 候选人、黑名单、冷却期与猎头归属
    CANDIDATE_BLACKLISTED = "CANDIDATE_BLACKLISTED"
    DUPLICATE_APPLICATION = "DUPLICATE_APPLICATION"
    COOLDOWN_ACTIVE = "COOLDOWN_ACTIVE"
    AGENCY_OWNERSHIP_CONFLICT = "AGENCY_OWNERSHIP_CONFLICT"
    AGENCY_SUSPENDED = "AGENCY_SUSPENDED"

    # 笔试与面试
    ASSESSMENT_NOT_PASSED = "ASSESSMENT_NOT_PASSED"
    SCHEDULE_CONFLICT = "SCHEDULE_CONFLICT"
    INTERVIEWER_CONFLICT_OF_INTEREST = "INTERVIEWER_CONFLICT_OF_INTEREST"
    INTERVIEW_ROUNDS_INCOMPLETE = "INTERVIEW_ROUNDS_INCOMPLETE"
    FEEDBACK_ALREADY_SUBMITTED = "FEEDBACK_ALREADY_SUBMITTED"
    SLOT_BOOKED_CANNOT_BLOCK = "SLOT_BOOKED_CANNOT_BLOCK"

    # 审批
    APPROVAL_NOT_ASSIGNEE = "APPROVAL_NOT_ASSIGNEE"
    APPROVAL_STEP_MISMATCH = "APPROVAL_STEP_MISMATCH"
    INVALID_DELEGATE = "INVALID_DELEGATE"

    # Offer、背调与入职
    OFFER_REVISION_REQUIRED = "OFFER_REVISION_REQUIRED"
    BGC_CONSENT_MISSING = "BGC_CONSENT_MISSING"
    BGC_NOT_CLEARED = "BGC_NOT_CLEARED"
    BGC_RED_BLOCKED = "BGC_RED_BLOCKED"

    # 结算、内推、校招与仿真时钟
    GUARANTEE_PERIOD_NOT_MET = "GUARANTEE_PERIOD_NOT_MET"
    REFERRAL_INELIGIBLE_POLICY = "REFERRAL_INELIGIBLE_POLICY"
    CAPACITY_EXCEEDED = "CAPACITY_EXCEEDED"
    CLOCK_REWIND_FORBIDDEN = "CLOCK_REWIND_FORBIDDEN"


DENIED_ERROR_CODES = frozenset(
    {
        ErrorCode.OPERATOR_MISMATCH,
        ErrorCode.OPERATOR_NOT_FOUND,
        ErrorCode.OPERATOR_INACTIVE,
        ErrorCode.PERMISSION_DENIED,
        ErrorCode.DEPARTMENT_SCOPE_DENIED,
        ErrorCode.SOD_VIOLATION,
        ErrorCode.APPROVAL_NOT_ASSIGNEE,
    }
)


class RecruitmentError(ValueError):
    """企业招聘模拟系统统一结构化业务异常。"""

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
