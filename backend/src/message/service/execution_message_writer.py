"""执行轨消息写入器（对应 ExecutionMessageWriter.java）。"""

from __future__ import annotations

from typing import Any

from config.time_config import TimeConfig

from common.ids import Ids
from message.entity.execution_message_entity import ExecutionMessageEntity
from message.repository.execution_message_repository import ExecutionMessageRepository


class ExecutionMessageWriter:
    def __init__(self, repository: ExecutionMessageRepository) -> None:
        self._repository = repository

    async def append(
        self,
        *,
        run_id: str,
        session_id: str,
        role: str,
        parts: list[dict[str, Any]],
        tool_call_id: str | None = None,
        source_message_id: str | None = None,
        thread_id: str | None = None,
        metadata: dict[str, Any] | None = None,
    ) -> ExecutionMessageEntity:
        # 数据库唯一约束为 (session_id, sequence)，必须按 session_id 分配序号
        seq = await self._repository.next_sequence(session_id)
        entity = ExecutionMessageEntity(
            id=Ids.new_id("emsg"),
            run_id=run_id,
            session_id=session_id,
            sequence=seq,
            role=role,
            parts=parts,
            created_at=TimeConfig.utc_now(),
        )
        if hasattr(entity, "tool_call_id"):
            entity.tool_call_id = tool_call_id
        if hasattr(entity, "source_message_id"):
            entity.source_message_id = source_message_id
        if hasattr(entity, "thread_id"):
            entity.thread_id = thread_id or run_id
        if hasattr(entity, "metadata_") and metadata is not None:
            entity.metadata_ = metadata
        await self._repository.insert(entity)
        return entity
