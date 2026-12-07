"""Athena_OCR REST API 契约、鉴权、限流与并发边界测试。"""

from __future__ import annotations

import base64
import io
import time

import pypdfium2 as pdfium
from fastapi.testclient import TestClient
from PIL import Image

from athena_ocr.config import OcrSettings
from athena_ocr.main import create_app
from athena_ocr.schemas import OcrTextLine


class _FakeBackend:
    def __init__(self, delay_seconds: float = 0.0) -> None:
        self.calls = 0
        self._delay = delay_seconds

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        if self._delay > 0:
            time.sleep(self._delay)
        self.calls += 1
        w, h = image.size
        return [
            OcrTextLine(
                text=f"OCR 第 {self.calls} 次识别 ({w}x{h})",
                confidence=0.98,
                bbox=[[0.0, 0.0], [100.0, 0.0], [100.0, 20.0], [0.0, 20.0]],
            )
        ]


def _make_png_bytes() -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (64, 48), color=(240, 240, 240)).save(buf, format="PNG")
    return buf.getvalue()


def _make_pdf_bytes(pages: int = 2) -> bytes:
    doc = pdfium.PdfDocument.new()
    try:
        for _ in range(pages):
            doc.new_page(200, 200)
        buf = io.BytesIO()
        doc.save(buf)
        return buf.getvalue()
    finally:
        doc.close()


def test_healthz_readyz_and_multipart_image_recognize() -> None:
    backend = _FakeBackend()
    app = create_app(
        settings=OcrSettings(
            api_keys=("secret-key-1", "secret-key-2"),
            preload_on_startup=False,
        ),
        backend=backend,
    )
    with TestClient(app) as client:
        assert client.get("/healthz").status_code == 200
        assert client.get("/readyz").status_code == 200

        # 未携带 Key 返回 401
        unauth = client.post(
            "/v1/ocr/recognize",
            files={"file": ("test.png", _make_png_bytes(), "image/png")},
        )
        assert unauth.status_code == 401
        assert unauth.json()["error"]["code"] == "ocr_unauthorized"

        # Bearer Key 成功且默认不返回 details
        ok = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer secret-key-1"},
            files={"file": ("test.png", _make_png_bytes(), "image/png")},
        )
        assert ok.status_code == 200
        body = ok.json()
        assert body["file_type"] == "image"
        assert body["total_pages"] == 1
        assert body["processed_pages"] == 1
        assert "OCR 第 1 次识别" in body["text"]
        assert "details" not in body["pages"][0]

        # X-API-Key + include_details=true 返回坐标框与置信度
        with_details = client.post(
            "/v1/ocr/recognize",
            headers={"X-API-Key": "secret-key-2"},
            files={"file": ("test.png", _make_png_bytes(), "image/png")},
            data={"include_details": "true"},
        )
        assert with_details.status_code == 200
        details = with_details.json()["pages"][0]["details"]
        assert len(details) == 1
        assert details[0]["confidence"] == 0.98


def test_pdf_batch_pages_and_base64_endpoint() -> None:
    backend = _FakeBackend()
    app = create_app(
        settings=OcrSettings(
            api_keys=("k1",),
            max_pages_per_request=2,
            preload_on_startup=False,
        ),
        backend=backend,
    )
    pdf_bytes = _make_pdf_bytes(3)
    with TestClient(app) as client:
        # 超过单次页数上限 2 页时返回 422
        too_many = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer k1"},
            files={"file": ("big.pdf", pdf_bytes, "application/pdf")},
        )
        assert too_many.status_code == 422
        assert too_many.json()["error"]["code"] == "ocr_page_limit_exceeded"

        # 指定 pages=1,3 正常分批识别
        batch = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer k1"},
            files={"file": ("big.pdf", pdf_bytes, "application/pdf")},
            data={"pages": "1,3"},
        )
        assert batch.status_code == 200
        res = batch.json()
        assert res["total_pages"] == 3
        assert res["processed_pages"] == 2
        assert [p["page"] for p in res["pages"]] == [1, 3]

        # Base64 接口
        b64_resp = client.post(
            "/v1/ocr/recognize/base64",
            headers={"Authorization": "Bearer k1"},
            json={
                "filename": "img.png",
                "content_base64": base64.b64encode(_make_png_bytes()).decode(),
                "include_details": True,
            },
        )
        assert b64_resp.status_code == 200
        assert b64_resp.json()["file_type"] == "image"


def test_rate_limit_and_file_size_limit() -> None:
    backend = _FakeBackend()
    app = create_app(
        settings=OcrSettings(
            api_keys=("k1",),
            rate_limit_per_minute=2,
            max_file_bytes=2048,
            preload_on_startup=False,
        ),
        backend=backend,
    )
    png_bytes = _make_png_bytes()
    with TestClient(app) as client:
        # 前两次正常
        for _ in range(2):
            r = client.post(
                "/v1/ocr/recognize",
                headers={"Authorization": "Bearer k1"},
                files={"file": ("a.png", png_bytes, "image/png")},
            )
            assert r.status_code == 200

        # 第三次触发 429
        limited = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer k1"},
            files={"file": ("a.png", png_bytes, "image/png")},
        )
        assert limited.status_code == 429
        assert limited.json()["error"]["code"] == "ocr_rate_limited"
