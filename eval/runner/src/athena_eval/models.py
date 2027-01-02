from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field


class ExpectedEvidence(BaseModel):
    document_id: str | None = None
    document_key: str | None = None
    locators: list[dict[str, Any]] = Field(default_factory=list)
    expected_facts: list[str] = Field(default_factory=list)
    relevance_grade: int = 3
    expected_chunk_ids: list[str] = Field(default_factory=list)


class RagCaseSpec(BaseModel):
    case_id: str = ""
    query: str
    knowledge_base_ids: list[str] | None = None
    expected_answerable: bool = True
    reference_answer: str = ""
    expected_evidence: list[ExpectedEvidence] = Field(default_factory=list)
    pinned_corpus_fingerprint: str | None = None
    tags: list[str] = Field(default_factory=list)


class VariantConfig(BaseModel):
    name: str
    graph_slug: str = "rag_corrective_default"
    graph_version_id: str | None = None
    knowledge_base_ids: list[str] | None = None
    model_profile_id: str | None = None
    retrieval_options: dict[str, Any] = Field(default_factory=dict)


class ThresholdConfig(BaseModel):
    min_rerank_recall_at_k: float = 0.0
    min_citation_grounding: float = 0.0
    min_abstention_accuracy: float = 0.0
    min_ragas_faithfulness: float = 0.0


class ExperimentConfig(BaseModel):
    experiment_name: str
    dataset_name: str
    top_k: int = 5
    max_concurrency: int = 4
    strict_corpus_fingerprint: bool = False
    thresholds: ThresholdConfig = Field(default_factory=ThresholdConfig)
    variants: list[VariantConfig] = Field(default_factory=list)


class RagExecuteResponse(BaseModel):
    run_id: str
    trace_id: str
    graph_version_id: str
    status: str
    corpus_fingerprint: str
    final_output: dict[str, Any] | str | None = None
    rag_trace: dict[str, Any] = Field(default_factory=dict)


class RagasModelConfig(BaseModel):
    llm_base_url: str
    llm_api_key: str
    llm_model: str
    embedding_base_url: str
    embedding_api_key: str
    embedding_model: str


class CaseScoreBundle(BaseModel):
    deterministic: dict[str, float] = Field(default_factory=dict)
    ragas: dict[str, float] = Field(default_factory=dict)
    failure_stage: str = "PASS"
    corpus_drifted: bool = False
