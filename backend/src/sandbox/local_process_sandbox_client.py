"""本地进程沙盒客户端（对应 LocalProcessSandboxClient.java，仅用于开发期受控 Skill 脚本）。"""

from __future__ import annotations

import asyncio
import io
import os
import stat
import sys
import tempfile
import zipfile
from pathlib import Path, PurePosixPath

from config.athena_properties import AthenaProperties
from web.domain_exception import DomainException

from sandbox.sandbox_models import (
    SandboxArtifactFile,
    SandboxExecutionRequest,
    SandboxExecutionResult,
    SandboxModels,
)


class LocalProcessSandboxClient:
    """本地开发回退执行器；is_isolated_runtime_available 恒为 False 以阻断宿主机跑即时脚本。"""

    MAX_ZIP_FILES = 200
    MAX_ZIP_UNCOMPRESSED_BYTES = 50 * 1024 * 1024

    def __init__(self, properties: AthenaProperties | None = None) -> None:
        self._properties = properties or AthenaProperties()

    @property
    def is_remote(self) -> bool:
        return False

    @property
    def is_isolated_runtime_available(self) -> bool:
        return False

    async def execute(self, request: SandboxExecutionRequest) -> SandboxExecutionResult:
        # 阻断无 Skill 包的即时脚本在宿主机直接执行
        if request.inline_script is not None and not request.package_zip_bytes:
            raise DomainException(403, "sandbox_isolation_required")
        if not request.package_zip_bytes:
            raise DomainException(422, "sandbox_request_invalid")

        runtime = SandboxModels.normalize_runtime(request.runtime)
        timeout = float(request.timeout_seconds or self._properties.sandbox.timeout_seconds or 60)

        with tempfile.TemporaryDirectory(prefix="athena-local-sandbox-") as tmp:
            workspace = Path(tmp).resolve()
            inputs_dir = workspace / "inputs"
            outputs_dir = workspace / "outputs"
            inputs_dir.mkdir(parents=True, exist_ok=True)
            outputs_dir.mkdir(parents=True, exist_ok=True)

            # 1. 安全解包 Skill ZIP 到隔离工作目录（防 Zip-Slip 与符号链接逃逸）
            effective_entrypoint = self._validate_zip_member_path(
                request.entrypoint or "", allow_dir=False
            )
            self._extract_package_safely(request.package_zip_bytes, workspace)

            # 2. 扁平化写入输入文件到 inputs/
            allocated_inputs: set[str] = set()
            input_suffixes: dict[str, int] = {}
            for item in request.input_files:
                safe_name = self._dedupe_filename(
                    self._sanitize_flat_filename(item.filename),
                    allocated_inputs,
                    input_suffixes,
                )
                dest = (inputs_dir / safe_name).resolve()
                if not dest.is_relative_to(inputs_dir):
                    raise DomainException(422, "sandbox_request_invalid")
                dest.write_bytes(item.content)

            # 3. 写入 params.json 并校验入口脚本
            params_json = (
                request.parameters_json.strip()
                if request.parameters_json and request.parameters_json.strip()
                else "{}"
            )
            (workspace / "params.json").write_text(params_json, encoding="utf-8")

            script_path = (workspace / effective_entrypoint).resolve()
            if not script_path.is_relative_to(workspace) or not script_path.is_file():
                raise DomainException(404, "sandbox_entrypoint_missing")

            # 4. 构造清洗后的最小环境变量，严禁透传宿主机 ATHENA_* 敏感凭据
            env = self._build_sanitized_env(workspace, inputs_dir, outputs_dir, params_json)
            executable = self._resolve_executable(runtime, effective_entrypoint)

            proc = await asyncio.create_subprocess_exec(
                executable,
                str(script_path),
                cwd=str(workspace),
                env=env,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.STDOUT,
            )
            try:
                stdout_bytes, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout)
                output, truncated = self._decode_and_truncate_output(stdout_bytes)
                artifacts, artifacts_truncated = self._collect_artifacts(outputs_dir)
                return SandboxExecutionResult(
                    exit_code=proc.returncode or 0,
                    timed_out=False,
                    output=output,
                    truncated=truncated,
                    artifacts=artifacts,
                    artifacts_truncated=artifacts_truncated,
                )
            except TimeoutError:
                proc.kill()
                await proc.wait()
                return SandboxExecutionResult(
                    exit_code=-1,
                    timed_out=True,
                    output="",
                    truncated=False,
                )

    @classmethod
    def _extract_package_safely(cls, zip_bytes: bytes, workspace: Path) -> None:
        workspace_resolved = workspace.resolve()
        try:
            zf = zipfile.ZipFile(io.BytesIO(zip_bytes))
        except zipfile.BadZipFile as exc:
            raise DomainException(422, "skill_package_invalid_zip") from exc

        file_count = 0
        total_bytes = 0
        with zf:
            for info in zf.infolist():
                # 拒绝符号链接条目，防止软链接穿透工作目录
                mode = (info.external_attr >> 16) & 0o170000
                if mode == stat.S_IFLNK:
                    raise DomainException(422, "skill_zip_path_invalid")

                safe_rel = cls._validate_zip_member_path(
                    info.filename, allow_dir=info.is_dir()
                )
                if not safe_rel or info.is_dir():
                    continue

                file_count += 1
                if file_count > cls.MAX_ZIP_FILES:
                    raise DomainException(422, "skill_package_too_many_files")

                dest = (workspace_resolved / safe_rel).resolve()
                if not dest.is_relative_to(workspace_resolved):
                    raise DomainException(422, "skill_zip_path_invalid")

                data = zf.read(info)
                total_bytes += len(data)
                if total_bytes > cls.MAX_ZIP_UNCOMPRESSED_BYTES:
                    raise DomainException(422, "skill_package_too_large")

                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)

    @staticmethod
    def _validate_zip_member_path(raw_path: str, *, allow_dir: bool) -> str:
        normalized = (raw_path or "").replace("\\", "/").strip()
        if allow_dir:
            normalized = normalized.rstrip("/")
        if not normalized or normalized.startswith("/") or "\x00" in normalized:
            raise DomainException(422, "skill_zip_path_invalid")
        # 禁止 Windows 盘符路径（如 C:/foo）
        if len(normalized) >= 2 and normalized[1] == ":":
            raise DomainException(422, "skill_zip_path_invalid")
        parts = PurePosixPath(normalized).parts
        if any(p in {"", ".", ".."} for p in parts):
            raise DomainException(422, "skill_zip_path_invalid")
        return "/".join(parts)

    @staticmethod
    def _build_sanitized_env(
        workspace: Path, inputs_dir: Path, outputs_dir: Path, params_json: str
    ) -> dict[str, str]:
        safe_tmp = os.environ.get("TMPDIR") or "/tmp"
        env: dict[str, str] = {
            "HOME": safe_tmp,
            "TMPDIR": safe_tmp,
            "MPLBACKEND": "Agg",
            "LANG": "C.UTF-8",
            "LC_ALL": "C.UTF-8",
            "PYTHONIOENCODING": "utf-8",
            "ATHENA_SKILL_WORK_DIR": str(workspace),
            "ATHENA_SANDBOX_PARAMS_FILE": str(workspace / "params.json"),
            "ATHENA_SANDBOX_INPUT_DIR": str(inputs_dir),
            "ATHENA_SANDBOX_OUTPUT_DIR": str(outputs_dir),
            "ATHENA_PARAMS_JSON": params_json,
            "ATHENA_SKILL_PARAMETERS": params_json,
        }
        if path_env := os.environ.get("PATH"):
            env["PATH"] = path_env
        return env

    @staticmethod
    def _resolve_executable(runtime: str, entrypoint: str) -> str:
        effective = (
            SandboxModels.infer_runtime_from_path(entrypoint) if runtime == "auto" else runtime
        )
        if effective == "python":
            return sys.executable
        if effective == "node":
            return "node"
        if effective == "sh":
            return "sh"
        if effective == "bash":
            return "bash"
        return sys.executable

    @staticmethod
    def _decode_and_truncate_output(stdout_bytes: bytes) -> tuple[str, bool]:
        if len(stdout_bytes) > SandboxModels.MAX_LOG_BYTES:
            sliced = stdout_bytes[: SandboxModels.MAX_LOG_BYTES]
            return sliced.decode("utf-8", errors="replace"), True
        return stdout_bytes.decode("utf-8", errors="replace"), False

    def _collect_artifacts(
        self, outputs_dir: Path
    ) -> tuple[tuple[SandboxArtifactFile, ...], bool]:
        if not outputs_dir.is_dir():
            return (), False
        cfg = self._properties.sandbox
        max_files = cfg.max_artifacts
        max_single = cfg.max_artifact_bytes
        max_total = cfg.max_artifacts_total_bytes

        artifacts: list[SandboxArtifactFile] = []
        artifacts_truncated = False
        allocated_names: set[str] = set()
        next_suffix: dict[str, int] = {}
        total_bytes = 0

        candidates = sorted(
            (p for p in outputs_dir.rglob("*") if p != outputs_dir),
            key=lambda p: p.as_posix(),
        )
        for path in candidates:
            if path.is_symlink() or not path.is_file():
                continue
            if len(artifacts) >= max_files:
                artifacts_truncated = True
                break
            size = path.stat().st_size
            if size > max_single or total_bytes + size > max_total:
                artifacts_truncated = True
                continue
            rel = path.relative_to(outputs_dir).as_posix()
            flat = self._sanitize_flat_filename(rel.replace("/", "_"))
            unique_name = self._dedupe_filename(flat, allocated_names, next_suffix)
            data = path.read_bytes()
            total_bytes += len(data)
            artifacts.append(
                SandboxArtifactFile(filename=unique_name, content=data, size_bytes=len(data))
            )
        return tuple(artifacts), artifacts_truncated

    @staticmethod
    def _sanitize_flat_filename(raw: str) -> str:
        base = Path(raw.replace("\\", "/")).name.strip()
        if not base or base in {".", ".."} or len(base) > 255:
            raise DomainException(422, "sandbox_request_invalid")
        return base

    @staticmethod
    def _dedupe_filename(
        filename: str, allocated_lower: set[str], next_suffix: dict[str, int]
    ) -> str:
        base_key = filename.lower()
        if base_key not in allocated_lower:
            allocated_lower.add(base_key)
            return filename
        stem, ext = os.path.splitext(filename)
        idx = max(2, next_suffix.get(base_key, 2))
        while True:
            candidate = f"{stem}_{idx}{ext}"
            idx += 1
            cand_key = candidate.lower()
            if cand_key not in allocated_lower:
                allocated_lower.add(cand_key)
                next_suffix[base_key] = idx
                return candidate
