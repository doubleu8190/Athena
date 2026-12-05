"""通用隔离沙盒即时脚本工具执行器（对应 SandboxToolExecutor.java）。"""

from __future__ import annotations

import logging
from collections.abc import Mapping, Sequence
from typing import Any

from config.athena_properties import AthenaProperties
from web.domain_exception import DomainException

from sandbox.sandbox_execution_client import SandboxExecutionClient
from sandbox.sandbox_models import SandboxExecutionRequest, SandboxModels
from sandbox.sandbox_workspace_service import SandboxWorkspaceService

logger = logging.getLogger(__name__)


class SandboxToolExecutor:
    def __init__(
        self,
        properties: AthenaProperties,
        sandbox_client: SandboxExecutionClient,
        workspace_service: SandboxWorkspaceService | None = None,
    ) -> None:
        self._properties = properties
        self._sandbox_client = sandbox_client
        self._workspace_service = workspace_service

    @property
    def is_available(self) -> bool:
        return (
            self._properties.sandbox.tool_enabled
            and self._sandbox_client.is_isolated_runtime_available
        )

    async def execute(
        self,
        *,
        run_id: str,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        arguments: Mapping[str, Any],
        run_input_file_ids: Sequence[str] | None = None,
        approved_payload_sha256: str | None = None,
    ) -> dict[str, Any]:
        if not self.is_available:
            return {"status": "error", "code": "sandbox_isolation_required", "message": "即时脚本执行仅在远程隔离沙盒可用时启用。"}
        try:
            runtime = SandboxModels.normalize_runtime(
                arguments.get("runtime") if isinstance(arguments.get("runtime"), str) else "python"
            )
        except DomainException as exc:
            return {"status": "error", "code": exc.code, "message": "不支持的沙盒运行环境。"}

        script = arguments.get("script")
        if not isinstance(script, str) or not script.strip() or "\x00" in script:
            return {"status": "error", "code": "sandbox_script_invalid", "message": "脚本内容不合法。"}
        if len(script) > SandboxModels.MAX_INLINE_SCRIPT_CHARS:
            return {"status": "error", "code": "sandbox_script_invalid", "message": "脚本长度超过上限。"}

        explicit_timeout = SandboxModels.extract_explicit_timeout_seconds(arguments.get("timeout_seconds"))
        merged_inputs = SandboxModels.merge_input_file_ids(run_input_file_ids, arguments.get("input_file_ids"))

        # 完整代码审批哈希强绑定校验。
        if approved_payload_sha256 and approved_payload_sha256.strip():
            actual_hash = SandboxModels.compute_sandbox_approval_hash(
                runtime, script, merged_inputs, explicit_timeout
            )
            if actual_hash.lower() != approved_payload_sha256.strip().lower():
                logger.warning("sandbox_approval_hash_mismatch run_id=%s tool_call_id=%s", run_id, tool_call_id)
                return {
                    "status": "error",
                    "code": "sandbox_approval_hash_mismatch",
                    "message": "待执行脚本与已审批版本不一致，已拒绝执行。",
                }

        input_files = (
            await self._workspace_service.load_input_files(session_id, owner_id, merged_inputs)
            if self._workspace_service is not None
            else ()
        )
        result = await self._sandbox_client.execute(
            SandboxExecutionRequest(
                execution_id=tool_call_id,
                runtime=runtime,
                inline_script=script,
                parameters_json="{}",
                timeout_seconds=explicit_timeout,
                input_files=input_files,
            )
        )
        saved_artifacts = (
            await self._workspace_service.persist_artifacts(
                session_id, owner_id, tool_call_id, result.artifacts
            )
            if self._workspace_service is not None
            else ()
        )
        return {
            "status": "ok" if result.exit_code == 0 and not result.timed_out else "error",
            "code": "sandbox_timeout" if result.timed_out else ("sandbox_executed" if result.exit_code == 0 else "sandbox_execution_failed"),
            "runtime": runtime,
            "exit_code": result.exit_code,
            "timed_out": result.timed_out,
            "output": result.output[: SandboxModels.MAX_OUTPUT_CHARS],
            "truncated": result.truncated or len(result.output) > SandboxModels.MAX_OUTPUT_CHARS,
            "artifacts": [a.to_dict() for a in saved_artifacts],
            "warnings": list(result.warnings),
        }
