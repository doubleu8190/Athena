from __future__ import annotations

import secrets
import threading
import time
from typing import Any

import httpx

from .models import RagExecuteResponse, VariantConfig

RETRYABLE_STATUS_CODES = {429, 503}
MAX_EXECUTE_RETRIES = 2
RETRY_BACKOFF_BASE_SECONDS = 0.2


class AthenaApiError(RuntimeError):
    def __init__(self, status_code: int, code: str, trace_id: str, message: str = "") -> None:
        self.status_code = status_code
        self.code = code
        self.trace_id = trace_id
        detail = message or f"HTTP {status_code} code={code} trace_id={trace_id}"
        super().__init__(detail)


def _extract_error_code(resp: httpx.Response) -> str:
    try:
        body = resp.json()
    except ValueError:
        return "http_error"
    if isinstance(body, dict):
        for key in ("code", "detail", "error"):
            val = body.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()
    return "http_error"


def build_traceparent(trace_id: str | None = None) -> tuple[str, str]:
    tid = trace_id if trace_id and len(trace_id) == 32 else secrets.token_hex(16)
    span_id = secrets.token_hex(8)
    return tid, f"00-{tid}-{span_id}-01"


class AthenaRagClient:
    def __init__(
        self,
        base_url: str,
        email: str | None = None,
        password: str | None = None,
        bearer_token: str | None = None,
        session_token: str | None = None,
        session_cookie_name: str = "athena_session",
        timeout_seconds: float = 120.0,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.email = email
        self.password = password
        self.bearer_token = bearer_token
        self.session_token = session_token
        self.session_cookie_name = session_cookie_name
        self.timeout_seconds = timeout_seconds
        self._authenticated = bool(bearer_token or session_token)
        self._cookie_snapshot: dict[str, str] = (
            {session_cookie_name: session_token} if session_token else {}
        )
        self._auth_lock = threading.Lock()
        self._clients_lock = threading.Lock()
        self._thread_local = threading.local()
        self._thread_clients: list[httpx.Client] = []
        self._client = httpx.Client(base_url=self.base_url, timeout=timeout_seconds)

    def close(self) -> None:
        self._client.close()
        with self._clients_lock:
            for c in self._thread_clients:
                c.close()
            self._thread_clients.clear()

    def ensure_authenticated(self) -> None:
        if self._authenticated:
            return
        with self._auth_lock:
            if self._authenticated:
                return
            if not self.email or not self.password:
                raise ValueError("需要提供 session_token、bearer_token 或 email/password 用于 Athena 鉴权")
            resp = self._client.post(
                "/api/v1/auth/login",
                json={"email": self.email, "password": self.password},
            )
            resp.raise_for_status()
            data = resp.json() if resp.content else {}
            token = data.get("access_token") or data.get("token") if isinstance(data, dict) else None
            if token:
                self.bearer_token = str(token)
                self._authenticated = True
                return
            if self._client.cookies:
                self._cookie_snapshot = {k: v for k, v in self._client.cookies.items()}
                self._authenticated = True
                return
            raise RuntimeError("登录响应既未包含会话 Cookie 也未包含 access_token/token 字段")

    def execute_rag(
        self,
        query: str,
        variant: VariantConfig,
        default_kb_ids: list[str] | None = None,
        trace_id: str | None = None,
    ) -> RagExecuteResponse:
        self.ensure_authenticated()
        tid, _ = build_traceparent(trace_id)
        base_headers: dict[str, str] = {}
        if self.bearer_token:
            base_headers["Authorization"] = f"Bearer {self.bearer_token}"

        payload: dict[str, Any] = {
            "graph_slug": variant.graph_slug,
            "user_query": query,
        }
        if variant.graph_version_id:
            payload["graph_version_id"] = variant.graph_version_id
        kb_ids = variant.knowledge_base_ids if variant.knowledge_base_ids is not None else default_kb_ids
        if kb_ids is not None:
            payload["knowledge_base_ids"] = kb_ids
        if variant.model_profile_id:
            payload["model_profile_id"] = variant.model_profile_id
        if variant.retrieval_options:
            payload["retrieval_options"] = variant.retrieval_options

        resp = self._post_with_retry(payload, base_headers, tid)
        if resp.status_code >= 400:
            raise AthenaApiError(resp.status_code, _extract_error_code(resp), tid)
        body = resp.json()
        if not body.get("trace_id"):
            body["trace_id"] = tid
        return RagExecuteResponse.model_validate(body)

    def close_thread_client(self) -> None:
        """Close and unregister the current thread's cookie-mode client.

        In cookie mode, callers using ephemeral threads should invoke this before
        thread exit; prefer a fixed-size thread pool when possible.
        """
        existing = getattr(self._thread_local, "cookie_client", None)
        if existing is None:
            return
        self._thread_local.cookie_client = None
        with self._clients_lock:
            if existing in self._thread_clients:
                self._thread_clients.remove(existing)
        existing.close()

    def _get_cookie_client(self) -> httpx.Client:
        # Cookie mode keeps one httpx.Client per thread; prefer a fixed thread pool
        # or call close_thread_client() before exiting ephemeral threads.
        existing = getattr(self._thread_local, "cookie_client", None)
        if existing is not None:
            return existing
        created = httpx.Client(
            base_url=self.base_url,
            timeout=self.timeout_seconds,
            cookies=self._cookie_snapshot,
        )
        self._thread_local.cookie_client = created
        with self._clients_lock:
            self._thread_clients.append(created)
        return created

    def _post_with_retry(
        self, payload: dict[str, Any], base_headers: dict[str, str], trace_id: str
    ) -> httpx.Response:
        for attempt in range(MAX_EXECUTE_RETRIES + 1):
            _, traceparent = build_traceparent(trace_id)
            attempt_headers = {**base_headers, "traceparent": traceparent}
            client = self._client if self.bearer_token else self._get_cookie_client()
            resp = client.post(
                "/api/v1/admin/graphs/rag/execute", json=payload, headers=attempt_headers
            )
            if resp.status_code not in RETRYABLE_STATUS_CODES or attempt == MAX_EXECUTE_RETRIES:
                return resp
            time.sleep(RETRY_BACKOFF_BASE_SECONDS * (2**attempt))
        return resp
