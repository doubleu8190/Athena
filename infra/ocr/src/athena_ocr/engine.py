"""PaddleOCR 推理引擎封装：信号量并发控制、线程池隔离与输出标准化。"""

from __future__ import annotations

import asyncio
import os
import time
from collections.abc import AsyncIterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Protocol

from PIL import Image

from athena_ocr.config import OcrSettings
from athena_ocr.schemas import OcrApiError, OcrTextLine


class OcrBackend(Protocol):
    """内部推理后端协议，便于单测注入轻量 Mock 引擎。"""

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]: ...


def _close_images(images: list[Image.Image]) -> None:
    for image in images:
        image.close()


def _normalize_bbox(raw_poly: Any) -> list[list[float]]:
    points: list[list[float]] = []
    if raw_poly is None:
        return points
    for pt in raw_poly:
        if len(pt) >= 2:
            points.append([float(pt[0]), float(pt[1])])
    return points


def _request_timeout_error() -> OcrApiError:
    return OcrApiError(504, "ocr_timeout", "OCR 推理超时，请减少单次页数后重试")


def _consume_future_exception(future: asyncio.Future[Any]) -> None:
    if not future.cancelled():
        future.exception()


def _parse_paddle_predict_result(raw_result: Any) -> list[OcrTextLine]:
    """兼容 PaddleOCR 3.x predict() 与传统 ocr() 的返回结构并标准化为 OcrTextLine 列表。"""
    if not raw_result:
        return []

    lines: list[OcrTextLine] = []
    for item in raw_result:
        # PaddleOCR 3.x (PaddleX pipeline) 返回 dict 或带 rec_texts/rec_scores/dt_polys 的对象
        if isinstance(item, dict) or (hasattr(item, "get") and callable(item.get)):
            rec_texts = item.get("rec_texts") or []
            rec_scores = item.get("rec_scores") or []
            dt_polys = item.get("dt_polys") or item.get("rec_polys") or []
            for idx, text in enumerate(rec_texts):
                cleaned = str(text).strip()
                if not cleaned:
                    continue
                score = float(rec_scores[idx]) if idx < len(rec_scores) else 0.0
                poly = _normalize_bbox(dt_polys[idx]) if idx < len(dt_polys) else []
                lines.append(OcrTextLine(text=cleaned, confidence=score, bbox=poly))
            continue

        # 兼容列表格式 [[poly, (text, score)], ...]
        if isinstance(item, list):
            for entry in item:
                if not isinstance(entry, (list, tuple)) or len(entry) < 2:
                    continue
                poly = _normalize_bbox(entry[0])
                rec = entry[1]
                if isinstance(rec, (list, tuple)) and len(rec) >= 2:
                    cleaned = str(rec[0]).strip()
                    if cleaned:
                        lines.append(
                            OcrTextLine(text=cleaned, confidence=float(rec[1]), bbox=poly)
                        )
    return lines


class _PaddleOcrBackend:
    """延迟导入 PaddleOCR 并加载 PP-OCRv6_medium 模型。"""

    def __init__(self, settings: OcrSettings) -> None:
        cache_dir = Path(settings.model_cache_dir)
        cache_dir.mkdir(parents=True, exist_ok=True)
        os.environ.setdefault("PADDLE_PDX_CACHE_HOME", str(cache_dir))

        from paddleocr import PaddleOCR

        self._ocr = PaddleOCR(
            use_doc_orientation_classify=False,
            use_doc_unwarping=False,
            use_textline_orientation=False,
            device=settings.device,
        )

    def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        import numpy as np

        converted: Image.Image | None = None
        try:
            target = image
            if image.mode != "RGB":
                converted = image.convert("RGB")
                target = converted
            rgb_array = np.asarray(target)
        finally:
            if converted is not None:
                converted.close()
        if hasattr(self._ocr, "predict"):
            raw = self._ocr.predict(rgb_array)
        else:
            raw = self._ocr.ocr(rgb_array, cls=False)
        return _parse_paddle_predict_result(raw)


class _SemaphoreLease:
    def __init__(self, semaphore: asyncio.Semaphore) -> None:
        self._semaphore = semaphore
        self._released = False

    def release(self) -> None:
        if self._released:
            return
        self._released = True
        self._semaphore.release()


def _close_image(image: Image.Image | None) -> None:
    if image is not None:
        image.close()


class OcrSession:
    """持有单个并发许可的逐页推理会话，请求超时从获取许可后开始计时。"""

    def __init__(
        self,
        engine: OcrEngine,
        backend: OcrBackend,
        lease: _SemaphoreLease,
    ) -> None:
        self._engine = engine
        self._backend = backend
        self._lease = lease
        self._deadline = time.monotonic() + engine._settings.request_timeout_seconds
        self._pending: asyncio.Future[list[OcrTextLine]] | None = None
        self._pending_image: Image.Image | None = None
        self._closed = False

    def remaining_timeout(self) -> float:
        return self._deadline - time.monotonic()

    async def _recognize(self, image: Image.Image) -> list[OcrTextLine]:
        if self._closed or self._pending is not None or self._pending_image is not None:
            raise RuntimeError("OCR session is not available")
        remaining = self._deadline - time.monotonic()
        if remaining <= 0:
            raise _request_timeout_error()

        loop = asyncio.get_running_loop()
        try:
            pending = loop.run_in_executor(
                self._engine._executor, self._backend.recognize_image, image
            )
        except Exception as exc:
            raise OcrApiError(500, "ocr_internal_error", f"OCR 推理执行失败: {exc}") from exc
        pending.add_done_callback(_consume_future_exception)
        self._pending = pending
        try:
            return await asyncio.wait_for(asyncio.shield(pending), timeout=remaining)
        except TimeoutError as exc:
            raise _request_timeout_error() from exc
        except OcrApiError:
            raise
        except Exception as exc:
            raise OcrApiError(500, "ocr_internal_error", f"OCR 推理执行失败: {exc}") from exc
        finally:
            if pending.done():
                self._pending = None

    async def recognize_image(self, image: Image.Image) -> list[OcrTextLine]:
        """识别单页，位图由调用方管理生命周期。"""
        return await self._recognize(image)

    async def recognize_page(self, image: Image.Image) -> list[OcrTextLine]:
        """识别单页并接管位图释放，超时或取消时等待后台推理结束后再关闭。"""
        try:
            lines = await self._recognize(image)
        except BaseException:
            if self._pending is None:
                image.close()
            else:
                self._pending_image = image
            raise
        image.close()
        return lines

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        pending = self._pending
        self._pending = None
        image = self._pending_image
        self._pending_image = None

        if pending is None or pending.done():
            try:
                _close_image(image)
            finally:
                self._lease.release()
            return

        def _finish(_: asyncio.Future[list[OcrTextLine]]) -> None:
            try:
                _close_image(image)
            finally:
                self._lease.release()

        pending.add_done_callback(_finish)


class OcrEngine:
    """线程隔离 + 异步信号量限流保护的 OCR 引擎管理器。"""

    def __init__(self, settings: OcrSettings, backend: OcrBackend | None = None) -> None:
        self._settings = settings
        self._backend: OcrBackend | None = backend
        self._ready = backend is not None
        self._semaphore = asyncio.Semaphore(settings.max_concurrency)
        self._executor = ThreadPoolExecutor(
            max_workers=settings.max_concurrency,
            thread_name_prefix="athena-ocr-worker",
        )

    @property
    def is_ready(self) -> bool:
        return self._ready and self._backend is not None

    def startup(self) -> None:
        """预热加载 PaddleOCR 模型（允许外部在 lifespan 或预加载脚本中调用）。"""
        if self._backend is None:
            self._backend = _PaddleOcrBackend(self._settings)
        self._ready = True

    def shutdown(self) -> None:
        self._ready = False
        self._executor.shutdown(wait=False)

    @asynccontextmanager
    async def session(self) -> AsyncIterator[OcrSession]:
        """获取并发许可并返回共享请求超时预算的逐页推理会话。"""
        if not self.is_ready or self._backend is None:
            raise OcrApiError(503, "ocr_engine_not_ready", "OCR 引擎尚未就绪")

        try:
            await asyncio.wait_for(
                self._semaphore.acquire(),
                timeout=self._settings.queue_timeout_seconds,
            )
        except TimeoutError as exc:
            raise OcrApiError(503, "ocr_busy", "OCR 服务并发队列已满，请稍后重试") from exc

        backend = self._backend
        session = OcrSession(self, backend, _SemaphoreLease(self._semaphore))
        try:
            yield session
        finally:
            session.close()

    async def recognize_images(self, images: list[Image.Image]) -> list[list[OcrTextLine]]:
        """在并发信号量保护下按顺序识别一组图片并接管其释放。"""
        if not self.is_ready or self._backend is None:
            _close_images(images)
            raise OcrApiError(503, "ocr_engine_not_ready", "OCR 引擎尚未就绪")

        session_entered = False
        next_index = 0
        try:
            async with self.session() as session:
                session_entered = True
                results: list[list[OcrTextLine]] = []
                while next_index < len(images):
                    results.append(await session.recognize_page(images[next_index]))
                    next_index += 1
                return results
        except BaseException:
            if not session_entered:
                _close_images(images)
            else:
                _close_images(images[next_index + 1 :])
            raise
