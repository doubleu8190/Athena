"""远程 OCR 客户端与 DocumentParserService 图片/混合 PDF 按页兜底单测。"""

from __future__ import annotations

import io
import json

import httpx2
import pypdfium2 as pdfium
import pytest
from config.athena_properties import AthenaProperties
from knowledge.client.remote_ocr_client import RemoteOcrClient
from knowledge.pipeline.document_parser_service import DocumentParserService
from PIL import Image
from web.domain_exception import DomainException


def _make_png_bytes() -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (32, 32), color=(255, 255, 255)).save(buf, format="PNG")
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


def test_remote_ocr_client_batching_and_auth() -> None:
    seen_pages: list[str] = []
    seen_auth: list[str] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        seen_auth.append(request.headers.get("authorization", ""))
        body_text = request.content.decode("utf-8", errors="ignore")
        # 从 multipart 表单中提取本次请求的 pages 参数
        pages_val = ""
        for chunk in body_text.split('name="pages"'):
            if "\r\n\r\n" in chunk:
                candidate = chunk.split("\r\n\r\n", 1)[1].split("\r\n", 1)[0].strip()
                if candidate and "Content-Disposition" not in candidate:
                    pages_val = candidate
                    break
        seen_pages.append(pages_val)
        page_nums = [int(p) for p in pages_val.split(",") if p]
        return httpx2.Response(
            200,
            json={
                "text": "\n\n".join(f"OCR page {p}" for p in page_nums),
                "pages": [{"page": p, "text": f"OCR page {p}"} for p in page_nums],
            },
        )

    transport = httpx2.MockTransport(handler)
    props = AthenaProperties.from_environment(
        {
            "ATHENA_OCR_BASE_URL": "http://athena-ocr:8095",
            "ATHENA_OCR_API_KEY": "ocr-secret",
            "ATHENA_OCR_MAX_PAGES_PER_BATCH": "2",
        }
    )
    client = RemoteOcrClient(
        props,
        client_factory=lambda timeout: httpx2.Client(transport=transport, timeout=timeout),
    )

    out = client.recognize_pdf_pages("scan.pdf", b"%PDF-1.4...", [1, 2, 3, 4, 5])
    assert seen_pages == ["1,2", "3,4", "5"]
    assert all(auth == "Bearer ocr-secret" for auth in seen_auth)
    assert out == {
        1: "OCR page 1",
        2: "OCR page 2",
        3: "OCR page 3",
        4: "OCR page 4",
        5: "OCR page 5",
    }


def test_document_parser_image_and_pdf_with_and_without_ocr() -> None:
    png_bytes = _make_png_bytes()
    pdf_bytes = _make_blank_pdf_bytes(3)

    # 未配置 OCR 时：图片抛出 422 knowledge_ocr_unavailable，空白 PDF 返回空块
    plain_parser = DocumentParserService()
    with pytest.raises(DomainException) as exc:
        plain_parser.parse_blocks("photo.png", png_bytes)
    assert exc.value.code == "knowledge_ocr_unavailable"
    assert plain_parser.parse_blocks("scan.pdf", pdf_bytes) == []

    # 配置远程 OCR 后：图片与空白 PDF 均能识别并保留页码定位
    def handler(request: httpx2.Request) -> httpx2.Response:
        if b"photo.png" in request.content:
            return httpx2.Response(
                200,
                json={"text": "图片识别文本", "pages": [{"page": 1, "text": "图片识别文本"}]},
            )
        return httpx2.Response(
            200,
            json={
                "text": "合同正文第一页\n\n付款条款第二页\n\n违约责任第三页",
                "pages": [
                    {"page": 1, "text": "合同正文第一页"},
                    {"page": 2, "text": "付款条款第二页"},
                    {"page": 3, "text": "违约责任第三页"},
                ],
            },
        )

    transport = httpx2.MockTransport(handler)
    props = AthenaProperties.from_environment({"ATHENA_OCR_BASE_URL": "http://athena-ocr:8095"})
    ocr_client = RemoteOcrClient(
        props,
        client_factory=lambda timeout: httpx2.Client(transport=transport, timeout=timeout),
    )
    ocr_parser = DocumentParserService(ocr_client=ocr_client, min_text_chars=20)

    img_blocks = ocr_parser.parse_blocks("photo.png", png_bytes)
    assert len(img_blocks) == 1
    assert img_blocks[0].text == "图片识别文本"
    assert img_blocks[0].locator == {"kind": "image", "page": 1}

    pdf_blocks = ocr_parser.parse_blocks("scan.pdf", pdf_bytes)
    assert [b.locator["page"] for b in pdf_blocks] == [1, 2, 3]
    assert [b.text for b in pdf_blocks] == [
        "合同正文第一页",
        "付款条款第二页",
        "违约责任第三页",
    ]


def test_remote_ocr_client_upstream_error_and_non_json() -> None:
    def handler(_: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(503, content=json.dumps({"error": {"code": "ocr_busy"}}).encode())

    transport = httpx2.MockTransport(handler)
    props = AthenaProperties.from_environment({"ATHENA_OCR_BASE_URL": "http://athena-ocr:8095"})
    client = RemoteOcrClient(
        props,
        client_factory=lambda timeout: httpx2.Client(transport=transport, timeout=timeout),
    )
    with pytest.raises(DomainException) as exc:
        client.recognize_image("a.png", _make_png_bytes())
    assert exc.value.code == "knowledge_ocr_upstream_error"

    def bad_json_handler(_: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(200, content=b"<html>gateway error</html>")

    bad_client = RemoteOcrClient(
        props,
        client_factory=lambda timeout: httpx2.Client(
            transport=httpx2.MockTransport(bad_json_handler), timeout=timeout
        ),
    )
    with pytest.raises(DomainException) as exc_json:
        bad_client.recognize_image("a.png", _make_png_bytes())
    assert exc_json.value.code == "knowledge_ocr_upstream_error"


def test_hybrid_pdf_only_sends_sparse_pages_to_ocr(monkeypatch: pytest.MonkeyPatch) -> None:
    requested_pages: list[str] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        body_text = request.content.decode("utf-8", errors="ignore")
        for chunk in body_text.split('name="pages"'):
            if "\r\n\r\n" in chunk:
                candidate = chunk.split("\r\n\r\n", 1)[1].split("\r\n", 1)[0].strip()
                if candidate and "Content-Disposition" not in candidate:
                    requested_pages.append(candidate)
                    break
        return httpx2.Response(
            200,
            json={"text": "第二页扫描补全", "pages": [{"page": 2, "text": "第二页扫描补全"}]},
        )

    props = AthenaProperties.from_environment({"ATHENA_OCR_BASE_URL": "http://athena-ocr:8095"})
    ocr_client = RemoteOcrClient(
        props,
        client_factory=lambda timeout: httpx2.Client(
            transport=httpx2.MockTransport(handler), timeout=timeout
        ),
    )
    parser = DocumentParserService(ocr_client=ocr_client, min_text_chars=20)

    # 模拟 2 页 PDF：第 1 页有足够文本，第 2 页为空白扫描页
    class _FakeTextPage:
        def __init__(self, text: str) -> None:
            self._text = text

        def get_text_range(self) -> str:
            return self._text

        def close(self) -> None:
            pass

    class _FakePage:
        def __init__(self, text: str) -> None:
            self._text = text

        def get_textpage(self) -> _FakeTextPage:
            return _FakeTextPage(self._text)

        def close(self) -> None:
            pass

    class _FakePdfDoc:
        def __init__(self, _: bytes) -> None:
            self._pages = [
                "第一页已有完整的可提取文本内容，长度明显超过二十个字符。",
                "",
            ]

        def __len__(self) -> int:
            return len(self._pages)

        def __getitem__(self, idx: int) -> _FakePage:
            return _FakePage(self._pages[idx])

        def close(self) -> None:
            pass

    monkeypatch.setattr(pdfium, "PdfDocument", _FakePdfDoc)
    blocks = parser.parse_blocks("hybrid.pdf", b"%PDF-1.4\n...")
    assert requested_pages == ["2"]
    assert [(b.locator["page"], b.text) for b in blocks] == [
        (1, "第一页已有完整的可提取文本内容，长度明显超过二十个字符。"),
        (2, "第二页扫描补全"),
    ]
