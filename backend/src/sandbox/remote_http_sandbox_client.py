"""远程 Docker 沙盒编排网关 HTTP 客户端（对应 RemoteHttpSandboxClient.java）。"""

from __future__ import annotations

import base64
import json

import httpx2

from config.athena_properties import AthenaProperties
from sandbox.sandbox_models import (
    SandboxArtifactFile,
    SandboxExecutionRequest,
    SandboxExecutionResult,
    SandboxModels,
)
from web.domain_exception import DomainException


class RemoteHttpSandboxClient:
    """对接 Go sandbox-gateway /v1/execute 协议的异步 HTTP 客户端。"""

    DEFAULT_MAX_RESPONSE_BYTES = 96 * 1024 * 1024
    GATEWAY_OVERHEAD_BUFFER_SECONDS = 15.0

    def __init__(
        self,
        properties: AthenaProperties,
        *,
        transport: httpx2.AsyncBaseTransport | None = None,
    ) -> None:
        self._properties = properties
        self._transport = transport

    @property
    def is_remote(self) -> bool:
        return True

    @property
    def is_isolated_runtime_available(self) -> bool:
        cfg = self._properties.sandbox
        return (
            cfg.mode.strip().lower() == "remote"
            and bool(cfg.endpoint.strip())
            and bool(cfg.auth_token.strip())
        )

    async def execute(self, request: SandboxExecutionRequest) -> SandboxExecutionResult:
        cfg = self._properties.sandbox
        if not cfg.endpoint.strip() or not cfg.auth_token.strip():
            raise DomainException(503, "sandbox_unavailable")
        url = f"{cfg.endpoint.strip().rstrip('/')}/v1/execute"
        timeout_sec = self._resolve_timeout_seconds(request.timeout_seconds)
        payload = self._build_payload(request, timeout_sec)
        call_timeout = float(timeout_sec) + self.GATEWAY_OVERHEAD_BUFFER_SECONDS

        try:
            async with httpx2.AsyncClient(follow_redirects=False, transport=self._transport) as client:
                resp = await client.post(
                    url,
                    headers={
                        "Content-Type": "application/json",
                        "X-Sandbox-Token": cfg.auth_token.strip(),
                    },
                    json=payload,
                    timeout=httpx2.Timeout(call_timeout, connect=10.0),
                )
        except httpx2.TimeoutException as exc:
            raise DomainException(504, "sandbox_timeout") from exc
        except httpx2.HTTPError as exc:
            raise DomainException(503, "sandbox_unavailable") from exc

        if resp.status_code in {401, 403}:
            raise DomainException(502, "sandbox_auth_failed")
        if resp.status_code == 429:
            raise DomainException(429, "sandbox_busy")
        if resp.status_code in {400, 413, 422}:
            raise DomainException(422, "sandbox_request_invalid")
        if resp.status_code < 200 or resp.status_code >= 300:
            raise DomainException(503, "sandbox_unavailable")
        if len(resp.content) > self.DEFAULT_MAX_RESPONSE_BYTES:
            raise DomainException(502, "sandbox_response_too_large")
        return self._parse_response(resp.content)

    def _resolve_timeout_seconds(self, requested: int | None) -> int:
        cfg = self._properties.sandbox
        default_sec = max(1, cfg.timeout_seconds)
        max_sec = max(default_sec, cfg.max_timeout_seconds)
        target = max(1, requested) if requested and requested > 0 else default_sec
        return min(target, max_sec)

    @staticmethod
    def _build_payload(request: SandboxExecutionRequest, timeout_sec: int) -> dict[str, object]:
        payload: dict[str, object] = {
            "runtime": SandboxModels.normalize_runtime(request.runtime),
            "parameters_json": request.parameters_json or "{}",
            "timeout_seconds": timeout_sec,
            "input_files": [
                {
                    "filename": item.filename,
                    "content_base64": base64.b64encode(item.content).decode("ascii"),
                }
                for item in request.input_files
            ],
        }
        if request.execution_id:
            payload["execution_id"] = request.execution_id
        if request.entrypoint:
            payload["entrypoint"] = request.entrypoint
        if request.package_zip_bytes:
            payload["package_zip_base64"] = base64.b64encode(request.package_zip_bytes).decode("ascii")
        if request.inline_script:
            payload["inline_script"] = request.inline_script
        return payload

    @staticmethod
    def _parse_response(raw_bytes: bytes) -> SandboxExecutionResult:
        try:
            root = json.loads(raw_bytes.decode("utf-8"))
        except Exception as exc:
            raise DomainException(503, "sandbox_unavailable") from exc
        artifacts: list[SandboxArtifactFile] = []
        for item in root.get("artifacts") or []:
            if isinstance(item, dict) and item.get("filename"):
                decoded = base64.b64decode(str(item.get("content_base64", "")))
                artifacts.append(
                    SandboxArtifactFile(
                        filename=str(item["filename"]),
                        content=decoded,
                        size_bytes=len(decoded),
                    )
                )
        return SandboxExecutionResult(
            exit_code=int(root.get("exit_code", -1)),
            timed_out=bool(root.get("timed_out", False)),
            output=str(root.get("output", "")),
            truncated=bool(root.get("truncated", False)),
            artifacts=tuple(artifacts),
            artifacts_truncated=bool(root.get("artifacts_truncated", False)),
            warnings=tuple(str(w) for w in (root.get("warnings") or []) if isinstance(w, str)),
        )
