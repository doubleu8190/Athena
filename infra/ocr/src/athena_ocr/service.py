"""OCR 识别编排服务：输入校验、PDF/图片分发、批量推理与结果聚合。"""

from __future__ import annotations

import time
import uuid

from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrEngine
from athena_ocr.pdf_renderer import (
    detect_file_type,
    inspect_and_render_pdf,
    open_validated_image,
)
from athena_ocr.schemas import (
    OcrApiError,
    OcrPageResult,
    OcrRecognizeResponse,
)


async def recognize_bytes(
    *,
    engine: OcrEngine,
    settings: OcrSettings,
    filename: str,
    content: bytes,
    pages_spec: str | None = None,
    skip_text_pages: bool = True,
    min_text_chars: int | None = None,
    dpi: int | None = None,
    include_details: bool = False,
    request_id: str | None = None,
) -> OcrRecognizeResponse:
    """执行单次图片或 PDF 的同步 OCR 识别。"""
    started = time.perf_counter()
    req_id = request_id or f"ocr_{uuid.uuid4().hex[:16]}"

    if len(content) > settings.max_file_bytes:
        raise OcrApiError(
            413,
            "ocr_file_too_large",
            f"文件大小超过上限 ({settings.max_file_bytes} 字节)",
        )

    effective_dpi = dpi if dpi is not None else settings.default_dpi
    if effective_dpi < 72 or effective_dpi > 300:
        raise OcrApiError(422, "ocr_invalid_params", "dpi 必须在 72..300 之间")

    effective_min_chars = (
        min_text_chars if min_text_chars is not None else settings.default_min_text_chars
    )
    if effective_min_chars < 0:
        raise OcrApiError(422, "ocr_invalid_params", "min_text_chars 不能为负数")

    file_type = detect_file_type(filename, content)

    if file_type == "image":
        image = open_validated_image(content, settings.max_image_pixels)
        try:
            batch_lines = await engine.recognize_images([image])
        finally:
            image.close()

        lines = batch_lines[0] if batch_lines else []
        page_text = "\n".join(line.text for line in lines if line.text)
        page_result = OcrPageResult(
            page=1,
            text=page_text,
            source="ocr",
            engine_skipped=False,
            details=lines if include_details else None,
        )
        elapsed_ms = int((time.perf_counter() - started) * 1000)
        return OcrRecognizeResponse(
            request_id=req_id,
            filename=filename,
            file_type="image",
            total_pages=1,
            processed_pages=1,
            text=page_text,
            pages=[page_result],
            elapsed_ms=elapsed_ms,
        )

    # PDF 按页检测文本：有足够文本的页直接复用，稀疏页统一批量送入 OCR 推理
    total_pages, rendered_pages = inspect_and_render_pdf(
        content,
        pages_spec=pages_spec,
        max_pages=settings.max_pages_per_request,
        skip_text_pages=skip_text_pages,
        min_text_chars=effective_min_chars,
        dpi=effective_dpi,
        max_pixels=settings.max_image_pixels,
    )

    ocr_indices: list[int] = [
        idx for idx, item in enumerate(rendered_pages) if item.image is not None
    ]
    ocr_images = [
        rendered_pages[idx].image
        for idx in ocr_indices
        if rendered_pages[idx].image is not None
    ]

    try:
        recognized_batches = await engine.recognize_images(ocr_images) if ocr_images else []
    finally:
        for img in ocr_images:
            img.close()

    ocr_result_map = {
        ocr_indices[pos]: lines for pos, lines in enumerate(recognized_batches)
    }

    page_results: list[OcrPageResult] = []
    for idx, item in enumerate(rendered_pages):
        if item.image is None:
            page_results.append(
                OcrPageResult(
                    page=item.page_number,
                    text=item.extracted_text,
                    source="pdf_text",
                    engine_skipped=True,
                    details=[] if include_details else None,
                )
            )
        else:
            lines = ocr_result_map.get(idx, [])
            page_text = "\n".join(line.text for line in lines if line.text)
            page_results.append(
                OcrPageResult(
                    page=item.page_number,
                    text=page_text,
                    source="ocr",
                    engine_skipped=False,
                    details=lines if include_details else None,
                )
            )

    merged_text = "\n\n".join(p.text for p in page_results if p.text.strip())
    elapsed_ms = int((time.perf_counter() - started) * 1000)
    return OcrRecognizeResponse(
        request_id=req_id,
        filename=filename,
        file_type="pdf",
        total_pages=total_pages,
        processed_pages=len(page_results),
        text=merged_text,
        pages=page_results,
        elapsed_ms=elapsed_ms,
    )
