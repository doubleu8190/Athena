"""内置业务工具执行器（对应 BuiltinToolExecutor.java）。"""

from __future__ import annotations

import inspect
from collections.abc import Mapping
from typing import Any

from file.service.session_file_service import SessionFileService
from knowledge.worker.knowledge_search_hook_impl import KnowledgeSearchHookImpl
from preference.model.preference_models import CreateMemoryRequest
from preference.model.user_memory_source import UserMemorySource
from preference.service.preference_service import PreferenceService
from sandbox.sandbox_models import SandboxModels
from sandbox.sandbox_tool_executor import SandboxToolExecutor
from skill.runtime.skill_script_executor import SkillScriptExecutor
from web.domain_exception import DomainException


class BuiltinToolExecutor:
    """分派执行知识库检索、显式记忆、会话文件列表与读取、Skill 脚本与隔离沙盒即时脚本工具。"""

    SAVE_USER_MEMORY_TOOL_ID = "builtin_save_user_memory"
    SESSION_FILE_LIST_TOOL_ID = "builtin_session_file_list"
    SESSION_FILE_READ_TOOL_ID = "builtin_session_file_read"
    KNOWLEDGE_SEARCH_TOOL_ID = "builtin_knowledge_search"
    MAX_TEXT_READ_LIMIT = 65536

    def __init__(
        self,
        *,
        knowledge_hook: KnowledgeSearchHookImpl | None = None,
        preference_service: PreferenceService | None = None,
        session_file_service: SessionFileService | None = None,
        skill_script_executor: SkillScriptExecutor | None = None,
        sandbox_tool_executor: SandboxToolExecutor | None = None,
    ) -> None:
        self._knowledge_hook = knowledge_hook
        self._preference_service = preference_service
        self._session_file_service = session_file_service
        self._skill_script_executor = skill_script_executor
        self._sandbox_tool_executor = sandbox_tool_executor

    async def execute(
        self,
        *,
        tool_name: str,
        arguments: Mapping[str, Any],
        run_id: str,
        session_id: str,
        owner_id: str,
        tool_call_id: str,
        project_id: str | None = None,
        knowledge_base_ids: list[str] | None = None,
        run_input_file_ids: list[str] | None = None,
        approved_payload_sha256: str | None = None,
    ) -> dict[str, Any]:
        if not owner_id or not owner_id.strip():
            return {
                "status": "error",
                "code": "tool_context_invalid",
                "message": "执行上下文缺少有效用户标识。",
            }
        key = (tool_name or "").strip()

        if key in {self.KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search"}:
            # hook 未装配或显式传 [] 关闭检索时直接返回；None 时交由 hook 推导范围
            if self._knowledge_hook is None or (
                knowledge_base_ids is not None and len(knowledge_base_ids) == 0
            ):
                return {
                    "status": "error",
                    "code": "knowledge_unavailable",
                    "message": "当前无可用知识库。",
                }
            search_fn = self._knowledge_hook.search
            params = inspect.signature(search_fn).parameters
            supports_project_id = "project_id" in params or any(
                p.kind == inspect.Parameter.VAR_KEYWORD for p in params.values()
            )
            try:
                if supports_project_id:
                    res = await search_fn(
                        owner_id,
                        knowledge_base_ids,
                        str(arguments.get("query", "")),
                        limit=int(arguments.get("limit", 5)),
                        project_id=project_id,
                    )
                else:
                    res = await search_fn(
                        owner_id,
                        knowledge_base_ids or [],
                        str(arguments.get("query", "")),
                        limit=int(arguments.get("limit", 5)),
                    )
            except DomainException as exc:
                if exc.code == "knowledge_unavailable":
                    return {
                        "status": "error",
                        "code": "knowledge_unavailable",
                        "message": "当前无可用知识库。",
                    }
                raise
            return {
                "status": "ok",
                "code": "knowledge_search_ok",
                "message": "已完成知识库检索。",
                "summary": "已完成知识库检索。",
                "data": res.model_dump(),
            }

        if key in {self.SAVE_USER_MEMORY_TOOL_ID, "save_user_memory"}:
            return await self._execute_save_user_memory(owner_id, arguments)

        if key in {self.SESSION_FILE_LIST_TOOL_ID, "list_session_files", "session_file_list"}:
            return await self._execute_list_session_files(session_id, owner_id, arguments)

        if key in {self.SESSION_FILE_READ_TOOL_ID, "read_session_file"}:
            return await self._execute_read_session_file(session_id, owner_id, arguments)

        if key in {SandboxModels.SANDBOX_EXECUTE_TOOL_ID, SandboxModels.SANDBOX_EXECUTE_MODEL_NAME}:
            if self._sandbox_tool_executor is None:
                return {
                    "status": "error",
                    "code": "sandbox_isolation_required",
                    "message": "远程沙盒未启用。",
                }
            return await self._sandbox_tool_executor.execute(
                run_id=run_id,
                session_id=session_id,
                owner_id=owner_id,
                tool_call_id=tool_call_id,
                arguments=arguments,
                run_input_file_ids=run_input_file_ids,
                approved_payload_sha256=approved_payload_sha256,
            )

        if key == "skill_execute":
            if self._skill_script_executor is None:
                return {
                    "status": "error",
                    "code": "tool_unavailable",
                    "message": "技能脚本执行未启用。",
                }
            data = await self._skill_script_executor.execute_script(
                run_id=run_id,
                session_id=session_id,
                owner_id=owner_id,
                tool_call_id=tool_call_id,
                skill_id=str(arguments.get("skill_id", "")),
                skill_version_id=str(arguments.get("skill_version_id", "")),
                script_path=str(arguments.get("script_path", "")),
                parameters=dict(arguments.get("parameters") or {}),
                input_file_ids=list(arguments.get("input_file_ids") or []),
            )
            return {"status": "ok", "code": "skill_executed", "data": data}

        return {"status": "error", "code": "tool_unknown", "message": f"未知内置工具：{tool_name}"}

    async def _execute_save_user_memory(
        self, owner_id: str, arguments: Mapping[str, Any]
    ) -> dict[str, Any]:
        if self._preference_service is None:
            return {
                "status": "error",
                "code": "user_memory_unavailable",
                "message": "显式记忆能力未启用。",
            }
        raw_content = arguments.get("content")
        if not isinstance(raw_content, str):
            return {
                "status": "error",
                "code": "user_memory_content_invalid",
                "message": "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。",
            }
        try:
            saved = await self._preference_service.create_memory(
                owner_id,
                CreateMemoryRequest(content=raw_content),
                source=UserMemorySource.CHAT_EXPLICIT,
            )
            return {
                "status": "ok",
                "code": "user_memory_saved",
                "message": "已保存用户的显式备忘记忆。",
                "data": saved.model_dump(mode="json"),
            }
        except DomainException as exc:
            msg_map = {
                "user_memory_disabled": "用户已关闭显式记忆功能，未保存该条记忆。",
                "user_memory_limit_reached": "用户的显式记忆数量已达上限，请提示用户在个人设置中清理后再保存。",
                "user_memory_content_invalid": "记忆内容不合法，需为 1 到 500 个字符且不能包含非法控制字符。",
            }
            code = exc.code if exc.code in msg_map else "user_memory_unavailable"
            return {
                "status": "error",
                "code": code,
                "message": msg_map.get(code, "显式记忆暂时不可用，未保存该条记忆。"),
            }
        except Exception:
            return {
                "status": "error",
                "code": "user_memory_unavailable",
                "message": "显式记忆暂时不可用，未保存该条记忆。",
            }

    async def _execute_list_session_files(
        self, session_id: str, owner_id: str, arguments: Mapping[str, Any]
    ) -> dict[str, Any]:
        if self._session_file_service is None:
            return {
                "status": "error",
                "code": "file_tool_unavailable",
                "message": "会话文件能力未启用。",
            }
        if not session_id or not session_id.strip():
            return {
                "status": "error",
                "code": "session_file_unavailable",
                "message": "当前会话上下文不可用。",
            }
        try:
            limit = self._parse_bounded_int(arguments.get("limit"), 50, 1, 100)
            raw_after = arguments.get("after_file_id")
            if raw_after is not None and not isinstance(raw_after, str):
                return {
                    "status": "error",
                    "code": "session_file_cursor_invalid",
                    "message": "after_file_id 必须是字符串。",
                }
            listed = await self._session_file_service.list_files(
                session_id, owner_id, after_file_id=raw_after, limit=limit
            )
            return {
                "status": "ok",
                "code": "session_files_listed",
                "message": "已列出当前会话文件。",
                "data": listed.model_dump(mode="json"),
            }
        except DomainException as exc:
            return {
                "status": "error",
                "code": exc.code,
                "message": "文件分页参数不合法或会话文件不可用。",
            }
        except ValueError:
            return {
                "status": "error",
                "code": "session_file_cursor_invalid",
                "message": "文件分页参数不合法。",
            }
        except Exception:
            return {
                "status": "error",
                "code": "session_file_unavailable",
                "message": "会话文件暂时不可用。",
            }

    async def _execute_read_session_file(
        self, session_id: str, owner_id: str, arguments: Mapping[str, Any]
    ) -> dict[str, Any]:
        if self._session_file_service is None:
            return {
                "status": "error",
                "code": "file_tool_unavailable",
                "message": "会话文件能力未启用。",
            }
        if not session_id or not session_id.strip():
            return {
                "status": "error",
                "code": "session_file_unavailable",
                "message": "当前会话上下文不可用。",
            }
        raw_file_id = arguments.get("file_id")
        if not isinstance(raw_file_id, str) or not raw_file_id.strip():
            return {
                "status": "error",
                "code": "session_file_read_failed",
                "message": "会话文件读取失败。",
            }
        try:
            offset = self._parse_non_negative_int(arguments.get("offset"), 0)
            limit_bytes = self._parse_bounded_int(
                arguments.get("limit_bytes"),
                self.MAX_TEXT_READ_LIMIT,
                1,
                self.MAX_TEXT_READ_LIMIT,
            )
            res = await self._session_file_service.read_text(
                session_id,
                owner_id,
                raw_file_id.strip(),
                offset=offset,
                limit_bytes=limit_bytes,
            )
            return {
                "status": "ok",
                "code": "session_file_read",
                "message": "已读取当前会话文件。",
                "data": res.model_dump(mode="json"),
            }
        except DomainException as exc:
            msg_map = {
                "session_file_not_found": "指定会话文件不存在或当前无权访问。",
                "session_file_text_unavailable": "该文件类型不支持文本分片读取，或文本尚未提取完成。",
                "session_file_offset_invalid": "文件读取偏移量或分片大小不合法。",
            }
            return {
                "status": "error",
                "code": exc.code,
                "message": msg_map.get(exc.code, "文件文本读取范围或内容不合法。"),
            }
        except ValueError:
            return {
                "status": "error",
                "code": "session_file_read_failed",
                "message": "会话文件读取失败。",
            }
        except Exception:
            return {
                "status": "error",
                "code": "session_file_unavailable",
                "message": "会话文件暂时不可用。",
            }

    @staticmethod
    def _parse_bounded_int(raw: Any, default_val: int, min_val: int, max_val: int) -> int:
        if raw is None:
            return default_val
        if isinstance(raw, bool) or not isinstance(raw, int):
            raise ValueError("invalid_int")
        if raw < min_val or raw > max_val:
            raise ValueError("out_of_bounds")
        return raw

    @staticmethod
    def _parse_non_negative_int(raw: Any, default_val: int) -> int:
        if raw is None:
            return default_val
        if isinstance(raw, bool) or not isinstance(raw, int):
            raise ValueError("invalid_int")
        if raw < 0:
            raise ValueError("negative_int")
        return raw
