"""对外 REST API 请求/响应模型与统一业务异常定义。"""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, Field

from athena_ocr.config import DEFAULT_MAX_FILE_BYTES


def base64_char_limit(max_file_bytes: int) -> int:
    return 4 * ((max_file_bytes + 2) // 3)


# Base64 请求体的协议层硬上限：默认文件上限的 4 倍解码空间
# 实际文件上限由 settings.max_file_bytes 在端点内校验
MAX_BASE64_CHARS = base64_char_limit(DEFAULT_MAX_FILE_BYTES * 4)


class OcrApiError(Exception):
    """统一业务异常，由 FastAPI 全局异常处理器转换为标准 JSON 错误体。"""

    def __init__(self, status_code: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.message = message


class OcrTextLine(BaseModel):
    """单行 OCR 识别结果（含文本框四点坐标与置信度）。"""

    text: str
    confidence: float
    bbox: list[list[float]]


class OcrPageResult(BaseModel):
    """单页或单张图片的识别结果。"""

    page: int
    text: str
    source: Literal["ocr", "pdf_text", "skipped"]
    engine_skipped: bool
    details: list[OcrTextLine] | None = None


class OcrRecognizeResponse(BaseModel):
    """统一 OCR 识别响应结构。"""

    request_id: str
    filename: str
    file_type: Literal["image", "pdf"]
    total_pages: int
    processed_pages: int
    text: str
    pages: list[OcrPageResult]
    elapsed_ms: int


class OcrBase64Request(BaseModel):
    """Base64 JSON 识别请求体。"""

    filename: str = Field(..., min_length=1, max_length=255)
    content_base64: str = Field(..., min_length=1, max_length=MAX_BASE64_CHARS)
    pages: str | None = None
    skip_text_pages: bool = True
    min_text_chars: int | None = Field(default=None, ge=0)
    dpi: int | None = Field(default=None, ge=72, le=300)
    include_details: bool = False
