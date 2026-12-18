"""页码解析、魔数校验与 pypdfium2 混合 PDF 渲染测试。"""

from __future__ import annotations

import io

import pypdfium2 as pdfium
import pytest
from PIL import Image

from athena_ocr.pdf_renderer import (
    detect_file_type,
    inspect_and_render_pdf,
    open_validated_image,
    parse_page_spec,
)
from athena_ocr.schemas import OcrApiError


def _make_png_bytes(width: int = 32, height: int = 24) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (width, height), color=(255, 255, 255)).save(buf, format="PNG")
    return buf.getvalue()


def _make_blank_pdf_bytes(num_pages: int = 3) -> bytes:
    doc = pdfium.PdfDocument.new()
    try:
        for _ in range(num_pages):
            doc.new_page(200, 200)
        buf = io.BytesIO()
        doc.save(buf)
        return buf.getvalue()
    finally:
        doc.close()


def test_parse_page_spec_valid() -> None:
    assert parse_page_spec(None, total_pages=5, max_pages=10) == [1, 2, 3, 4, 5]
    assert parse_page_spec("1-3,5,2", total_pages=5, max_pages=10) == [1, 2, 3, 5]


def test_parse_page_spec_errors() -> None:
    with pytest.raises(OcrApiError) as exc_limit:
        parse_page_spec(None, total_pages=25, max_pages=20)
    assert exc_limit.value.code == "ocr_page_limit_exceeded"

    with pytest.raises(OcrApiError) as exc_range:
        parse_page_spec("3-1", total_pages=5, max_pages=10)
    assert exc_range.value.code == "ocr_invalid_pages_param"

    with pytest.raises(OcrApiError) as exc_oob:
        parse_page_spec("6", total_pages=5, max_pages=10)
    assert exc_oob.value.code == "ocr_invalid_pages_param"


def test_detect_file_type_magic_validation() -> None:
    assert detect_file_type("sample.png", _make_png_bytes()) == "image"
    assert detect_file_type("scan.pdf", _make_blank_pdf_bytes(1)) == "pdf"

    with pytest.raises(OcrApiError) as exc_fake_png:
        detect_file_type("fake.png", b"not-a-png")
    assert exc_fake_png.value.code == "ocr_invalid_file"

    with pytest.raises(OcrApiError) as exc_ext:
        detect_file_type("doc.docx", b"PK\x03\x04")
    assert exc_ext.value.status_code == 415


def test_open_validated_image_does_not_mutate_global_pixel_limit() -> None:
    previous_limit = Image.MAX_IMAGE_PIXELS
    image = open_validated_image(_make_png_bytes(), max_pixels=2_000)
    try:
        assert image.size == (32, 24)
        assert Image.MAX_IMAGE_PIXELS == previous_limit
    finally:
        image.close()


def test_inspect_and_render_pdf_pages() -> None:
    pdf_bytes = _make_blank_pdf_bytes(3)
    total_pages, rendered = inspect_and_render_pdf(
        pdf_bytes,
        pages_spec="1,3",
        max_pages=10,
        skip_text_pages=True,
        min_text_chars=20,
        dpi=144,
        max_pixels=40_000_000,
    )
    assert total_pages == 3
    assert [item.page_number for item in rendered] == [1, 3]
    assert all(item.image is not None for item in rendered)
    for item in rendered:
        if item.image is not None:
            item.image.close()
