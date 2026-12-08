"""共享异步 HTTP 客户端工厂（对应 com.athena.config.HttpClientConfig）。"""

from __future__ import annotations

import httpx2

from config.athena_properties import HttpClientProperties


def _resolve_timeout_and_limits(
    *,
    timeout_seconds: float,
    http_props: HttpClientProperties | None,
    default_max_connections: int,
    default_max_keepalive: int,
) -> tuple[httpx2.Timeout, httpx2.Limits]:
    """根据可选 HttpClientProperties 解析连接池与分段超时参数。"""
    if http_props is None:
        return (
            httpx2.Timeout(timeout_seconds, connect=min(10.0, timeout_seconds)),
            httpx2.Limits(
                max_connections=default_max_connections,
                max_keepalive_connections=default_max_keepalive,
            ),
        )
    return (
        httpx2.Timeout(
            connect=http_props.connect_timeout_seconds,
            read=http_props.read_timeout_seconds,
            write=http_props.write_timeout_seconds,
            pool=http_props.pool_timeout_seconds,
        ),
        httpx2.Limits(
            max_connections=http_props.max_connections,
            max_keepalive_connections=http_props.max_keepalive_connections,
        ),
    )


class HttpClientConfig:
    """统一构造禁用重定向、带连接池限制的 httpx2.AsyncClient。"""

    @staticmethod
    def create_async_client(
        *,
        timeout_seconds: float = 30.0,
        follow_redirects: bool = False,
        transport: httpx2.AsyncBaseTransport | None = None,
        http_props: HttpClientProperties | None = None,
    ) -> httpx2.AsyncClient:
        timeout, limits = _resolve_timeout_and_limits(
            timeout_seconds=timeout_seconds,
            http_props=http_props,
            default_max_connections=64,
            default_max_keepalive=32,
        )
        return httpx2.AsyncClient(
            follow_redirects=follow_redirects,
            timeout=timeout,
            limits=limits,
            transport=transport,
        )

    @staticmethod
    def create_sync_client(
        *,
        timeout_seconds: float = 30.0,
        follow_redirects: bool = False,
        transport: httpx2.BaseTransport | None = None,
        http_props: HttpClientProperties | None = None,
    ) -> httpx2.Client:
        timeout, limits = _resolve_timeout_and_limits(
            timeout_seconds=timeout_seconds,
            http_props=http_props,
            default_max_connections=32,
            default_max_keepalive=16,
        )
        return httpx2.Client(
            follow_redirects=follow_redirects,
            timeout=timeout,
            limits=limits,
            transport=transport,
        )
