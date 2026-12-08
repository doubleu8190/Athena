"""真实 PaddleOCR 模型端到端验证（默认跳过，需显式 -m real_ocr 运行）。"""

from __future__ import annotations

import io

import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

from athena_ocr.config import OcrSettings
from athena_ocr.main import create_app


@pytest.mark.real_ocr
def test_real_paddleocr_image_recognition() -> None:
    img = Image.new("RGB", (320, 100), color=(255, 255, 255))
    draw = ImageDraw.Draw(img)
    draw.text((20, 35), "ATHENA OCR TEST 2026", fill=(0, 0, 0))
    buf = io.BytesIO()
    img.save(buf, format="PNG")

    app = create_app(settings=OcrSettings(preload_on_startup=True))
    with TestClient(app) as client:
        resp = client.post(
            "/v1/ocr/recognize",
            files={"file": ("real.png", buf.getvalue(), "image/png")},
            data={"include_details": "true"},
        )
        assert resp.status_code == 200
        text = resp.json()["text"].upper()
        assert "ATHENA" in text or "2026" in text
