from __future__ import annotations

import math
import re
from typing import Any

from .models import ExpectedEvidence, RagCaseSpec, RagExecuteResponse

CITATION_INDEX_PATTERN = re.compile(r"\[(\d+)\]")


def _normalize_locator(loc: dict[str, Any]) -> tuple[str, str]:
    kind = str(loc.get("kind") or "").lower()
    if loc.get("page") is not None:
        return (kind, f"page:{loc['page']}")
    if loc.get("heading"):
        return (kind, f"heading:{loc['heading']}")
    if loc.get("sheet"):
        return (kind, f"sheet:{loc['sheet']}")
    if loc.get("value") is not None:
        return (kind, f"value:{loc['value']}")
    return (kind, "")


def _matches_evidence(item: dict[str, Any], expected: ExpectedEvidence) -> bool:
    if expected.expected_chunk_ids:
        item_cids = set(item.get("chunk_ids") or [])
        if item.get("chunk_id"):
            item_cids.add(str(item["chunk_id"]))
        return bool(item_cids & set(expected.expected_chunk_ids))

    doc_id = str(item.get("document_id") or "")
    if expected.document_id and doc_id != expected.document_id:
        return False
    if expected.document_key and expected.document_key not in str(item.get("title") or "") and not expected.document_id:
        return False
    if expected.locators:
        item_locs = {_normalize_locator(l) for l in (item.get("locators") or []) if isinstance(l, dict)}
        exp_locs = {_normalize_locator(l) for l in expected.locators if isinstance(l, dict)}
        return bool(item_locs & exp_locs)
    return bool(expected.document_id or expected.document_key)


def _rank_metrics(items: list[dict[str, Any]], expected_list: list[ExpectedEvidence], k: int) -> dict[str, float]:
    if not expected_list:
        return {"recall_at_k": 1.0, "mrr": 1.0, "ndcg": 1.0}

    top_items = items[: max(1, k)]
    matched_evidence: set[int] = set()
    first_hit_rank: int | None = None
    dcg = 0.0

    for rank_idx, item in enumerate(top_items, start=1):
        best_grade = 0
        for ev_idx, ev in enumerate(expected_list):
            if _matches_evidence(item, ev):
                matched_evidence.add(ev_idx)
                best_grade = max(best_grade, max(1, ev.relevance_grade))
        if best_grade > 0:
            if first_hit_rank is None:
                first_hit_rank = rank_idx
            dcg += (2**best_grade - 1) / math.log2(rank_idx + 1)

    ideal_grades = sorted((max(1, ev.relevance_grade) for ev in expected_list), reverse=True)[: max(1, k)]
    idcg = sum((2**g - 1) / math.log2(idx + 1) for idx, g in enumerate(ideal_grades, start=1))

    recall = len(matched_evidence) / len(expected_list)
    mrr = 1.0 / first_hit_rank if first_hit_rank is not None else 0.0
    ndcg = (dcg / idcg) if idcg > 0 else 0.0
    return {"recall_at_k": round(recall, 4), "mrr": round(mrr, 4), "ndcg": round(ndcg, 4)}


def _extract_retrieved_items(raw_candidates: Any) -> list[dict[str, Any]]:
    rounds = raw_candidates if isinstance(raw_candidates, list) else ([raw_candidates] if isinstance(raw_candidates, dict) else [])
    seen: set[str] = set()
    ordered: list[dict[str, Any]] = []
    for round_obj in rounds:
        if not isinstance(round_obj, dict):
            continue
        for qr in round_obj.get("query_results") or []:
            if not isinstance(qr, dict):
                continue
            for hit in qr.get("hits") or []:
                if not isinstance(hit, dict):
                    continue
                cid = str(hit.get("chunk_id") or "")
                if cid and cid in seen:
                    continue
                if cid:
                    seen.add(cid)
                ordered.append(hit)
    return ordered


def _extract_reranked_items(reranked_evidence: Any) -> list[dict[str, Any]]:
    if isinstance(reranked_evidence, dict):
        return [i for i in (reranked_evidence.get("items") or []) if isinstance(i, dict)]
    return []


def _citation_grounding(final_output: dict[str, Any], reranked_items: list[dict[str, Any]]) -> float:
    answer = str(final_output.get("answer") or "")
    citations = [c for c in (final_output.get("citations") or []) if isinstance(c, dict)]
    cited_indices = {int(m) for m in CITATION_INDEX_PATTERN.findall(answer)}
    if not cited_indices and not citations:
        return 1.0

    valid_pairs: set[tuple[str, str]] = set()
    for item in reranked_items:
        doc_id = str(item.get("document_id") or "")
        if item.get("chunk_id"):
            valid_pairs.add((str(item["chunk_id"]), doc_id))
        for cid in item.get("chunk_ids") or []:
            valid_pairs.add((str(cid), doc_id))

    citation_by_index: dict[int, dict[str, Any]] = {}
    duplicate_indices: set[int] = set()
    for c in citations:
        raw_index = c.get("index")
        if raw_index is not None:
            try:
                parsed_index = int(raw_index)
            except (ValueError, TypeError):
                continue
            if parsed_index in citation_by_index:
                duplicate_indices.add(parsed_index)
            else:
                citation_by_index[parsed_index] = c

    total_checks = max(len(cited_indices), len(citations))
    if total_checks == 0:
        return 1.0

    valid_count = 0
    for idx in cited_indices:
        if idx in duplicate_indices:
            continue
        c = citation_by_index.get(idx)
        if not c:
            continue
        cid = str(c.get("chunk_id") or "")
        doc_id = str(c.get("document_id") or "")
        if (cid, doc_id) in valid_pairs:
            valid_count += 1

    if not cited_indices and citations:
        for c in citations:
            cid = str(c.get("chunk_id") or "")
            doc_id = str(c.get("document_id") or "")
            if (cid, doc_id) in valid_pairs:
                valid_count += 1

    return round(valid_count / total_checks, 4)


def _abstention_accuracy(final_output: dict[str, Any], expected_answerable: bool) -> float:
    sufficiency = str(final_output.get("sufficiency") or "").upper()
    citations = final_output.get("citations") or []
    is_abstained = sufficiency == "INSUFFICIENT" and len(citations) == 0
    if not expected_answerable:
        return 1.0 if is_abstained else 0.0
    return 0.0 if sufficiency == "INSUFFICIENT" else 1.0


def evaluate_deterministic(
    case: RagCaseSpec,
    response: RagExecuteResponse,
    top_k: int = 5,
) -> dict[str, float]:
    trace = response.rag_trace or {}
    final_output = response.final_output if isinstance(response.final_output, dict) else {}

    retrieved_items = _extract_retrieved_items(trace.get("raw_candidates"))
    reranked_items = _extract_reranked_items(trace.get("reranked_evidence"))

    ret = _rank_metrics(retrieved_items, case.expected_evidence, top_k)
    rr = _rank_metrics(reranked_items, case.expected_evidence, top_k)

    rounds = float(trace.get("rounds") or trace.get("retry_count") or 1)
    degraded_reasons = []
    if isinstance(trace.get("reranked_evidence"), dict):
        degraded_reasons = list(trace["reranked_evidence"].get("degraded_reasons") or [])

    return {
        "retrieve_recall_at_k": ret["recall_at_k"],
        "retrieve_mrr": ret["mrr"],
        "retrieve_ndcg": ret["ndcg"],
        "rerank_recall_at_k": rr["recall_at_k"],
        "rerank_mrr": rr["mrr"],
        "rerank_ndcg": rr["ndcg"],
        "rerank_delta_mrr": round(rr["mrr"] - ret["mrr"], 4),
        "rerank_delta_ndcg": round(rr["ndcg"] - ret["ndcg"], 4),
        "citation_grounding": _citation_grounding(final_output, reranked_items),
        "abstention_accuracy": _abstention_accuracy(final_output, case.expected_answerable),
        "retry_rounds": rounds,
        "degraded_flag": 1.0 if degraded_reasons else 0.0,
    }
