"""文件魔数校验、页码表达式解析与基于 pypdfium2 的 PDF 文本检测/渲染。"""

from __future__ import annotations

import io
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
    previous_max_pixels = Image.MAX_IMAGE_PIXELS
    Image.MAX_IMAGE_PIXELS = max_pixels
    try:
        with Image.open(io.BytesIO(content)) as img:
            width, height = img.size
            if width <= 0 or height <= 0 or width * height > max_pixels:
                raise OcrApiError(422, "ocr_invalid_file", "图片像素尺寸超出允许范围")
            # 按 EXIF 方向矫正后转为 RGB，确保 PaddleOCR 输入格式一致
            transposed = ImageOps.exif_transpose(img)
            return transposed.convert("RGB")
    except OcrApiError:
        raise
    except Image.DecompressionBombError as exc:
        raise OcrApiError(422, "ocr_invalid_file", "图片像素尺寸超出安全上限") from exc
    except Exception as exc:
        raise OcrApiError(422, "ocr_invalid_file", "图片解码失败") from exc
    finally:
        Image.MAX_IMAGE_PIXELS = previous_max_pixels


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
    """读取 PDF 总页数，按需跳过已有文本页，仅对需要 OCR 的页面执行渲染。"""
    pdf: pdfium.PdfDocument | None = None
    rendered: list[RenderedPdfPage] = []
    try:
        pdf = pdfium.PdfDocument(content)
        total_pages = len(pdf)
        target_pages = parse_page_spec(pages_spec, total_pages, max_pages)
        scale = dpi / 72.0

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

                if skip_text_pages and len(extracted_text) >= min_text_chars:
                    rendered.append(
                        RenderedPdfPage(
                            page_number=page_no,
                            extracted_text=extracted_text,
                            image=None,
                        )
                    )
                    continue

                bitmap = page.render(scale=scale)
                try:
                    pil_image = bitmap.to_pil().convert("RGB")
                finally:
                    bitmap.close()

                w, h = pil_image.size
                if w * h > max_pixels:
                    pil_image.close()
                    raise OcrApiError(422, "ocr_invalid_file", f"PDF 第 {page_no} 页渲染尺寸超限")

                rendered.append(
                    RenderedPdfPage(
                        page_number=page_no,
                        extracted_text=extracted_text,
                        image=pil_image,
                    )
                )
            finally:
                page.close()

        return total_pages, rendered
    except OcrApiError:
        for item in rendered:
            if item.image is not None:
                item.image.close()
        raise
    except Exception as exc:
        for item in rendered:
            if item.image is not None:
                item.image.close()
        raise OcrApiError(422, "ocr_invalid_file", "PDF 解析或渲染失败") from exc
    finally:
        if pdf is not None:
            pdf.close()
