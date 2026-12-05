"""一次性 OAuth State 存储（对应 OAuthStateStore.java，原子消费防重放）。"""

from __future__ import annotations

import secrets
import time

import redis.asyncio as aioredis


class OAuthStateStore:
    """生成并原子消费一次性 OAuth state（优先 Redis，未配置时内存回退）。"""

    TTL_SECONDS = 300

    def __init__(self, redis_client: aioredis.Redis | None = None) -> None:
        self._redis = redis_client
        self._local: dict[str, float] = {}

    async def issue(self) -> str:
        state = secrets.token_urlsafe(32)
        if self._redis is not None:
            await self._redis.set(f"athena:oauth:state:{state}", "1", ex=self.TTL_SECONDS)
            return state
        self._local[state] = time.monotonic() + self.TTL_SECONDS
        return state

    async def consume(self, state: str | None) -> bool:
        if not state or not state.strip():
            return False
        if self._redis is not None:
            key = f"athena:oauth:state:{state.strip()}"
            val = await self._redis.getdel(key)
            return val is not None
        expires = self._local.pop(state.strip(), None)
        return expires is not None and expires > time.monotonic()
