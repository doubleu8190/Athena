"""共享异步 HTTP 客户端工厂（对应 com.athena.config.HttpClientConfig）。"""

from __future__ import annotations

import httpx2


class HttpClientConfig:
    """统一构造禁用重定向、带连接池限制的 httpx2.AsyncClient。"""

    @staticmethod
    def create_async_client(
        *,
        timeout_seconds: float = 30.0,
        follow_redirects: bool = False,
        transport: httpx2.AsyncBaseTransport | None = None,
    ) -> httpx2.AsyncClient:
        return httpx2.AsyncClient(
            follow_redirects=follow_redirects,
            timeout=httpx2.Timeout(timeout_seconds, connect=min(10.0, timeout_seconds)),
            limits=httpx2.Limits(max_connections=64, max_keepalive_connections=32),
            transport=transport,
        )

    @staticmethod
    def create_sync_client(
        *,
        timeout_seconds: float = 30.0,
        follow_redirects: bool = False,
        transport: httpx2.BaseTransport | None = None,
    ) -> httpx2.Client:
        return httpx2.Client(
            follow_redirects=follow_redirects,
            timeout=httpx2.Timeout(timeout_seconds, connect=min(10.0, timeout_seconds)),
            limits=httpx2.Limits(max_connections=32, max_keepalive_connections=16),
            transport=transport,
        )
