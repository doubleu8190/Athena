"""上传大小限制、推理超时后图片生命周期与信号量恢复的回归测试。"""

from __future__ import annotations

import asyncio
import base64
import io
import threading
import time

import pytest
from fastapi.testclient import TestClient
from PIL import Image

from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrEngine
from athena_ocr.main import create_app
from athena_ocr.schemas import OcrApiError, OcrTextLine


class _RecordingBackend:
    def __init__(self, release: threading.Event | None = None) -> None:
        self.calls = 0
        self.failure: str | None = None
        self._release = release

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        if self._release is not None and not self._release.wait(2):
            self.failure = "worker not released"
        try:
            image.convert("RGB")
        except Exception as exc:
            self.failure = repr(exc)
        self.calls += 1
        return [
            OcrTextLine(
                text=f"OCR 识别 {self.calls}",
                confidence=0.98,
                bbox=[[0.0, 0.0], [10.0, 0.0], [10.0, 10.0], [0.0, 10.0]],
            )
        ]


def _make_png_bytes() -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (64, 48), color=(240, 240, 240)).save(buf, format="PNG")
    return buf.getvalue()


def _image_is_closed(image: Image.Image) -> bool:
    try:
        image.convert("RGB")
    except ValueError:
        return True
    return False


async def _wait_until_closed(image: Image.Image, timeout_seconds: float = 2.0) -> None:
    deadline = time.monotonic() + timeout_seconds
    while not _image_is_closed(image):
        if time.monotonic() > deadline:
            raise AssertionError("后台推理结束后图片仍未释放")
        await asyncio.sleep(0.01)


def test_multipart_upload_over_limit_rejected_before_inference() -> None:
    backend = _RecordingBackend()
    app = create_app(
        settings=OcrSettings(
            api_keys=("k1",),
            max_file_bytes=2048,
            preload_on_startup=False,
        ),
        backend=backend,
    )
    with TestClient(app) as client:
        too_large = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer k1"},
            files={"file": ("big.png", b"\x89PNG\r\n\x1a\n" + b"0" * 2048, "image/png")},
        )
        assert too_large.status_code == 413
        assert too_large.json()["error"]["code"] == "ocr_file_too_large"
        assert backend.calls == 0

        png = _make_png_bytes()
        exact_limit = client.post(
            "/v1/ocr/recognize",
            headers={"Authorization": "Bearer k1"},
            files={"file": ("ok.png", png + b"\x00" * (2048 - len(png)), "image/png")},
        )
        assert exact_limit.status_code == 200


def test_base64_length_limit_rejected_before_decode() -> None:
    backend = _RecordingBackend()
    app = create_app(
        settings=OcrSettings(
            api_keys=("k1",),
            max_file_bytes=1024,
            preload_on_startup=False,
        ),
        backend=backend,
    )
    oversized = base64.b64encode(b"0" * 2048).decode()
    with TestClient(app) as client:
        response = client.post(
            "/v1/ocr/recognize/base64",
            headers={"Authorization": "Bearer k1"},
            json={"filename": "big.png", "content_base64": oversized},
        )
        assert response.status_code == 413
        assert response.json()["error"]["code"] == "ocr_file_too_large"
        assert backend.calls == 0


def test_timeout_keeps_image_open_until_worker_finishes() -> None:
    release = threading.Event()
    backend = _RecordingBackend(release)
    engine = OcrEngine(
        OcrSettings(
            preload_on_startup=False,
            max_concurrency=1,
            request_timeout_seconds=0.05,
        ),
        backend=backend,
    )
    image = Image.new("RGB", (16, 16))

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc_info:
            await engine.recognize_images([image])
        assert exc_info.value.status_code == 504
        assert not _image_is_closed(image)

        release.set()
        await _wait_until_closed(image)
        assert backend.failure is None

        next_image = Image.new("RGB", (16, 16))
        lines = await engine.recognize_images([next_image])
        assert len(lines) == 1
        await _wait_until_closed(next_image)

    asyncio.run(scenario())


def test_engine_closes_images_when_not_ready() -> None:
    engine = OcrEngine(OcrSettings(preload_on_startup=False))
    image = Image.new("RGB", (16, 16))

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc_info:
            await engine.recognize_images([image])
        assert exc_info.value.status_code == 503

    asyncio.run(scenario())
    assert _image_is_closed(image)
