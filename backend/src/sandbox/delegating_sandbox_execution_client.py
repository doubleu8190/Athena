"""按配置自动路由远程/本地沙盒的委托客户端（对应 DelegatingSandboxExecutionClient.java）。"""

from __future__ import annotations

from config.athena_properties import AthenaProperties

from sandbox.local_process_sandbox_client import LocalProcessSandboxClient
from sandbox.remote_http_sandbox_client import RemoteHttpSandboxClient
from sandbox.sandbox_models import SandboxExecutionRequest, SandboxExecutionResult


class DelegatingSandboxExecutionClient:
    def __init__(
        self,
        properties: AthenaProperties,
        remote_client: RemoteHttpSandboxClient,
        local_client: LocalProcessSandboxClient,
    ) -> None:
        self._properties = properties
        self._remote = remote_client
        self._local = local_client

    @property
    def is_remote(self) -> bool:
        return self._properties.sandbox.mode.strip().lower() == "remote"

    @property
    def is_isolated_runtime_available(self) -> bool:
        return self.is_remote and self._remote.is_isolated_runtime_available

    async def execute(self, request: SandboxExecutionRequest) -> SandboxExecutionResult:
        if self.is_remote:
            return await self._remote.execute(request)
        return await self._local.execute(request)
