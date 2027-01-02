from __future__ import annotations

from typing import Any

from .models import RagExecuteResponse


def classify_failure_stage(
    det_scores: dict[str, float],
    ragas_scores: dict[str, float],
    response: RagExecuteResponse,
    faithfulness_threshold: float = 0.75,
) -> str:
    retrieve_recall = det_scores.get("retrieve_recall_at_k", 1.0)
    rerank_recall = det_scores.get("rerank_recall_at_k", 1.0)
    citation_grounding = det_scores.get("citation_grounding", 1.0)
    assessment = response.rag_trace.get("evidence_assessment") if isinstance(response.rag_trace, dict) else None
    sufficiency = str(assessment.get("sufficiency") or "").upper() if isinstance(assessment, dict) else ""

    if rerank_recall == 0.0 and sufficiency == "SUFFICIENT":
        return "RETRY_MISSED"
    if retrieve_recall == 0.0:
        return "RETRIEVAL_MISS"
    if retrieve_recall > 0.0 and rerank_recall == 0.0:
        return "RERANK_DROP"
    if citation_grounding < 1.0:
        return "CITATION_INVALID"
    if ragas_scores:
        ctx_recall = ragas_scores.get("ragas_context_recall", 0.0)
        faithfulness = ragas_scores.get("ragas_faithfulness", 1.0)
        if ctx_recall >= 0.8 and faithfulness < faithfulness_threshold:
            return "GENERATION_HALLUCINATION"
    return "PASS"
