"""知识库请求与响应 DTO 模型（对应 KnowledgeModels.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from pydantic import BaseModel, ConfigDict, Field


class CreateKnowledgeBaseRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    visibility_scope: str = "personal"
    owner_department_id: str | None = None


class UpdateKnowledgeBaseRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str | None = Field(default=None, min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)


class KnowledgeBaseResponse(BaseModel):
    id: str
    owner_id: str
    name: str
    description: str | None = None
    visibility_scope: str
    owner_department_id: str | None = None
    created_at: datetime
    updated_at: datetime


class KnowledgeBaseListResponse(BaseModel):
    items: list[KnowledgeBaseResponse]
    total: int = 0
    page: int = 1
    page_size: int = 20


class CreateTextDocumentRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    title: str = Field(min_length=1, max_length=255)
    text: str = Field(min_length=1, max_length=1_000_000)


class KnowledgeDocumentPatchRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    title: str = Field(min_length=1, max_length=255)


class KnowledgeDocumentResponse(BaseModel):
    id: str
    knowledge_base_id: str
    title: str
    active_version_id: str | None = None
    pending_version_id: str | None = None
    latest_version: KnowledgeVersionResponse | None = None
    created_at: datetime
    updated_at: datetime


class KnowledgeDocumentListResponse(BaseModel):
    items: list[KnowledgeDocumentResponse]
    total: int = 0
    page: int = 1
    page_size: int = 20


class KnowledgeVersionResponse(BaseModel):
    id: str
    document_id: str
    source_id: str
    state: str
    profile_id: str | None = None
    chunk_count: int = 0
    error_code: str | None = None
    warnings: list[str] = Field(default_factory=list)
    created_at: datetime
    completed_at: datetime | None = None
    activated_at: datetime | None = None


class KnowledgeVersionListResponse(BaseModel):
    items: list[KnowledgeVersionResponse]


class KnowledgeImportResponse(BaseModel):
    document_id: str
    version_id: str
    state: str
    status_url: str


class SearchKnowledgeRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    query: str = Field(min_length=1, max_length=4000)
    limit: int = Field(default=8, ge=1, le=20)
    context_budget: int = Field(default=4000, ge=1, le=20000)


class SearchHitResponse(BaseModel):
    chunk_id: str
    knowledge_base_id: str
    document_id: str
    version_id: str
    title: str
    text: str
    locators: list[dict[str, Any]] = Field(default_factory=list)
    channels: list[str] = Field(default_factory=list)
    rank: float = 0.0
    chunk_ordinal: int = 0


class SearchResultResponse(BaseModel):
    hits: list[SearchHitResponse] = Field(default_factory=list)
    channels: list[str] = Field(default_factory=list)
    degraded_reasons: list[str] = Field(default_factory=list)
