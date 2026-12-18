"""OCR 识别编排服务：输入校验、PDF/图片分发、批量推理与结果聚合。"""

from __future__ import annotations

import asyncio
import time
import uuid

from athena_ocr.config import OcrSettings
from athena_ocr.engine import OcrEngine
from athena_ocr.pdf_renderer import (
    PdfPagePlan,
    PdfPageRenderer,
    detect_file_type,
    inspect_pdf,
    open_validated_image,
)
from athena_ocr.schemas import (
    OcrApiError,
    OcrPageResult,
    OcrRecognizeResponse,
)


def _text_page_result(plan: PdfPagePlan, include_details: bool) -> OcrPageResult:
    return OcrPageResult(
        page=plan.page_number,
        text=plan.extracted_text,
        source="pdf_text",
        engine_skipped=True,
        details=[] if include_details else None,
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
        async with engine.session() as session:
            remaining = session.remaining_timeout()
            if remaining <= 0:
                raise OcrApiError(504, "ocr_timeout", "OCR 推理超时，请减少单次页数后重试")
            image = await asyncio.to_thread(
                open_validated_image, content, settings.max_image_pixels
            )
            lines = await session.recognize_page(image)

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

    inspection = await asyncio.to_thread(
        inspect_pdf,
        content,
        pages_spec=pages_spec,
        max_pages=settings.max_pages_per_request,
        skip_text_pages=skip_text_pages,
        min_text_chars=effective_min_chars,
    )

    page_results: list[OcrPageResult] = []
    if any(plan.needs_ocr for plan in inspection.pages):
        # 渲染与推理都在并发许可内逐页执行，单页位图识别完成后立即释放
        async with engine.session() as session:
            renderer = PdfPageRenderer(
                content,
                dpi=effective_dpi,
                max_pixels=settings.max_image_pixels,
            )
            await asyncio.to_thread(renderer.open)
            try:
                for plan in inspection.pages:
                    if not plan.needs_ocr:
                        page_results.append(_text_page_result(plan, include_details))
                        continue

                    remaining = session.remaining_timeout()
                    if remaining <= 0:
                        raise OcrApiError(
                            504, "ocr_timeout", "OCR 推理超时，请减少单次页数后重试"
                        )
                    render_task = asyncio.create_task(
                        asyncio.to_thread(renderer.render_page, plan)
                    )

                    def _cleanup_unconsumed_render(
                        task: asyncio.Task[object],
                    ) -> None:
                        if task.cancelled():
                            return
                        exc = task.exception()
                        if exc is not None:
                            return
                        res = task.result()
                        img = getattr(res, "image", None)
                        if img is not None:
                            img.close()

                    try:
                        rendered = await asyncio.wait_for(
                            asyncio.shield(render_task), timeout=remaining
                        )
                    except TimeoutError as exc:
                        render_task.add_done_callback(_cleanup_unconsumed_render)
                        raise OcrApiError(
                            504, "ocr_timeout", "OCR 推理超时，请减少单次页数后重试"
                        ) from exc
                    except asyncio.CancelledError:
                        render_task.add_done_callback(_cleanup_unconsumed_render)
                        raise

                    page_image = rendered.image
                    if page_image is None:
                        raise OcrApiError(500, "ocr_internal_error", "PDF 页面未生成位图")
                    lines = await session.recognize_page(page_image)
                    page_text = "\n".join(line.text for line in lines if line.text)
                    page_results.append(
                        OcrPageResult(
                            page=plan.page_number,
                            text=page_text,
                            source="ocr",
                            engine_skipped=False,
                            details=lines if include_details else None,
                        )
                    )
            finally:
                await asyncio.to_thread(renderer.close)
    else:
        for plan in inspection.pages:
            page_results.append(_text_page_result(plan, include_details))

    merged_text = "\n\n".join(p.text for p in page_results if p.text.strip())
    elapsed_ms = int((time.perf_counter() - started) * 1000)
    return OcrRecognizeResponse(
        request_id=req_id,
        filename=filename,
        file_type="pdf",
        total_pages=inspection.total_pages,
        processed_pages=len(page_results),
        text=merged_text,
        pages=page_results,
        elapsed_ms=elapsed_ms,
    )
