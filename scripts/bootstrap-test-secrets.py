#!/usr/bin/env python3
"""初始化 docker/test.env 与权限受限的本地 secrets/ 凭据文件。"""

from __future__ import annotations

import base64
import os
import secrets
import shutil
import sys
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[1]
CONFIG_PATH = PROJECT_ROOT / "docker" / "test.env"
CONFIG_TEMPLATE_PATH = PROJECT_ROOT / "docker" / "test.env.example"
SECRETS_DIRECTORY = PROJECT_ROOT / "secrets"
DATA_BOUND_SECRET_NAMES = (
    "postgres_user",
    "postgres_password",
    "minio_root_user",
    "minio_root_password",
    "mcp_secret_key",
)
RUNTIME_SECRET_NAMES = ("sandbox_auth_token",)
SECRET_NAMES = DATA_BOUND_SECRET_NAMES + RUNTIME_SECRET_NAMES


def _generated_secret(name: str) -> str:
    """为缺失凭据项生成本地随机秘钥或默认用户名。"""
    if name == "postgres_user":
        return "athena_dev"
    if name == "minio_root_user":
        return "athena_minio"
    if name == "mcp_secret_key":
        return base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    return secrets.token_urlsafe(32)


def _read_existing_secret(name: str) -> str | None:
    """读取并校验已存在的 secret 文件；不存在时返回 None。"""
    path = SECRETS_DIRECTORY / name
    if not path.exists():
        return None
    if not path.is_file():
        raise ValueError(f"secret 文件无效：{path.relative_to(PROJECT_ROOT)}")
    value = path.read_text(encoding="utf-8")
    if not value:
        raise ValueError(f"secret 文件为空：{path.relative_to(PROJECT_ROOT)}")
    if path.stat().st_mode & 0o077:
        raise ValueError(f"secret 文件权限过宽，请执行 chmod 600：{path.relative_to(PROJECT_ROOT)}")
    return value


def _has_existing_data() -> bool:
    """判断 Compose 数据挂载目录中是否已存在持久化数据。"""
    for name in ("postgres", "redis", "minio"):
        data_path = PROJECT_ROOT / "data" / name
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
    """初始化 docker/test.env（如缺失）及缺失的本地 secret 文件。"""
    try:
        config_exists = CONFIG_PATH.exists()
        if not config_exists and not CONFIG_TEMPLATE_PATH.is_file():
            raise ValueError("未找到 docker/test.env 或其模板；未创建任何文件")

        existing = {name: _read_existing_secret(name) for name in SECRET_NAMES}
        missing_data_bound = [
            name for name in DATA_BOUND_SECRET_NAMES if not existing.get(name)
        ]
        if missing_data_bound and _has_existing_data():
            raise ValueError(
                f"data/ 中已有持久化数据但缺少 secret（{', '.join(missing_data_bound)}）；请恢复原 secret 或清空 data/ 后重试"
            )
        missing = [name for name, val in existing.items() if not val]

        if not config_exists:
            CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(CONFIG_TEMPLATE_PATH, CONFIG_PATH)
            CONFIG_PATH.chmod(0o600)

        SECRETS_DIRECTORY.mkdir(mode=0o700, parents=True, exist_ok=True)
        SECRETS_DIRECTORY.chmod(0o700)
        for name in missing:
            _write_secret_if_missing(SECRETS_DIRECTORY / name, _generated_secret(name))
    except (OSError, ValueError) as error:
        print(f"本地 secret 初始化失败：{error}", file=sys.stderr)
        return 1

    print("本地 secret 文件已就绪；凭据值未输出。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
