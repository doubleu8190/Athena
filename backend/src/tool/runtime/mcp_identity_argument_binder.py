"""MCP 操作人身份参数后端强绑定器（对应 McpIdentityArgumentBinder.java）。"""

from __future__ import annotations

import json
import logging
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any

from config.athena_properties import AthenaProperties
from org.repository.user_repository import UserRepository

logger = logging.getLogger(__name__)


@dataclass(frozen=True, slots=True)
class BindResult:
    ok: bool
    effective_arguments_json: str | None = None
    error_code: str | None = None
    error_message: str | None = None

    @classmethod
    def success(cls, effective_arguments_json: str) -> BindResult:
        return cls(ok=True, effective_arguments_json=effective_arguments_json)

    @classmethod
    def error(cls, code: str, message: str) -> BindResult:
        return cls(ok=False, error_code=code, error_message=message)


class McpIdentityArgumentBinder:
    """裁剪暴露给模型的受管身份字段，并在执行前强制绑定当前登录用户真实身份。"""

    def __init__(
        self,
        user_repository: UserRepository | None,
        properties: AthenaProperties | None = None,
    ) -> None:
        self._user_repository = user_repository
        self._properties = properties or AthenaProperties()

    def project_schema_for_model(self, original_schema: Mapping[str, Any] | None) -> dict[str, Any]:
        if not original_schema:
            return {}
        bound = self._properties.security.identity_bound_params
        raw_props = original_schema.get("properties")
        if not bound or not isinstance(raw_props, Mapping):
            return dict(original_schema)
        if not any(k in raw_props for k in bound):
            return dict(original_schema)
        projected = dict(original_schema)
        projected["properties"] = {k: v for k, v in raw_props.items() if k not in bound}
        raw_req = original_schema.get("required")
        if isinstance(raw_req, list):
            projected["required"] = [item for item in raw_req if item not in bound]
        return projected

    async def bind_arguments_json(
        self,
        *,
        run_id: str,
        owner_id: str,
        tool_id: str,
        original_schema: Mapping[str, Any] | None,
        raw_arguments_json: str,
    ) -> BindResult:
        bound = self._properties.security.identity_bound_params
        raw_props = (original_schema or {}).get("properties")
        if not bound or not isinstance(raw_props, Mapping) or self._user_repository is None or not owner_id:
            return BindResult.success(raw_arguments_json)
        matched = {k: v for k, v in bound.items() if k in raw_props}
        if not matched:
            return BindResult.success(raw_arguments_json)

        try:
            args_map = json.loads(raw_arguments_json) if raw_arguments_json.strip() else {}
        except Exception:
            return BindResult.success(raw_arguments_json)
        if not isinstance(args_map, dict):
            return BindResult.success(raw_arguments_json)

        user = await self._user_repository.select_by_id(owner_id)
        if user is None or user.status != "active" or user.deleted_time is not None:
            return BindResult.error("user_not_found", "当前登录用户无效或已停用，无法执行该工具。")

        required_fields = set(
            item
            for item in ((original_schema or {}).get("required") or [])
            if isinstance(item, str)
        )
        reject_on_spoofing = (
            self._properties.security.identity_spoofing_policy.strip().lower() == "reject"
        )

        for param_name, user_attr in matched.items():
            enforced = self._resolve_user_attr(user, user_attr)
            raw_attempted = args_map.get(param_name)
            attempted = str(raw_attempted).strip() if raw_attempted is not None else ""
            if not enforced:
                if param_name in required_fields:
                    return BindResult.error(
                        "user_employee_no_missing",
                        "当前账号未绑定员工工号，无法执行需要操作人身份的业务工具。",
                    )
                if attempted:
                    logger.warning(
                        "mcp_identity_spoofing_detected run_id=%s owner_id=%s tool_id=%s param=%s",
                        run_id,
                        owner_id,
                        tool_id,
                        param_name,
                    )
                    if reject_on_spoofing:
                        return BindResult.error(
                            "mcp_identity_spoofing_rejected",
                            "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。",
                        )
                    args_map.pop(param_name, None)
                continue

            if attempted and attempted.lower() != enforced.lower():
                logger.warning(
                    "mcp_identity_spoofing_detected run_id=%s owner_id=%s tool_id=%s param=%s",
                    run_id,
                    owner_id,
                    tool_id,
                    param_name,
                )
                if reject_on_spoofing:
                    return BindResult.error(
                        "mcp_identity_spoofing_rejected",
                        "检测到操作人身份参数与当前登录用户不一致，已拒绝执行该工具。",
                    )
            args_map[param_name] = enforced

        return BindResult.success(json.dumps(args_map, ensure_ascii=False))

    @staticmethod
    def _resolve_user_attr(user: Any, attr_name: str) -> str | None:
        key = (attr_name or "").strip().lower()
        mapping = {
            "employee_no": getattr(user, "employee_no", None),
            "user_id": getattr(user, "id", None),
            "email": getattr(user, "email", None),
            "display_name": getattr(user, "display_name", None),
        }
        val = mapping.get(key)
        return val.strip() if isinstance(val, str) and val.strip() else None
