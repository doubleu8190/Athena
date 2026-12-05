"""登录失败限流器（对应 LoginRateLimiter.java，支持 Redis 共享与内存回退）。"""

from __future__ import annotations

import time
from collections import deque

import redis.asyncio as aioredis
from web.domain_exception import DomainException


class LoginRateLimiter:
    """按账号/IP 滑动窗口限制登录频率，防撞库与暴力破解。"""

    WINDOW_SECONDS = 300
    MAX_ATTEMPTS = 10

    def __init__(self, redis_client: aioredis.Redis | None = None) -> None:
        self._redis = redis_client
        self._local_buckets: dict[str, deque[float]] = {}

    async def check_and_record(self, key: str) -> None:
        if self._redis is not None:
            redis_key = f"athena:login:rl:{key}"
            count = await self._redis.incr(redis_key)
            if count == 1:
                await self._redis.expire(redis_key, self.WINDOW_SECONDS)
            if count > self.MAX_ATTEMPTS:
                raise DomainException(429, "too_many_login_attempts")
            return
        now = time.monotonic()
        bucket = self._local_buckets.setdefault(key, deque())
        while bucket and now - bucket[0] > self.WINDOW_SECONDS:
            bucket.popleft()
        if len(bucket) >= self.MAX_ATTEMPTS:
            raise DomainException(429, "too_many_login_attempts")
        bucket.append(now)

    async def reset(self, key: str) -> None:
        if self._redis is not None:
            await self._redis.delete(f"athena:login:rl:{key}")
            return
        self._local_buckets.pop(key, None)
