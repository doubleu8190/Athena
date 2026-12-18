"""PDF 逐页渲染与推理流水线测试：许可顺序、位图释放、文本跳过与超时。"""

from __future__ import annotations

import asyncio
import threading
import time

import pytest
from PIL import Image

from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrEngine
from athena_ocr.pdf_renderer import (
    PdfPagePlan,
    PdfPageRenderer,
    RenderedPdfPage,
    inspect_pdf,
)
from athena_ocr.schemas import OcrApiError, OcrTextLine
from athena_ocr.service import recognize_bytes


def _text_stream(text: str) -> str:
    return f"BT /F1 12 Tf 40 200 Td ({text}) Tj ET"


def _make_pdf_bytes(page_streams: list[str]) -> bytes:
    page_count = len(page_streams)
    font_number = 3 + 2 * page_count
    objects: dict[int, bytes] = {
        1: b"<< /Type /Catalog /Pages 2 0 R >>",
        2: (
            f"<< /Type /Pages /Kids [{' '.join(f'{3 + 2 * i} 0 R' for i in range(page_count))}] "
            f"/Count {page_count} >>"
        ).encode(),
        font_number: b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    }
    for index, stream in enumerate(page_streams):
        page_number = 3 + 2 * index
        content_number = page_number + 1
        objects[page_number] = (
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] "
            f"/Resources << /Font << /F1 {font_number} 0 R >> >> "
            f"/Contents {content_number} 0 R >>"
        ).encode()
        content = stream.encode("latin-1")
        objects[content_number] = (
            f"<< /Length {len(content)} >>\nstream\n".encode()
            + content
            + b"\nendstream"
        )

    output = bytearray(b"%PDF-1.4\n")
    offsets: dict[int, int] = {}
    for number in sorted(objects):
        offsets[number] = len(output)
        output += f"{number} 0 obj\n".encode() + objects[number] + b"\nendobj\n"

    xref_offset = len(output)
    size = max(objects) + 1
    output += f"xref\n0 {size}\n".encode()
    output += b"0000000000 65535 f \n"
    for number in range(1, size):
        output += f"{offsets[number]:010d} 00000 n \n".encode()
    output += (
        f"trailer\n<< /Size {size} /Root 1 0 R >>\n"
        f"startxref\n{xref_offset}\n%%EOF\n"
    ).encode()
    return bytes(output)


def _line(text: str) -> OcrTextLine:
    return OcrTextLine(
        text=text,
        confidence=0.98,
        bbox=[[0.0, 0.0], [10.0, 0.0], [10.0, 5.0], [0.0, 5.0]],
    )


def _settings(**overrides: object) -> OcrSettings:
    values: dict[str, object] = {
        "api_keys": ("k1",),
        "preload_on_startup": False,
        "max_concurrency": 1,
        "queue_timeout_seconds": 2.0,
        "request_timeout_seconds": 2.0,
        "default_dpi": 72,
    }
    values.update(overrides)
    return OcrSettings(**values)  # type: ignore[arg-type]


class _ObservingBackend:
    def __init__(self, *, fail_on_call: int | None = None) -> None:
        self.calls = 0
        self.images: list[Image.Image] = []
        self.prior_closed: list[bool] = []
        self._fail_on_call = fail_on_call

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        if self.images:
            try:
                self.images[-1].load()
                self.prior_closed.append(False)
            except ValueError:
                self.prior_closed.append(True)
        self.calls += 1
        call = self.calls
        self.images.append(image)
        image.load()
        if self._fail_on_call == call:
            raise RuntimeError("backend failure")
        width, height = image.size
        return [_line(f"OCR {call} ({width}x{height})")]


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
        image.load()
        self.finished.set()
        width, height = image.size
        return [_line(f"OCR {call} ({width}x{height})")]


def _track_renders(monkeypatch: pytest.MonkeyPatch) -> list[int]:
    rendered_pages: list[int] = []
    original_render = PdfPageRenderer.render_page

    def tracked_render(
        self: PdfPageRenderer, plan: PdfPagePlan
    ) -> RenderedPdfPage:
        rendered_pages.append(plan.page_number)
        return original_render(self, plan)

    monkeypatch.setattr(PdfPageRenderer, "render_page", tracked_render)
    return rendered_pages


def test_pdf_render_and_inference_wait_for_permit_and_close_each_page(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    backend = _ObservingBackend()
    settings = _settings()
    engine = OcrEngine(settings, backend=backend)
    pdf_bytes = _make_pdf_bytes(["", "", ""])

    async def scenario() -> None:
        holding = asyncio.Event()
        release = asyncio.Event()

        async def hold_permit() -> None:
            async with engine.session():
                holding.set()
                await release.wait()

        holder = asyncio.create_task(hold_permit())
        await holding.wait()
        task = asyncio.create_task(
            recognize_bytes(
                engine=engine,
                settings=settings,
                filename="scan.pdf",
                content=pdf_bytes,
                include_details=True,
            )
        )
        await asyncio.sleep(0.05)
        assert rendered_pages == []
        assert backend.calls == 0

        release.set()
        await holder
        response = await task

        assert rendered_pages == [1, 2, 3]
        assert backend.calls == 3
        assert backend.prior_closed == [True, True]
        assert [page.page for page in response.pages] == [1, 2, 3]
        assert [page.source for page in response.pages] == ["ocr", "ocr", "ocr"]
        assert [page.engine_skipped for page in response.pages] == [False, False, False]
        assert [page.text for page in response.pages] == [
            "OCR 1 (300x300)",
            "OCR 2 (300x300)",
            "OCR 3 (300x300)",
        ]
        assert response.text == "\n\n".join(
            ["OCR 1 (300x300)", "OCR 2 (300x300)", "OCR 3 (300x300)"]
        )
        first_details = response.pages[0].details
        assert first_details is not None
        assert [line.text for line in first_details] == ["OCR 1 (300x300)"]
        for image in backend.images:
            with pytest.raises(ValueError):
                image.load()

    asyncio.run(scenario())


def test_pdf_text_pages_are_skipped_and_page_order_preserved(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    long_text = "This page already has enough extractable text for OCR skip."
    pdf_bytes = _make_pdf_bytes(
        [_text_stream(long_text), "", _text_stream("short")]
    )
    backend = _ObservingBackend()
    settings = _settings()
    engine = OcrEngine(settings, backend=backend)

    async def scenario() -> None:
        response = await recognize_bytes(
            engine=engine,
            settings=settings,
            filename="mixed.pdf",
            content=pdf_bytes,
            pages_spec="3,1,2",
            include_details=True,
        )
        assert response.total_pages == 3
        assert response.processed_pages == 3
        assert [page.page for page in response.pages] == [3, 1, 2]
        assert [page.source for page in response.pages] == ["ocr", "pdf_text", "ocr"]
        assert [page.engine_skipped for page in response.pages] == [False, True, False]
        assert rendered_pages == [3, 2]
        assert backend.calls == 2
        assert backend.prior_closed == [True]
        assert response.pages[1].text == long_text
        assert response.pages[1].details == []
        assert response.pages[0].text.startswith("OCR 1")
        assert response.pages[2].text.startswith("OCR 2")
        first_details = response.pages[0].details
        assert first_details is not None
        assert len(first_details) == 1
        assert response.text == "\n\n".join(
            page.text for page in response.pages if page.text.strip()
        )
        for image in backend.images:
            with pytest.raises(ValueError):
                image.load()

    asyncio.run(scenario())


def test_pdf_skip_text_pages_false_ocrs_every_page(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    long_text = "This page already has enough extractable text for OCR skip."
    pdf_bytes = _make_pdf_bytes([_text_stream(long_text), ""])
    backend = _ObservingBackend()
    settings = _settings()
    engine = OcrEngine(settings, backend=backend)

    async def scenario() -> None:
        response = await recognize_bytes(
            engine=engine,
            settings=settings,
            filename="mixed.pdf",
            content=pdf_bytes,
            skip_text_pages=False,
        )
        assert rendered_pages == [1, 2]
        assert backend.calls == 2
        assert [page.page for page in response.pages] == [1, 2]
        assert all(page.source == "ocr" for page in response.pages)
        assert all(not page.engine_skipped for page in response.pages)
        assert all(page.details is None for page in response.pages)

    asyncio.run(scenario())


def test_pdf_busy_returns_busy_without_rendering(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    backend = _ObservingBackend()
    settings = _settings(queue_timeout_seconds=0.05)
    engine = OcrEngine(settings, backend=backend)
    pdf_bytes = _make_pdf_bytes(["", ""])

    async def scenario() -> None:
        holding = asyncio.Event()
        release = asyncio.Event()

        async def hold_permit() -> None:
            async with engine.session():
                holding.set()
                await release.wait()

        holder = asyncio.create_task(hold_permit())
        await holding.wait()
        with pytest.raises(OcrApiError) as exc:
            await recognize_bytes(
                engine=engine,
                settings=settings,
                filename="scan.pdf",
                content=pdf_bytes,
            )
        assert exc.value.status_code == 503
        assert exc.value.code == "ocr_busy"
        assert rendered_pages == []
        assert backend.calls == 0

        release.set()
        await holder
        response = await recognize_bytes(
            engine=engine,
            settings=settings,
            filename="scan.pdf",
            content=pdf_bytes,
        )
        assert response.processed_pages == 2
        assert rendered_pages == [1, 2]
        assert backend.calls == 2

    asyncio.run(scenario())


def test_pdf_backend_failure_stops_rendering_closes_images_and_releases_permit(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    backend = _ObservingBackend(fail_on_call=2)
    settings = _settings()
    engine = OcrEngine(settings, backend=backend)
    pdf_bytes = _make_pdf_bytes(["", "", ""])

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc:
            await recognize_bytes(
                engine=engine,
                settings=settings,
                filename="scan.pdf",
                content=pdf_bytes,
            )
        assert exc.value.status_code == 500
        assert exc.value.code == "ocr_internal_error"
        assert rendered_pages == [1, 2]
        assert backend.calls == 2
        for image in backend.images:
            with pytest.raises(ValueError):
                image.load()

        response = await recognize_bytes(
            engine=engine,
            settings=settings,
            filename="scan.pdf",
            content=pdf_bytes,
        )
        assert response.processed_pages == 3
        assert rendered_pages == [1, 2, 1, 2, 3]
        assert backend.calls == 5
        for image in backend.images:
            with pytest.raises(ValueError):
                image.load()

    asyncio.run(scenario())


def test_pdf_timeout_keeps_lease_and_image_until_worker_finishes(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rendered_pages = _track_renders(monkeypatch)
    backend = _GateBackend()
    settings = _settings(queue_timeout_seconds=0.05, request_timeout_seconds=0.1)
    engine = OcrEngine(settings, backend=backend)
    pdf_bytes = _make_pdf_bytes(["", ""])

    async def scenario() -> None:
        with pytest.raises(OcrApiError) as exc:
            await recognize_bytes(
                engine=engine,
                settings=settings,
                filename="scan.pdf",
                content=pdf_bytes,
            )
        assert exc.value.status_code == 504
        assert exc.value.code == "ocr_timeout"
        assert await asyncio.to_thread(backend.started.wait, 2.0)
        assert rendered_pages == [1]
        assert backend.calls == 1
        assert len(backend.images) == 1
        backend.images[0].load()

        with pytest.raises(OcrApiError) as busy:
            await recognize_bytes(
                engine=engine,
                settings=settings,
                filename="scan.pdf",
                content=pdf_bytes,
            )
        assert busy.value.code == "ocr_busy"
        assert rendered_pages == [1]

        backend.unblock.set()
        assert await asyncio.to_thread(backend.finished.wait, 2.0)
        deadline = time.monotonic() + 2.0
        while True:
            try:
                backend.images[0].load()
            except ValueError:
                break
            if time.monotonic() > deadline:
                pytest.fail("page image was not closed after worker finished")
            await asyncio.sleep(0.01)

        deadline = time.monotonic() + 2.0
        while True:
            try:
                response = await recognize_bytes(
                    engine=engine,
                    settings=settings,
                    filename="scan.pdf",
                    content=pdf_bytes,
                )
                break
            except OcrApiError as busy_exc:
                if busy_exc.code != "ocr_busy" or time.monotonic() > deadline:
                    raise
                await asyncio.sleep(0.01)

        assert [page.page for page in response.pages] == [1, 2]
        assert rendered_pages == [1, 1, 2]
        assert backend.calls == 3
        for image in backend.images:
            with pytest.raises(ValueError):
                image.load()

    asyncio.run(scenario())


def test_inspect_pdf_detects_text_without_rendering_and_renderer_is_lazy() -> None:
    long_text = "This page already has enough extractable text for OCR skip."
    pdf_bytes = _make_pdf_bytes(
        [_text_stream(long_text), "", _text_stream("short")]
    )
    inspection = inspect_pdf(
        pdf_bytes,
        pages_spec=None,
        max_pages=10,
        skip_text_pages=True,
        min_text_chars=20,
    )
    assert inspection.total_pages == 3
    assert [page.page_number for page in inspection.pages] == [1, 2, 3]
    assert [page.needs_ocr for page in inspection.pages] == [False, True, True]
    assert inspection.pages[0].extracted_text == long_text
    assert inspection.pages[1].extracted_text == ""
    assert inspection.pages[2].extracted_text == "short"

    with PdfPageRenderer(pdf_bytes, dpi=72, max_pixels=40_000_000) as renderer:
        skipped = renderer.render_page(inspection.pages[0])
        assert skipped.image is None
        assert skipped.extracted_text == long_text

        rendered = renderer.render_page(inspection.pages[1])
        assert rendered.image is not None
        try:
            assert rendered.image.size == (300, 300)
        finally:
            rendered.image.close()

    with pytest.raises(RuntimeError):
        renderer.render_page(inspection.pages[2])


def test_inspect_pdf_rejects_corrupt_document() -> None:
    with pytest.raises(OcrApiError) as exc:
        inspect_pdf(
            b"%PDF-1.4\nbroken",
            pages_spec=None,
            max_pages=20,
            skip_text_pages=True,
            min_text_chars=20,
        )
    assert exc.value.status_code == 422
    assert exc.value.code == "ocr_invalid_file"
