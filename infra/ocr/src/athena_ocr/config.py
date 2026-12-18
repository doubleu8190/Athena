"""OCR 服务环境变量配置与生产安全护栏。"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

DEFAULT_MAX_FILE_BYTES = 20 * 1024 * 1024


def _parse_bool(raw: str | None, default: bool) -> bool:
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _parse_int(raw: str | None, default: int, *, minimum: int = 0) -> int:
    if raw is None or not raw.strip():
        return default
    value = int(raw.strip())
    if value < minimum:
        raise ValueError(f"配置项整数值不能小于 {minimum}: {value}")
    return value


def _parse_float(raw: str | None, default: float, *, minimum: float = 0.0) -> float:
    if raw is None or not raw.strip():
        return default
    value = float(raw.strip())
    if value < minimum:
        raise ValueError(f"配置项浮点值不能小于 {minimum}: {value}")
    return value


@dataclass(frozen=True, slots=True)
class OcrSettings:
    """Athena_OCR 运行时配置。"""

    env: str = "development"
    api_keys: tuple[str, ...] = ()
    device: str = "cpu"
    model_cache_dir: str = "/app/models/cache"
    preload_on_startup: bool = True
    max_concurrency: int = 2
    queue_timeout_seconds: float = 30.0
    request_timeout_seconds: float = 120.0
    max_file_bytes: int = DEFAULT_MAX_FILE_BYTES
    max_pages_per_request: int = 20
    max_image_pixels: int = 40_000_000
    rate_limit_per_minute: int = 60
    default_dpi: int = 200
    default_min_text_chars: int = 20

    @property
    def is_production(self) -> bool:
        return self.env.strip().lower() == "production"

    @classmethod
    def from_env(cls) -> OcrSettings:
        raw_keys = os.getenv("OCR_API_KEYS", "")
        if not raw_keys.strip():
            keys_file = os.getenv("OCR_API_KEYS_FILE", "").strip()
            if keys_file:
                key_path = Path(keys_file)
                if key_path.is_file():
                    raw_keys = key_path.read_text(encoding="utf-8")
        api_keys = tuple(
            k.strip() for line in raw_keys.splitlines() for k in line.split(",") if k.strip()
        )
        env = (os.getenv("OCR_ENV", "development") or "development").strip()
        device = (os.getenv("OCR_DEVICE", "cpu") or "cpu").strip().lower()
        if device not in {"cpu", "gpu"}:
            raise ValueError(f"不支持的 OCR_DEVICE: {device}")

        settings = cls(
            env=env,
            api_keys=api_keys,
            device=device,
            model_cache_dir=(os.getenv("OCR_MODEL_CACHE_DIR", "/app/models/cache") or "").strip()
            or "/app/models/cache",
            preload_on_startup=_parse_bool(os.getenv("OCR_PRELOAD_ON_STARTUP"), True),
            max_concurrency=_parse_int(os.getenv("OCR_MAX_CONCURRENCY"), 2, minimum=1),
            queue_timeout_seconds=_parse_float(
                os.getenv("OCR_QUEUE_TIMEOUT_SECONDS"), 30.0, minimum=0.1
            ),
            request_timeout_seconds=_parse_float(
                os.getenv("OCR_REQUEST_TIMEOUT_SECONDS"), 120.0, minimum=1.0
            ),
            max_file_bytes=_parse_int(
                os.getenv("OCR_MAX_FILE_BYTES"), DEFAULT_MAX_FILE_BYTES, minimum=1024
            ),
            max_pages_per_request=_parse_int(
                os.getenv("OCR_MAX_PAGES_PER_REQUEST"), 20, minimum=1
            ),
            max_image_pixels=_parse_int(
                os.getenv("OCR_MAX_IMAGE_PIXELS"), 40_000_000, minimum=10_000
            ),
            rate_limit_per_minute=_parse_int(
                os.getenv("OCR_RATE_LIMIT_PER_MINUTE"), 60, minimum=0
            ),
            default_dpi=_parse_int(os.getenv("OCR_DEFAULT_DPI"), 200, minimum=72),
            default_min_text_chars=_parse_int(
                os.getenv("OCR_DEFAULT_MIN_TEXT_CHARS"), 20, minimum=0
            ),
        )
        # 生产环境强制要求配置至少一个 API Key，防止未鉴权暴露推理接口
        if settings.is_production and not settings.api_keys:
            raise RuntimeError("production 模式下必须配置非空的 OCR_API_KEYS")
        return settings
