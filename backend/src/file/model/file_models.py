"""会话文件 DTO 模型（对应 FileModels.java 与前端 schema.d.ts）。"""

from __future__ import annotations

from datetime import datetime
from typing import Literal

from pydantic import BaseModel


class SessionFileResponse(BaseModel):
    id: str
    session_id: str
    filename: str
    label: str | None = None
    mime_type: str
    size_bytes: int
    source: str
    extraction_status: str = "none"
    extracted_text_bytes: int | None = None
    extraction_error_code: str | None = None
    created_at: datetime


class SessionFileListResponse(BaseModel):
    items: list[SessionFileResponse]
    next_after_file_id: str | None = None


class SessionFileContentResponse(BaseModel):
    """会话文件文本分页读取响应。"""

    file: SessionFileResponse
    content: str
    offset: int
    next_offset: int
    eof: bool
    truncated: bool
    source_kind: Literal["raw_text", "extracted_document"] = "raw_text"
