"""预下载 PaddleOCR 模型并校验 models/manifest.json 中的文件 SHA-256。"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_manifest(cache_dir: Path, manifest_path: Path) -> None:
    """校验缓存目录下已下载的 PP-OCRv6_medium 模型文件哈希。"""
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    models: dict[str, dict[str, str]] = manifest.get("models", {})
    for model_name, expected_files in models.items():
        matched_dirs = list(cache_dir.rglob(model_name))
        if not matched_dirs:
            raise FileNotFoundError(f"未找到模型目录: {model_name} (cache={cache_dir})")
        model_dir = matched_dirs[0]
        for filename, expected_sha in expected_files.items():
            target = model_dir / filename
            if not target.is_file():
                raise FileNotFoundError(f"缺少模型文件: {target}")
            actual_sha = _sha256(target)
            if actual_sha != expected_sha:
                raise ValueError(
                    f"模型文件 SHA-256 校验失败: {target} (expected={expected_sha}, actual={actual_sha})"
                )


def main() -> None:
    cache_dir = Path(os.getenv("OCR_MODEL_CACHE_DIR", "/app/models/cache"))
    cache_dir.mkdir(parents=True, exist_ok=True)
    os.environ.setdefault("PADDLE_PDX_CACHE_HOME", str(cache_dir))

    from athena_ocr.config import OcrSettings
    from athena_ocr.engine import OcrEngine

    settings = OcrSettings.from_env()
    engine = OcrEngine(settings)
    engine.startup()

    manifest_path = Path(__file__).resolve().parent.parent / "models" / "manifest.json"
    if manifest_path.is_file():
        verify_manifest(cache_dir, manifest_path)


if __name__ == "__main__":
    main()
