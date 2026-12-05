"""Run SSE 实时流式订阅服务（对应 RunStreamService.java，支持权威快照、游标补发、Redis Pub/Sub 与 DB 轮询降级）。"""

from __future__ import annotations

import asyncio
import json
import time
from collections.abc import AsyncIterator
from typing import TYPE_CHECKING, Any

import redis.asyncio as aioredis
from config.redis_pub_sub_config import RedisPubSubConfig
from config.time_config import TimeConfig
from web.domain_exception import DomainException

from run.entity.run_entity import RunEntity
from run.repository.run_repository import RunEventRepository, RunRepository

if TYPE_CHECKING:
    from message.repository.conversation_message_repository import ConversationMessageRepository

    from run.service.subagent_projection_service import SubagentProjectionService

_TERMINAL_OR_WAITING_STATUSES = frozenset(
    {
        "completed",
        "failed",
        "cancelled",
        "waiting_for_input",
        "waiting_for_approval",
    }
)


class RunStreamService:
    """面向前端 SSE 客户端推送权威 snapshot、run_event、text_delta、reasoning_delta 与 heartbeat。"""

    SSE_HEARTBEAT_INTERVAL_SECONDS = 10.0
    SSE_POLL_INTERVAL_SECONDS = 0.3

    def __init__(
        self,
        run_repository: RunRepository,
        redis_client: aioredis.Redis | None = None,
        *,
        run_event_repository: RunEventRepository | None = None,
        conversation_message_repository: ConversationMessageRepository | None = None,
        subagent_projection_service: SubagentProjectionService | None = None,
    ) -> None:
        self._run_repository = run_repository
        self._redis = redis_client
        self._run_event_repository = run_event_repository
        self._conv_msg_repository = conversation_message_repository
        self._subagent_projection = subagent_projection_service

    async def stream_events(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        *,
        after_seq: int = 0,
    ) -> AsyncIterator[bytes]:
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        if run is None:
            raise DomainException(404, "run_not_found")

        stream_seq = 0
        cursor = max(0, int(after_seq))
        execution_epoch = int(run.execution_epoch or 0)

        def encode_frame(
            event_name: str,
            payload: Any,
            *,
            event_id: str | None = None,
            epoch_override: int | None = None,
        ) -> bytes:
            nonlocal stream_seq
            frame = {
                "run_id": run_id,
                "execution_epoch": execution_epoch if epoch_override is None else epoch_override,
                "stream_sequence": stream_seq,
                "payload": payload if payload is not None else {},
            }
            stream_seq += 1
            lines: list[str] = []
            if event_id is not None:
                lines.append(f"id: {event_id}")
            lines.append(f"event: {event_name}")
            lines.append(f"data: {json.dumps(frame, ensure_ascii=False)}")
            return ("\n".join(lines) + "\n\n").encode("utf-8")

        pubsub = None
        channel = RedisPubSubConfig.run_event_channel(run_id)
        if self._redis is not None:
            try:
                pubsub = self._redis.pubsub()
                await pubsub.subscribe(channel)
            except Exception:
                pubsub = None

        try:
            latest = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
            if latest is None:
                yield encode_frame("stream_interrupted", {"reason": "stream_gap"})
                return

            execution_epoch = int(latest.execution_epoch or 0)
            last_status = latest.status
            snapshot_payload = await self.build_snapshot_payload(latest, session_id)
            yield encode_frame("snapshot", snapshot_payload)

            snapshot_event_seq = int(latest.event_sequence or 0)
            if snapshot_event_seq > cursor:
                cursor = snapshot_event_seq
            last_snapshot_event_seq = snapshot_event_seq

            if last_status in _TERMINAL_OR_WAITING_STATUSES:
                return

            last_heartbeat_at = time.monotonic()
            while True:
                if pubsub is not None:
                    msg = await pubsub.get_message(
                        ignore_subscribe_messages=True,
                        timeout=self.SSE_POLL_INTERVAL_SECONDS,
                    )
                    while msg is not None:
                        raw = msg.get("data")
                        if isinstance(raw, bytes):
                            raw = raw.decode("utf-8", errors="replace")
                        if isinstance(raw, str):
                            frame_bytes, cursor = self._handle_pubsub_message(
                                raw, cursor, execution_epoch, encode_frame
                            )
                            if frame_bytes is not None:
                                yield frame_bytes
                        msg = await pubsub.get_message(
                            ignore_subscribe_messages=True, timeout=0.0
                        )
                else:
                    await asyncio.sleep(self.SSE_POLL_INTERVAL_SECONDS)
                    async for frame_bytes, new_cursor in self._replay_persisted_events(
                        run_id, session_id, cursor, encode_frame
                    ):
                        cursor = new_cursor
                        yield frame_bytes

                now_mono = time.monotonic()
                if now_mono - last_heartbeat_at >= self.SSE_HEARTBEAT_INTERVAL_SECONDS:
                    yield encode_frame("heartbeat", {"at": TimeConfig.utc_now().isoformat()})
                    last_heartbeat_at = now_mono

                latest = await self._run_repository.select_by_id_session_owner(
                    run_id, session_id, owner_id
                )
                if latest is None:
                    yield encode_frame("stream_interrupted", {"reason": "stream_gap"})
                    return

                execution_epoch = int(latest.execution_epoch or 0)
                current_status = latest.status
                current_event_seq = int(latest.event_sequence or 0)

                if current_status in _TERMINAL_OR_WAITING_STATUSES:
                    async for frame_bytes, new_cursor in self._replay_persisted_events(
                        run_id, session_id, cursor, encode_frame
                    ):
                        cursor = new_cursor
                        yield frame_bytes
                    yield encode_frame(
                        "snapshot", await self.build_snapshot_payload(latest, session_id)
                    )
                    return

                waiting_subagents_updated = (
                    current_status == "waiting_for_subagents"
                    and current_event_seq > last_snapshot_event_seq
                )
                if current_status != last_status or waiting_subagents_updated:
                    last_status = current_status
                    last_snapshot_event_seq = current_event_seq
                    yield encode_frame(
                        "snapshot", await self.build_snapshot_payload(latest, session_id)
                    )
        except asyncio.CancelledError:
            raise
        finally:
            if pubsub is not None:
                try:
                    await pubsub.unsubscribe(channel)
                    await pubsub.aclose()
                except Exception:
                    pass

    def _handle_pubsub_message(
        self,
        raw_json: str,
        cursor: int,
        execution_epoch: int,
        encode_frame: Any,
    ) -> tuple[bytes | None, int]:
        try:
            envelope = json.loads(raw_json)
        except json.JSONDecodeError:
            return None, cursor
        if not isinstance(envelope, dict):
            return None, cursor

        event_type = str(envelope.get("type", ""))
        ephemeral = bool(envelope.get("ephemeral", False))
        payload = envelope.get("payload")

        if ephemeral or event_type in {"text_delta", "reasoning_delta"}:
            if isinstance(payload, dict):
                text = payload.get("text")
            else:
                text = envelope.get("text")
            if not isinstance(text, str) or not text:
                return None, cursor
            if event_type == "text_delta":
                return encode_frame("text_delta", {"text": text}), cursor
            if event_type == "reasoning_delta":
                p_dict = payload if isinstance(payload, dict) else envelope
                round_no = p_dict.get("round_no")
                msg_epoch = p_dict.get("execution_epoch", execution_epoch)
                if isinstance(round_no, int) and round_no > 0:
                    if isinstance(msg_epoch, int) and msg_epoch < execution_epoch:
                        return None, cursor
                    return (
                        encode_frame(
                            "reasoning_delta",
                            {"text": text, "round_no": round_no},
                            epoch_override=msg_epoch if isinstance(msg_epoch, int) else None,
                        ),
                        cursor,
                    )
                return encode_frame("reasoning_delta", {"text": text}), cursor
            return None, cursor

        raw_seq = envelope.get("sequence")
        seq = int(raw_seq) if isinstance(raw_seq, int) else cursor
        if seq <= cursor and raw_seq is not None:
            return None, cursor
        event_obj = {
            "id": envelope.get("id"),
            "run_id": envelope.get("run_id"),
            "sequence": seq,
            "type": event_type or "message",
            "payload": payload if isinstance(payload, dict) else {},
            "created_at": envelope.get("created_at"),
        }
        return (
            encode_frame("run_event", {"event": event_obj}, event_id=str(seq)),
            max(cursor, seq),
        )

    async def _replay_persisted_events(
        self,
        run_id: str,
        session_id: str,
        cursor: int,
        encode_frame: Any,
    ) -> AsyncIterator[tuple[bytes, int]]:
        if self._run_event_repository is None:
            return
        cur = cursor
        while True:
            events = await self._run_event_repository.list_after_sequence(
                run_id, after_sequence=cur, limit=100
            )
            if not events:
                break
            for ev in events:
                event_dto = {
                    "id": ev.id,
                    "run_id": ev.run_id,
                    "sequence": ev.sequence,
                    "type": ev.type,
                    "payload": ev.payload or {},
                    "created_at": ev.created_at.isoformat() if ev.created_at else None,
                }
                cur = ev.sequence
                yield (
                    encode_frame("run_event", {"event": event_dto}, event_id=str(ev.sequence)),
                    cur,
                )
            if len(events) < 100:
                break

    async def build_snapshot_payload(self, run: RunEntity, session_id: str) -> dict[str, Any]:
        """构建与 Athena_Java RunStreamService.buildSnapshotPayload 对齐的权威快照载荷。"""
        message_dtos: list[dict[str, Any]] = []
        assistant_message_id: str | None = getattr(run, "assistant_message_id", None)

        if self._conv_msg_repository is not None:
            msgs = await self._conv_msg_repository.list_by_session(session_id, limit=200)
            msgs_sorted = sorted(msgs, key=lambda m: int(getattr(m, "sequence", 0) or 0))
            for msg in msgs_sorted:
                parts = list(msg.parts or [])
                text = "".join(
                    str(p.get("text", ""))
                    for p in parts
                    if isinstance(p, dict) and p.get("type") == "text"
                )
                message_dtos.append(
                    {
                        "id": msg.id,
                        "session_id": msg.session_id,
                        "role": msg.role,
                        "status": getattr(msg, "status", "completed"),
                        "sequence": int(msg.sequence or 0),
                        "text": text,
                        "parts": parts,
                        "has_reasoning": bool(getattr(msg, "has_reasoning", False)),
                        "reply_to_message_id": getattr(msg, "reply_to_message_id", None),
                        "run_id": msg.run_id,
                        "created_at": msg.created_at.isoformat() if msg.created_at else None,
                        "completed_at": (
                            msg.completed_at.isoformat()
                            if getattr(msg, "completed_at", None) is not None
                            else None
                        ),
                    }
                )
                if msg.role == "assistant" and msg.run_id == run.id:
                    assistant_message_id = msg.id

        event_dtos: list[dict[str, Any]] = []
        if self._run_event_repository is not None:
            raw_events = await self._run_event_repository.list_after_sequence(
                run.id, after_sequence=0, limit=500
            )
            event_dtos = [
                {
                    "id": ev.id,
                    "run_id": ev.run_id,
                    "sequence": ev.sequence,
                    "type": ev.type,
                    "payload": ev.payload or {},
                    "created_at": ev.created_at.isoformat() if ev.created_at else None,
                }
                for ev in raw_events
            ]

        subagent_tasks: list[dict[str, Any]] = []
        pending_subagent_inputs: list[dict[str, Any]] = []
        pending_subagent_approvals: list[dict[str, Any]] = []
        if self._subagent_projection is not None:
            if hasattr(self._subagent_projection, "project_for_parent_run"):
                bundle = await self._subagent_projection.project_for_parent_run(run.id)
                subagent_tasks = list(bundle.subagent_tasks)
                pending_subagent_inputs = list(bundle.pending_subagent_inputs)
                pending_subagent_approvals = list(bundle.pending_subagent_approvals)
            else:
                subagent_tasks = await self._subagent_projection.list_projections_for_parent(
                    run.id
                )

        return {
            "status": run.status,
            "event_sequence": int(run.event_sequence or 0),
            "report_message_id": getattr(run, "report_message_id", None),
            "assistant_message_id": assistant_message_id,
            "messages": message_dtos,
            "has_reasoning": bool(getattr(run, "has_reasoning", False)),
            "events": event_dtos,
            "messages_complete": True,
            "events_complete": True,
            "subagent_tasks": subagent_tasks,
            "pending_subagent_inputs": pending_subagent_inputs,
            "pending_subagent_approvals": pending_subagent_approvals,
        }
