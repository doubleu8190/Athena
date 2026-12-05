"""Skill 脚本执行器（对应 SkillScriptExecutor.java，委托沙盒执行客户端并持久化日志与产物）。"""

from __future__ import annotations

import json
import logging
from typing import Any

from config.time_config import TimeConfig
from sandbox.sandbox_execution_client import SandboxExecutionClient
from sandbox.sandbox_models import SandboxExecutionRequest, SandboxModels
from sandbox.sandbox_workspace_service import SandboxWorkspaceService
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.ids import Ids
from skill.entity.skill_execution_entity import SkillExecutionEntity
from skill.repository.skill_execution_repository import SkillExecutionRepository
from skill.repository.skill_version_repository import SkillVersionRepository

logger = logging.getLogger(__name__)


class SkillScriptExecutor:
    """在隔离沙盒或受控本地运行时中执行 Skill 注册脚本并上传执行日志。"""

    def __init__(
        self,
        version_repository: SkillVersionRepository,
        execution_repository: SkillExecutionRepository,
        storage: ObjectStorageService,
        sandbox_client: SandboxExecutionClient,
        workspace_service: SandboxWorkspaceService,
    ) -> None:
        self._version_repository = version_repository
        self._execution_repository = execution_repository
        self._storage = storage
        self._sandbox_client = sandbox_client
        self._workspace_service = workspace_service

    async def execute_script(
        self,
        *,
        run_id: str,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        skill_id: str,
        skill_version_id: str,
        script_path: str,
        parameters: dict[str, Any],
        input_file_ids: list[str],
    ) -> dict[str, Any]:
        version = await self._version_repository.select_by_id(skill_version_id)
        if version is None or not version.package_object_key:
            raise DomainException(404, "skill_version_unavailable")
        if not SandboxModels.is_supported_script_path(script_path):
            raise DomainException(422, "skill_script_unsupported")

        pkg_bytes = await self._storage.get_bytes(version.package_object_key)
        input_files = await self._workspace_service.load_input_files(
            session_id, owner_id, input_file_ids
        )
        exec_id = Ids.new_id("skex")
        started_at = TimeConfig.utc_now()
        record = SkillExecutionEntity(
            id=exec_id,
            run_id=run_id,
            tool_call_id=tool_call_id,
            skill_id=skill_id,
            skill_version_id=skill_version_id,
            script_path=script_path,
            status="running",
            created_at=started_at,
        )
        await self._execution_repository.insert(record)

        captured_output = ""
        truncated = False
        exit_code: int | None = None
        timed_out = False
        error_code: str | None = None
        saved_artifacts: list[dict[str, Any]] = []
        final_status = "failed"

        try:
            result = await self._sandbox_client.execute(
                SandboxExecutionRequest(
                    execution_id=exec_id,
                    runtime=SandboxModels.infer_runtime_from_path(script_path),
                    entrypoint=script_path,
                    package_zip_bytes=pkg_bytes,
                    parameters_json=json.dumps(parameters or {}, ensure_ascii=False),
                    input_files=input_files,
                )
            )
            captured_output = result.output or ""
            truncated = result.truncated
            exit_code = result.exit_code
            timed_out = result.timed_out

            if timed_out:
                error_code = "skill_execution_timeout"
            elif exit_code != 0:
                error_code = "skill_execution_failed"
            else:
                final_status = "succeeded"

            if result.artifacts:
                artifacts = await self._workspace_service.persist_artifacts(
                    session_id, owner_id, tool_call_id, result.artifacts
                )
                saved_artifacts = [a.to_dict() for a in artifacts]
        except DomainException as exc:
            error_code = "skill_execution_timeout" if exc.code == "sandbox_timeout" else exc.code
        except Exception:
            logger.exception("skill_script_execution_error execution_id=%s", exec_id)
            error_code = "skill_execution_failed"

        # 若对象存储已配置且存在输出日志，上传至 skill-logs/ 前缀并记录 log_object_key
        log_object_key: str | None = None
        if captured_output and self._storage is not None and self._storage.is_configured:
            candidate_key = f"skill-logs/{run_id}/{exec_id}.log"
            try:
                log_bytes = captured_output.encode("utf-8", errors="replace")
                if len(log_bytes) > SandboxModels.MAX_LOG_BYTES:
                    log_bytes = log_bytes[: SandboxModels.MAX_LOG_BYTES]
                    truncated = True
                await self._storage.put_bytes(candidate_key, log_bytes, "text/plain; charset=utf-8")
                log_object_key = candidate_key
            except Exception:
                logger.warning("skill_log_upload_failed execution_id=%s", exec_id)

        finished_at = TimeConfig.utc_now()
        duration_ms = max(0, int((finished_at - started_at).total_seconds() * 1000))

        # 更新执行记录状态、日志索引、错误码、耗时、产物与完成时间
        record.status = final_status
        record.exit_code = exit_code
        record.log_object_key = log_object_key
        record.finished_at = finished_at
        record_any: Any = record
        if hasattr(record_any, "error_code"):
            record_any.error_code = error_code
        if hasattr(record_any, "duration_ms"):
            record_any.duration_ms = duration_ms
        if hasattr(record_any, "result_artifacts"):
            record_any.result_artifacts = saved_artifacts
        await self._execution_repository.update_entity(record)

        return {
            "execution_id": exec_id,
            "status": final_status,
            "exit_code": exit_code,
            "timed_out": timed_out,
            "error_code": error_code,
            "duration_ms": duration_ms,
            "log_object_key": log_object_key,
            "finished_at": finished_at.isoformat(),
            "output": captured_output[: SandboxModels.MAX_OUTPUT_CHARS],
            "truncated": truncated,
            "artifacts": saved_artifacts,
            "result_artifacts": saved_artifacts,
        }
