"""沙盒执行领域常量、审批哈希计算与 DTO（对应 SandboxModels.java）。"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any

from web.domain_exception import DomainException

from common.hashes import Hashes


@dataclass(frozen=True, slots=True)
class SandboxInputFile:
    filename: str
    content: bytes


@dataclass(frozen=True, slots=True)
class SandboxArtifactFile:
    filename: str
    content: bytes
    size_bytes: int


@dataclass(frozen=True, slots=True)
class SandboxExecutionRequest:
    execution_id: str | None = None
    runtime: str = "auto"
    entrypoint: str | None = None
    package_zip_bytes: bytes | None = None
    inline_script: str | None = None
    parameters_json: str = "{}"
    timeout_seconds: int | None = None
    input_files: tuple[SandboxInputFile, ...] = ()


@dataclass(frozen=True, slots=True)
class SandboxExecutionResult:
    exit_code: int
    timed_out: bool
    output: str
    truncated: bool
    artifacts: tuple[SandboxArtifactFile, ...] = ()
    artifacts_truncated: bool = False
    warnings: tuple[str, ...] = ()


@dataclass(frozen=True, slots=True)
class SavedArtifactInfo:
    file_id: str
    filename: str
    mime_type: str
    size_bytes: int
    output_index: int

    def to_dict(self) -> dict[str, Any]:
        return {
            "file_id": self.file_id,
            "filename": self.filename,
            "mime_type": self.mime_type,
            "size_bytes": self.size_bytes,
            "output_index": self.output_index,
        }


@dataclass(frozen=True, slots=True)
class SafeSandboxApprovalProjection:
    can_approve: bool
    runtime: str
    purpose: str | None
    script: str
    script_sha256: str
    line_count: int
    char_count: int
    input_file_ids: tuple[str, ...] = ()
    timeout_seconds: int | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "can_approve": self.can_approve,
            "runtime": self.runtime,
            "purpose": self.purpose,
            "script": self.script,
            "script_sha256": self.script_sha256,
            "line_count": self.line_count,
            "char_count": self.char_count,
            "input_file_ids": list(self.input_file_ids),
            "timeout_seconds": self.timeout_seconds,
        }


class SandboxModels:
    """沙盒运行时常量、路径校验与完整代码审批哈希计算。"""

    SANDBOX_EXECUTE_TOOL_ID = "builtin_sandbox_execute"
    SANDBOX_EXECUTE_MODEL_NAME = "sandbox_execute"
    ALLOWED_RUNTIMES = frozenset({"python", "bash", "sh", "node", "auto"})
    ALLOWED_SCRIPT_EXTENSIONS = frozenset({".py", ".sh", ".bash", ".js", ".mjs", ".cjs"})
    MAX_INLINE_SCRIPT_CHARS = 64_000
    MAX_LOG_BYTES = 512 * 1024
    MAX_OUTPUT_CHARS = 32_000

    @classmethod
    def is_supported_script_path(cls, path: str | None) -> bool:
        if not path or not path.strip():
            return False
        from skill.runtime.skill_package_service import SkillPackageService

        try:
            normalized = SkillPackageService.validate_member_path(path, allow_root=False)
        except DomainException:
            return False
        return normalized.startswith("scripts/") and normalized.lower().endswith(
            tuple(cls.ALLOWED_SCRIPT_EXTENSIONS)
        )

    @staticmethod
    def infer_runtime_from_path(path: str | None) -> str:
        if not path:
            return "auto"
        lower = path.strip().lower()
        if lower.endswith(".py"):
            return "python"
        if lower.endswith((".sh", ".bash")):
            return "bash"
        if lower.endswith((".js", ".mjs", ".cjs")):
            return "node"
        return "auto"

    @classmethod
    def normalize_runtime(cls, raw: str | None) -> str:
        if not raw or not raw.strip():
            return "auto"
        val = raw.strip().lower()
        if val not in cls.ALLOWED_RUNTIMES:
            raise DomainException(422, "sandbox_runtime_unsupported")
        return val

    @classmethod
    def is_sandbox_execute_call(cls, tool_id: str | None, model_name: str | None) -> bool:
        return (
            tool_id == cls.SANDBOX_EXECUTE_TOOL_ID
            or model_name == cls.SANDBOX_EXECUTE_MODEL_NAME
            or model_name == cls.SANDBOX_EXECUTE_TOOL_ID
        )

    @staticmethod
    def merge_input_file_ids(
        run_input_file_ids: Sequence[str] | None, raw_explicit_ids: object
    ) -> tuple[str, ...]:
        merged: list[str] = []
        seen: set[str] = set()
        if isinstance(raw_explicit_ids, (list, tuple)):
            for item in raw_explicit_ids:
                if isinstance(item, str) and item.strip():
                    val = item.strip()
                    if val not in seen:
                        seen.add(val)
                        merged.append(val)
        if run_input_file_ids:
            for item in run_input_file_ids:
                if isinstance(item, str) and item.strip():
                    val = item.strip()
                    if val not in seen:
                        seen.add(val)
                        merged.append(val)
        return tuple(merged)

    @staticmethod
    def extract_explicit_timeout_seconds(raw_timeout: object) -> int | None:
        if isinstance(raw_timeout, (int, float)) and not isinstance(raw_timeout, bool):
            return max(1, int(raw_timeout))
        return None

    @staticmethod
    def compute_sandbox_approval_hash(
        normalized_runtime: str | None,
        script: str | None,
        merged_input_file_ids: Sequence[str] | None,
        explicit_timeout_seconds: int | None,
    ) -> str:
        rt = normalized_runtime if normalized_runtime is not None else "python"
        sc = script if script is not None else ""
        timeout_part = str(explicit_timeout_seconds) if explicit_timeout_seconds is not None else ""
        files = list(merged_input_file_ids) if merged_input_file_ids is not None else []
        parts = [
            "sandbox_approval_v1\n",
            f"{len(rt)}:{rt}\n",
            f"{len(timeout_part)}:{timeout_part}\n",
            f"{len(files)}\n",
        ]
        for f in files:
            safe = f if f is not None else ""
            parts.append(f"{len(safe)}:{safe}\n")
        parts.append(f"{len(sc)}:{sc}")
        return Hashes.sha256_hex("".join(parts))

    @staticmethod
    def count_script_lines(script: str | None) -> int:
        return 0 if not script else script.count("\n") + 1
