"""文件魔数校验、页码表达式解析与基于 pypdfium2 的 PDF 文本检测/渲染。"""

from __future__ import annotations

import io
import threading
from dataclasses import dataclass
from pathlib import PurePath

import pypdfium2 as pdfium
from PIL import Image, ImageOps

from athena_ocr.schemas import OcrApiError

IMAGE_EXTENSIONS = {
    ".png",
    ".jpg",
    ".jpeg",
    ".webp",
    ".bmp",
    ".gif",
    ".tif",
    ".tiff",
}
SUPPORTED_EXTENSIONS = IMAGE_EXTENSIONS | {".pdf"}


@dataclass(frozen=True, slots=True)
class RenderedPdfPage:
    """PDF 单页提取或渲染结果。"""

    page_number: int
    extracted_text: str
    image: Image.Image | None


@dataclass(frozen=True, slots=True)
class PdfPagePlan:
    """PDF 单页文本检测结果与是否进入 OCR 的判定。"""

    page_number: int
    extracted_text: str
    needs_ocr: bool


@dataclass(frozen=True, slots=True)
class PdfInspection:
    """不含位图的 PDF 页面检查结果。"""

    total_pages: int
    pages: tuple[PdfPagePlan, ...]


def detect_file_type(filename: str, content: bytes) -> str:
    """根据后缀与文件头魔数判定文件类型（'image' 或 'pdf'），非法则抛出对应异常。"""
    if not content:
        raise OcrApiError(422, "ocr_invalid_file", "文件内容不能为空")

    ext = PurePath(filename).suffix.lower()
    if ext not in SUPPORTED_EXTENSIONS:
        raise OcrApiError(
            415, "ocr_unsupported_media_type", f"不支持的文件类型: {ext or 'unknown'}"
        )

    if ext == ".pdf":
        if len(content) < 5 or content[:5] != b"%PDF-":
            raise OcrApiError(422, "ocr_invalid_file", "PDF 文件头魔数无效")
        return "pdf"

    if not _is_valid_image_magic(ext, content):
        raise OcrApiError(422, "ocr_invalid_file", "图片文件头魔数与后缀不匹配")
    return "image"


def _is_valid_image_magic(ext: str, content: bytes) -> bool:
    if len(content) < 4:
        return False
    if ext == ".png":
        return len(content) >= 8 and content[:8] == b"\x89PNG\r\n\x1a\n"
    if ext in {".jpg", ".jpeg"}:
        return content[:3] == b"\xff\xd8\xff"
    if ext == ".gif":
        return content[:6] in {b"GIF87a", b"GIF89a"}
    if ext == ".webp":
        return len(content) >= 12 and content[:4] == b"RIFF" and content[8:12] == b"WEBP"
    if ext == ".bmp":
        return content[:2] == b"BM"
    if ext in {".tif", ".tiff"}:
        return content[:4] in {b"II*\x00", b"MM\x00*"}
    return False


def open_validated_image(content: bytes, max_pixels: int) -> Image.Image:
    """安全打开图片并校验总像素上限，防止解压炸弹。"""
    try:
        with Image.open(io.BytesIO(content)) as img:
            width, height = img.size
            if width <= 0 or height <= 0 or width * height > max_pixels:
                raise OcrApiError(422, "ocr_invalid_file", "图片像素尺寸超出允许范围")
            # 按 EXIF 方向矫正后转为 RGB，确保 PaddleOCR 输入格式一致，并及时释放中间图像
            transposed = ImageOps.exif_transpose(img)
            if transposed is img:
                return img.convert("RGB")
            try:
                if transposed.mode == "RGB":
                    result = transposed
                    transposed = None
                    return result
                return transposed.convert("RGB")
            finally:
                if transposed is not None:
                    transposed.close()
    except OcrApiError:
        raise
    except Image.DecompressionBombError as exc:
        raise OcrApiError(422, "ocr_invalid_file", "图片像素尺寸超出安全上限") from exc
    except Exception as exc:
        raise OcrApiError(422, "ocr_invalid_file", "图片解码失败") from exc


def parse_page_spec(pages_spec: str | None, total_pages: int, max_pages: int) -> list[int]:
    """解析 1-based 页码表达式（如 '1-5,8'），并校验范围与单次请求页数上限。"""
    if total_pages <= 0:
        raise OcrApiError(422, "ocr_invalid_file", "PDF 不包含有效页面")

    if pages_spec is None or not pages_spec.strip():
        if total_pages > max_pages:
            raise OcrApiError(
                422,
                "ocr_page_limit_exceeded",
                f"PDF 共 {total_pages} 页，超过单次请求上限 {max_pages} 页，请分批识别",
            )
        return list(range(1, total_pages + 1))

    selected: list[int] = []
    seen: set[int] = set()
    tokens = [part.strip() for part in pages_spec.split(",")]
    for token in tokens:
        if not token:
            raise OcrApiError(422, "ocr_invalid_pages_param", f"页码表达式格式错误: {pages_spec}")
        if "-" in token:
            bounds = token.split("-")
            if (
                len(bounds) != 2
                or not bounds[0].strip().isdigit()
                or not bounds[1].strip().isdigit()
            ):
                raise OcrApiError(422, "ocr_invalid_pages_param", f"非法页码区间: {token}")
            start = int(bounds[0].strip())
            end = int(bounds[1].strip())
            if start < 1 or end < start or end > total_pages:
                raise OcrApiError(
                    422,
                    "ocr_invalid_pages_param",
                    f"页码区间越界: {token}（总页数 {total_pages}）",
                )
            for page_no in range(start, end + 1):
                if page_no not in seen:
                    if len(selected) >= max_pages:
                        raise OcrApiError(
                            422,
                            "ocr_page_limit_exceeded",
                            f"单次请求页数超过上限 {max_pages} 页",
                        )
                    seen.add(page_no)
                    selected.append(page_no)
        else:
            if not token.isdigit():
                raise OcrApiError(422, "ocr_invalid_pages_param", f"非法页码: {token}")
            page_no = int(token)
            if page_no < 1 or page_no > total_pages:
                raise OcrApiError(
                    422,
                    "ocr_invalid_pages_param",
                    f"页码越界: {page_no}（总页数 {total_pages}）",
                )
            if page_no not in seen:
                if len(selected) >= max_pages:
                    raise OcrApiError(
                        422,
                        "ocr_page_limit_exceeded",
                        f"单次请求页数超过上限 {max_pages} 页",
                    )
                seen.add(page_no)
                selected.append(page_no)

    if not selected:
        raise OcrApiError(422, "ocr_invalid_pages_param", "页码列表不能为空")
    return selected


def inspect_pdf(
    content: bytes,
    *,
    pages_spec: str | None,
    max_pages: int,
    skip_text_pages: bool,
    min_text_chars: int,
) -> PdfInspection:
    """读取 PDF 总页数并检测文本层，不生成位图。"""
    pdf: pdfium.PdfDocument | None = None
    try:
        pdf = pdfium.PdfDocument(content)
        total_pages = len(pdf)
        target_pages = parse_page_spec(pages_spec, total_pages, max_pages)
        pages: list[PdfPagePlan] = []
        for page_no in target_pages:
            page = pdf[page_no - 1]
            extracted_text = ""
            try:
                if skip_text_pages:
                    textpage = page.get_textpage()
                    try:
                        extracted_text = (textpage.get_text_range() or "").strip()
                    finally:
                        textpage.close()
                needs_ocr = not (
                    skip_text_pages and len(extracted_text) >= min_text_chars
                )
                pages.append(
                    PdfPagePlan(
                        page_number=page_no,
                        extracted_text=extracted_text,
                        needs_ocr=needs_ocr,
                    )
                )
            finally:
                page.close()
        return PdfInspection(total_pages=total_pages, pages=tuple(pages))
    except OcrApiError:
        raise
    except Exception as exc:
        raise OcrApiError(422, "ocr_invalid_file", "PDF 解析或渲染失败") from exc
    finally:
        if pdf is not None:
            pdf.close()


class PdfPageRenderer:
    """在单个 pypdfium2 文档句柄上按需渲染需要 OCR 的页面（线程安全引用计数关闭）。"""

    def __init__(self, content: bytes, *, dpi: int, max_pixels: int) -> None:
        self._content = content
        self._scale = dpi / 72.0
        self._max_pixels = max_pixels
        self._pdf: pdfium.PdfDocument | None = None
        self._lock = threading.Lock()
        self._in_flight = 0
        self._close_requested = False

    def open(self) -> PdfPageRenderer:
        try:
            pdf = pdfium.PdfDocument(self._content)
        except Exception as exc:
            raise OcrApiError(422, "ocr_invalid_file", "PDF 解析或渲染失败") from exc
        with self._lock:
            if self._close_requested:
                pdf.close()
                raise RuntimeError("PDF renderer is closed")
            self._pdf = pdf
        return self

    def close(self) -> None:
        pdf_to_close: pdfium.PdfDocument | None = None
        with self._lock:
            self._close_requested = True
            if self._in_flight == 0 and self._pdf is not None:
                pdf_to_close = self._pdf
                self._pdf = None
        if pdf_to_close is not None:
            pdf_to_close.close()

    def __enter__(self) -> PdfPageRenderer:
        return self.open()

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()

    def render_page(self, plan: PdfPagePlan) -> RenderedPdfPage:
        if not plan.needs_ocr:
            return RenderedPdfPage(
                page_number=plan.page_number,
                extracted_text=plan.extracted_text,
                image=None,
            )
        with self._lock:
            if self._close_requested or self._pdf is None:
                raise RuntimeError("PDF renderer is not open")
            pdf = self._pdf
            self._in_flight += 1

        page = None
        bitmap = None
        pil_image: Image.Image | None = None
        try:
            page = pdf[plan.page_number - 1]
            bitmap = page.render(scale=self._scale)
            rendered_bitmap = bitmap.to_pil()
            try:
                pil_image = rendered_bitmap.convert("RGB")
            finally:
                rendered_bitmap.close()
            width, height = pil_image.size
            if width * height > self._max_pixels:
                pil_image.close()
                pil_image = None
                raise OcrApiError(
                    422,
                    "ocr_invalid_file",
                    f"PDF 第 {plan.page_number} 页渲染尺寸超限",
                )
            rendered = RenderedPdfPage(
                page_number=plan.page_number,
                extracted_text=plan.extracted_text,
                image=pil_image,
            )
            pil_image = None
            return rendered
        except OcrApiError:
            raise
        except Exception as exc:
            raise OcrApiError(422, "ocr_invalid_file", "PDF 解析或渲染失败") from exc
        finally:
            if pil_image is not None:
                pil_image.close()
            if bitmap is not None:
                bitmap.close()
            if page is not None:
                page.close()
            pdf_to_close: pdfium.PdfDocument | None = None
            with self._lock:
                self._in_flight -= 1
                if self._close_requested and self._in_flight == 0 and self._pdf is not None:
                    pdf_to_close = self._pdf
                    self._pdf = None
            if pdf_to_close is not None:
                pdf_to_close.close()


def inspect_and_render_pdf(
    content: bytes,
    *,
    pages_spec: str | None,
    max_pages: int,
    skip_text_pages: bool,
    min_text_chars: int,
    dpi: int,
    max_pixels: int,
) -> tuple[int, list[RenderedPdfPage]]:
    """兼容入口：检查 PDF 并一次性返回所有需要 OCR 的页面位图。"""
    inspection = inspect_pdf(
        content,
        pages_spec=pages_spec,
        max_pages=max_pages,
        skip_text_pages=skip_text_pages,
        min_text_chars=min_text_chars,
    )
    rendered: list[RenderedPdfPage] = []
    try:
        with PdfPageRenderer(content, dpi=dpi, max_pixels=max_pixels) as renderer:
            for plan in inspection.pages:
                rendered.append(renderer.render_page(plan))
        return inspection.total_pages, rendered
    except OcrApiError:
        _close_rendered_pages(rendered)
        raise
    except Exception as exc:
        _close_rendered_pages(rendered)
        raise OcrApiError(422, "ocr_invalid_file", "PDF 解析或渲染失败") from exc
    except BaseException:
        _close_rendered_pages(rendered)
        raise


def _close_rendered_pages(rendered: list[RenderedPdfPage]) -> None:
    for item in rendered:
        if item.image is not None:
            item.image.close()
