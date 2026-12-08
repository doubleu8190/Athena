#!/usr/bin/env python3
"""初始化 Athena 共享基础设施数据目录中的 secrets/ 凭据文件。"""

from __future__ import annotations

import base64
import os
import secrets
import sys
from pathlib import Path

INFRA_ROOT = Path(__file__).resolve().parents[1]
DATA_BOUND_SECRET_NAMES = (
    "postgres_user",
    "postgres_password",
    "minio_root_user",
    "minio_root_password",
    "mcp_secret_key",
)
RUNTIME_SECRET_NAMES = ("sandbox_auth_token", "ocr_api_key")
ALL_SECRET_NAMES = DATA_BOUND_SECRET_NAMES + RUNTIME_SECRET_NAMES


def _resolve_data_root() -> Path:
    """解析共享数据目录根路径（优先环境变量 ATHENA_DATA_DIR，默认 ../../docker_volume/athena）。"""
    raw = os.environ.get("ATHENA_DATA_DIR", "").strip()
    if raw:
        candidate = Path(raw).expanduser()
        return candidate if candidate.is_absolute() else (INFRA_ROOT / candidate).resolve()
    return (INFRA_ROOT.parents[1] / "docker_volume" / "athena").resolve()


def _generated_secret(name: str) -> str:
    """为缺失的凭据项生成本地随机秘钥或默认用户名。"""
    if name == "postgres_user":
        return "athena_dev"
    if name == "minio_root_user":
        return "athena_minio"
    if name == "mcp_secret_key":
        return base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    return secrets.token_urlsafe(32)


def _read_existing_secret(secrets_dir: Path, name: str) -> str | None:
    """读取并校验已存在的 secret 文件；不存在时返回 None。"""
    path = secrets_dir / name
    if not path.exists():
        return None
    if not path.is_file():
        raise ValueError(f"secret 文件无效：{path}")
    value = path.read_text(encoding="utf-8")
    if not value:
        raise ValueError(f"secret 文件为空：{path}")
    if path.stat().st_mode & 0o077:
        raise ValueError(f"secret 文件权限过宽，请执行 chmod 600：{path}")
    return value


def _has_existing_data(data_root: Path) -> bool:
    """判断共享 data/ 挂载目录中是否已存在持久化数据。"""
    for name in ("postgres", "redis", "minio"):
        data_path = data_root / "data" / name
        if data_path.is_dir() and next(data_path.iterdir(), None) is not None:
            return True
    return False


def _write_secret_if_missing(path: Path, value: str) -> None:
    """仅当 secret 文件不存在时创建，并固定权限为 0600。"""
    if path.exists():
        return
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as secret_file:
        secret_file.write(value)


def main() -> int:
    """初始化共享数据目录下的 secrets/ 凭据（已有数据但缺少数据绑定凭据时拒绝覆盖）。"""
    try:
        data_root = _resolve_data_root()
        secrets_dir = data_root / "secrets"
        existing = {name: _read_existing_secret(secrets_dir, name) for name in ALL_SECRET_NAMES}
        missing_data_bound = [name for name in DATA_BOUND_SECRET_NAMES if not existing.get(name)]

        if missing_data_bound and _has_existing_data(data_root):
            raise ValueError(
                f"{data_root / 'data'} 中已有持久化数据但缺少 secret（{', '.join(missing_data_bound)}）；"
                "请恢复原 secret 或清空 data/ 后重试"
            )

        missing = [name for name in ALL_SECRET_NAMES if not existing.get(name)]
        (data_root / "data").mkdir(parents=True, exist_ok=True)
        secrets_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
        secrets_dir.chmod(0o700)
        for name in missing:
            _write_secret_if_missing(secrets_dir / name, _generated_secret(name))
    except (OSError, ValueError) as error:
        print(f"共享 secret 初始化失败：{error}", file=sys.stderr)
        return 1

    print("共享 secret 文件已就绪；凭据值未输出。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
