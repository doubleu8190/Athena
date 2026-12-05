"""沙盒执行客户端抽象端口（对应 SandboxExecutionClient.java）。"""

from __future__ import annotations

from typing import Protocol

from sandbox.sandbox_models import SandboxExecutionRequest, SandboxExecutionResult


class SandboxExecutionClient(Protocol):
    @property
    def is_remote(self) -> bool: ...

    @property
    def is_isolated_runtime_available(self) -> bool: ...

    async def execute(self, request: SandboxExecutionRequest) -> SandboxExecutionResult: ...
