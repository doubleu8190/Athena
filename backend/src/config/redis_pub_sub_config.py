"""Redis 异步客户端与 Pub/Sub 通道命名配置（对应 com.athena.config.RedisPubSubConfig）。"""

from __future__ import annotations

import redis.asyncio as aioredis


class RedisPubSubConfig:
    """管理共享 Redis 异步连接及 Run SSE Pub/Sub 通道名约定。"""

    RUN_EVENT_CHANNEL_PREFIX = "athena:run:events:"

    @classmethod
    def run_event_channel(cls, run_id: str) -> str:
        return f"{cls.RUN_EVENT_CHANNEL_PREFIX}{run_id}"

    @staticmethod
    def create_client(redis_url: str | None) -> aioredis.Redis | None:
        if not redis_url or not redis_url.strip():
            return None
        return aioredis.from_url(redis_url.strip(), decode_responses=True)
