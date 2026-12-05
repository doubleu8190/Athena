"""Run 事件发布与 Redis Pub/Sub 广播服务（对应 RunEventPublisher.java）。"""

from __future__ import annotations

import json
from typing import Any

import redis.asyncio as aioredis
from config.redis_pub_sub_config import RedisPubSubConfig
from config.time_config import TimeConfig

from common.ids import Ids
from run.entity.run_event_entity import RunEventEntity
from run.repository.run_repository import RunEventRepository


class RunEventPublisher:
    """持久化 Run 关键状态事件并向 Redis Pub/Sub 通道广播实时增量帧。"""

    def __init__(
        self,
        event_repository: RunEventRepository,
        redis_client: aioredis.Redis | None = None,
    ) -> None:
        self._event_repository = event_repository
        self._redis = redis_client

    async def publish_persisted(
        self,
        run_id: str,
        session_id: str,
        event_type: str,
        payload: dict[str, Any],
    ) -> int:
        entity = RunEventEntity(
            id=Ids.new_id("rev"),
            run_id=run_id,
            session_id=session_id,
            sequence=0,
            type=event_type,
            payload=payload,
            created_at=TimeConfig.utc_now(),
        )
        seq = await self._event_repository.append(entity)
        await self.publish_ephemeral(
            run_id,
            {
                "type": event_type,
                "sequence": seq,
                "payload": payload,
            },
        )
        return seq

    async def publish_ephemeral(self, run_id: str, frame: dict[str, Any]) -> None:
        if self._redis is None:
            return
        channel = RedisPubSubConfig.run_event_channel(run_id)
        try:
            await self._redis.publish(channel, json.dumps(frame, ensure_ascii=False))
        except Exception:
            pass
