"""OCR 引擎并发许可、逐页超时释放与错误码测试。"""

from __future__ import annotations

import asyncio
import threading
import time

import pytest
from PIL import Image

from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrEngine
from athena_ocr.schemas import OcrApiError, OcrTextLine


def _image(size: tuple[int, int] = (32, 24)) -> Image.Image:
    return Image.new("RGB", size, color=(255, 255, 255))


def _line(text: str) -> OcrTextLine:
    return OcrTextLine(text=text, confidence=0.99, bbox=[])


class _RecordingBackend:
    def __init__(self) -> None:
        self.calls = 0
        self.images: list[Image.Image] = []

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        self.calls += 1
        self.images.append(image)
        width, height = image.size
        return [_line(f"call-{self.calls} {width}x{height}")]


class _GateBackend:
    def __init__(self) -> None:
        self.calls = 0
        self.images: list[Image.Image] = []
        self.started = threading.Event()
        self.unblock = threading.Event()
        self.finished = threading.Event()

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        self.calls += 1
        call = self.calls
        self.images.append(image)
        if call == 1:
            self.started.set()
            if not self.unblock.wait(timeout=5.0):
                raise RuntimeError("test gate timed out")
        self.finished.set()
        return [_line(f"done-{call}")]


async def _recognize_until_released(
    engine: OcrEngine, size: tuple[int, int] = (32, 24)
) -> list[list[OcrTextLine]]:
    deadline = time.monotonic() + 2.0
    while True:
        try:
            return await engine.recognize_images([_image(size)])
        except OcrApiError as exc:
            if exc.code != "ocr_busy" or time.monotonic() > deadline:
                raise
            await asyncio.sleep(0.01)


def test_recognize_images_returns_results_in_order_and_releases_permit() -> None:
    backend = _RecordingBackend()
    settings = OcrSettings(
        max_concurrency=1,
        queue_timeout_seconds=0.05,
        request_timeout_seconds=2.0,
    )
    engine = OcrEngine(settings, backend)
    images = [_image((20 + idx, 10)) for idx in range(3)]

    async def scenario() -> None:
        results = await engine.recognize_images(images)
        assert [lines[0].text for lines in results] == [
            "call-1 20x10",
            "call-2 21x10",
            "call-3 22x10",
        ]
        with pytest.raises(ValueError):
            images[0].load()

        async with engine.session():
            busy_image = _image()
            with pytest.raises(OcrApiError) as exc:
                await engine.recognize_images([busy_image])
            assert exc.value.status_code == 503
            assert exc.value.code == "ocr_busy"
            assert backend.calls == 3
            with pytest.raises(ValueError):
                busy_image.load()

        after = await engine.recognize_images([_image()])
        assert after[0][0].text == "call-4 32x24"

    try:
        asyncio.run(scenario())
    finally:
        for image in images:
            image.close()


def test_engine_not_ready_raises_engine_not_ready() -> None:
    engine = OcrEngine(OcrSettings())
    image = _image()
    try:
        with pytest.raises(OcrApiError) as exc:
            asyncio.run(engine.recognize_images([image]))
        assert exc.value.status_code == 503
        assert exc.value.code == "ocr_engine_not_ready"
    finally:
        image.close()


def test_request_timeout_holds_lease_until_worker_completes() -> None:
    backend = _GateBackend()
    settings = OcrSettings(
        max_concurrency=1,
        queue_timeout_seconds=0.05,
        request_timeout_seconds=0.05,
    )
    engine = OcrEngine(settings, backend)
    image = _image()

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc:
            await engine.recognize_images([image])
        assert exc.value.status_code == 504
        assert exc.value.code == "ocr_timeout"
        assert backend.started.is_set()
        image.load()

        busy_image = _image()
        with pytest.raises(OcrApiError) as busy:
            await engine.recognize_images([busy_image])
        assert busy.value.code == "ocr_busy"
        assert backend.calls == 1
        with pytest.raises(ValueError):
            busy_image.load()

        backend.unblock.set()
        assert await asyncio.to_thread(backend.finished.wait, 2.0)
        result = await _recognize_until_released(engine)
        assert result[0][0].text == "done-2"
        assert backend.calls == 2

        async with engine.session():
            busy_after_image = _image()
            with pytest.raises(OcrApiError) as busy_after:
                await engine.recognize_images([busy_after_image])
            assert busy_after.value.code == "ocr_busy"

        final = await engine.recognize_images([_image()])
        assert final[0][0].text == "done-3"

    try:
        asyncio.run(scenario())
    finally:
        image.close()


def test_cancel_while_queued_does_not_leak_permit() -> None:
    backend = _RecordingBackend()
    settings = OcrSettings(
        max_concurrency=1,
        queue_timeout_seconds=0.05,
        request_timeout_seconds=2.0,
    )
    engine = OcrEngine(settings, backend)
    images = [_image(), _image()]

    async def scenario() -> None:
        holding = asyncio.Event()
        release = asyncio.Event()

        async def hold_permit() -> None:
            async with engine.session():
                holding.set()
                await release.wait()

        holder = asyncio.create_task(hold_permit())
        await holding.wait()
        waiter = asyncio.create_task(engine.recognize_images([images[0]]))
        await asyncio.sleep(0)
        waiter.cancel()
        with pytest.raises(asyncio.CancelledError):
            await waiter
        assert backend.calls == 0
        with pytest.raises(ValueError):
            images[0].load()

        release.set()
        await holder
        result = await engine.recognize_images([images[1]])
        assert result[0][0].text == "call-1 32x24"
        assert backend.calls == 1

        async with engine.session():
            busy_image = _image()
            with pytest.raises(OcrApiError) as busy:
                await engine.recognize_images([busy_image])
            assert busy.value.code == "ocr_busy"
            with pytest.raises(ValueError):
                busy_image.load()

    try:
        asyncio.run(scenario())
    finally:
        for image in images:
            image.close()


def test_cancel_during_page_inference_keeps_image_and_lease_until_worker_ends() -> None:
    backend = _GateBackend()
    settings = OcrSettings(
        max_concurrency=1,
        queue_timeout_seconds=0.05,
        request_timeout_seconds=5.0,
    )
    engine = OcrEngine(settings, backend)
    image = _image()

    async def scenario() -> None:
        async def run() -> None:
            async with engine.session() as session:
                await session.recognize_page(image)

        task = asyncio.create_task(run())
        assert await asyncio.to_thread(backend.started.wait, 2.0)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task

        image.load()
        with pytest.raises(OcrApiError) as busy:
            await engine.recognize_images([_image()])
        assert busy.value.code == "ocr_busy"

        backend.unblock.set()
        assert await asyncio.to_thread(backend.finished.wait, 2.0)
        deadline = time.monotonic() + 2.0
        while True:
            try:
                image.load()
            except ValueError:
                break
            if time.monotonic() > deadline:
                pytest.fail("page image was not closed after worker finished")
            await asyncio.sleep(0.01)

        result = await _recognize_until_released(engine)
        assert result[0][0].text == "done-2"

    try:
        asyncio.run(scenario())
    except BaseException:
        image.close()
        raise


def test_recognize_page_closes_image_while_recognize_image_keeps_caller_ownership() -> None:
    backend = _RecordingBackend()
    engine = OcrEngine(OcrSettings(max_concurrency=1, request_timeout_seconds=2.0), backend)

    async def scenario() -> None:
        async with engine.session() as session:
            manual = _image()
            await session.recognize_image(manual)
            manual.load()
            manual.close()

            managed = _image()
            await session.recognize_page(managed)
            with pytest.raises(ValueError):
                managed.load()

    asyncio.run(scenario())


def test_backend_failure_maps_to_internal_error_and_releases_permit() -> None:
    class _OnceFailingBackend:
        def __init__(self) -> None:
            self.calls = 0

        def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
            self.calls += 1
            if self.calls == 1:
                raise RuntimeError("boom")
            return [_line("ok")]

    backend = _OnceFailingBackend()
    engine = OcrEngine(
        OcrSettings(max_concurrency=1, request_timeout_seconds=2.0), backend
    )

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc:
            await engine.recognize_images([_image()])
        assert exc.value.status_code == 500
        assert exc.value.code == "ocr_internal_error"

        result = await engine.recognize_images([_image()])
        assert result[0][0].text == "ok"
        assert backend.calls == 2

    asyncio.run(scenario())


def test_backend_api_error_is_preserved() -> None:
    class _RejectingBackend:
        def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
            raise OcrApiError(422, "ocr_invalid_file", "bad image")

    engine = OcrEngine(
        OcrSettings(max_concurrency=1, request_timeout_seconds=2.0),
        _RejectingBackend(),
    )
    with pytest.raises(OcrApiError) as exc:
        asyncio.run(engine.recognize_images([_image()]))
    assert exc.value.status_code == 422
    assert exc.value.code == "ocr_invalid_file"
