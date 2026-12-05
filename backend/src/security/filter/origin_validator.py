"""同源 Origin 校验器（对应 com.athena.security.filter.OriginValidator）。"""

from __future__ import annotations

from urllib.parse import urlparse

from starlette.requests import Request


class OriginValidator:
    """严格校验浏览器跨站写请求的 Origin / Referer 同源性。"""

    def __init__(self, public_origin: str | None = None) -> None:
        self._public_origin = self._normalize_origin(public_origin) if public_origin else None

    def is_allowed(self, request: Request) -> bool:
        origin = request.headers.get("origin")
        if not origin:
            return True
        normalized_origin = self._normalize_origin(origin)
        if not normalized_origin:
            return False
        if self._public_origin is not None:
            return normalized_origin == self._public_origin
        expected = self._normalize_origin(f"{request.url.scheme}://{request.url.netloc}")
        return normalized_origin == expected

    @staticmethod
    def _normalize_origin(raw: str | None) -> str | None:
        if not raw or not raw.strip():
            return None
        parsed = urlparse(raw.strip())
        if parsed.scheme not in {"http", "https"} or not parsed.hostname:
            return None
        port = parsed.port
        if (parsed.scheme == "http" and port == 80) or (parsed.scheme == "https" and port == 443):
            port = None
        host = parsed.hostname.lower()
        return f"{parsed.scheme}://{host}:{port}" if port else f"{parsed.scheme}://{host}"
