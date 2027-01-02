from __future__ import annotations

import json
import math
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from athena_eval.athena_client import AthenaApiError, AthenaRagClient, build_traceparent
from athena_eval.attribution import classify_failure_stage
from athena_eval.metrics_det import evaluate_deterministic
from athena_eval.metrics_ragas import (
    DEFAULT_RAGAS_EMBEDDING_BASE_URL,
    DEFAULT_RAGAS_EMBEDDING_API_KEY,
    DEFAULT_RAGAS_EMBEDDING_MODEL,
    DEFAULT_RAGAS_LLM_API_KEY,
    DEFAULT_RAGAS_LLM_BASE_URL,
    DEFAULT_RAGAS_LLM_MODEL,
    load_ragas_model_config,
)
from athena_eval.models import (
    CaseScoreBundle,
    ExpectedEvidence,
    ExperimentConfig,
    RagCaseSpec,
    RagExecuteResponse,
    ThresholdConfig,
    VariantConfig,
)
from athena_eval.run_experiment import (
    aggregate_means,
    check_corpus_drift,
    check_thresholds,
    evaluate_single_case,
    parse_dataset_item,
)


def _sample_response(
    retrieved_hits: list[dict],
    reranked_items: list[dict],
    final_output: dict,
    assessment: dict | None = None,
    fingerprint: str = "fp_v1",
) -> RagExecuteResponse:
    return RagExecuteResponse(
        run_id="ragrun_1",
        trace_id="4bf92f3577b34da6a3ce929d0e0e4736",
        graph_version_id="gver_rag_corrective_default_v1",
        status="completed",
        corpus_fingerprint=fingerprint,
        final_output=final_output,
        rag_trace={
            "rounds": 1,
            "raw_candidates": [{"round": 1, "query_results": [{"query": "年假", "hits": retrieved_hits}]}],
            "reranked_evidence": {"items": reranked_items, "degraded_reasons": []},
            "evidence_assessment": assessment or {"sufficiency": "SUFFICIENT"},
        },
    )


def test_chunk_independent_retrieval_and_rerank_delta():
    case = RagCaseSpec(
        query="入职两年有几天年假？",
        expected_answerable=True,
        expected_evidence=[
            ExpectedEvidence(document_id="doc_leave", locators=[{"kind": "pdf", "page": 4}], relevance_grade=3)
        ],
    )
    resp = _sample_response(
        retrieved_hits=[
            {"chunk_id": "chk_noise", "document_id": "doc_other", "locators": [{"kind": "pdf", "page": 1}]},
            {"chunk_id": "chk_new_slice_id", "document_id": "doc_leave", "locators": [{"kind": "pdf", "page": 4}]},
        ],
        reranked_items=[
            {"chunk_id": "chk_new_slice_id", "document_id": "doc_leave", "locators": [{"kind": "pdf", "page": 4}]},
        ],
        final_output={
            "answer": "享有 5 天年假[1]。",
            "sufficiency": "SUFFICIENT",
            "citations": [{"index": 1, "chunk_id": "chk_new_slice_id", "document_id": "doc_leave"}],
        },
    )
    scores = evaluate_deterministic(case, resp, top_k=5)
    assert scores["retrieve_recall_at_k"] == 1.0
    assert scores["retrieve_mrr"] == 0.5
    assert scores["rerank_mrr"] == 1.0
    assert scores["rerank_delta_mrr"] == 0.5
    assert scores["citation_grounding"] == 1.0
    assert scores["abstention_accuracy"] == 1.0
    assert classify_failure_stage(scores, {}, resp) == "PASS"


def test_failure_stage_attribution_and_corpus_drift():
    case = RagCaseSpec(
        query="未知政策",
        expected_answerable=True,
        expected_evidence=[ExpectedEvidence(document_id="doc_missing")],
    )
    resp_miss = _sample_response(
        [],
        [],
        {"answer": "未找到", "sufficiency": "INSUFFICIENT", "citations": []},
        assessment={"sufficiency": "INSUFFICIENT"},
    )
    scores_miss = evaluate_deterministic(case, resp_miss)
    assert scores_miss["abstention_accuracy"] == 0.0
    assert classify_failure_stage(scores_miss, {}, resp_miss) == "RETRIEVAL_MISS"

    resp_retry_missed = _sample_response(
        [],
        [],
        {"answer": "误判充分", "sufficiency": "SUFFICIENT", "citations": []},
        assessment={"sufficiency": "SUFFICIENT"},
    )
    scores_retry_missed = evaluate_deterministic(case, resp_retry_missed)
    assert classify_failure_stage(scores_retry_missed, {}, resp_retry_missed) == "RETRY_MISSED"

    resp_drop = _sample_response(
        [{"chunk_id": "c1", "document_id": "doc_missing"}],
        [],
        {"answer": "未找到", "sufficiency": "INSUFFICIENT", "citations": []},
        assessment={"sufficiency": "INSUFFICIENT"},
    )
    scores_drop = evaluate_deterministic(case, resp_drop)
    assert classify_failure_stage(scores_drop, {}, resp_drop) == "RERANK_DROP"

    resp_cit = _sample_response(
        [{"chunk_id": "c1", "document_id": "doc_missing"}],
        [{"chunk_id": "c1", "document_id": "doc_missing"}],
        {"answer": "答案[1]", "sufficiency": "SUFFICIENT", "citations": [{"index": 1, "chunk_id": "fake", "document_id": "doc_missing"}]},
    )
    scores_cit = evaluate_deterministic(case, resp_cit)
    assert scores_cit["citation_grounding"] == 0.0
    assert classify_failure_stage(scores_cit, {}, resp_cit) == "CITATION_INVALID"

    assert check_corpus_drift("fp_old", "fp_new") is True
    assert check_corpus_drift("fp_same", "fp_same") is False


def test_aggregate_means_and_check_thresholds():
    bundles = [
        CaseScoreBundle(
            deterministic={"rerank_recall_at_k": 1.0, "citation_grounding": float("nan")},
            ragas={"ragas_faithfulness": 0.8},
            failure_stage="PASS",
        ),
        CaseScoreBundle(
            deterministic={"rerank_recall_at_k": 0.5, "citation_grounding": float("inf")},
            ragas={"ragas_faithfulness": 0.9},
            failure_stage="PASS",
        ),
    ]
    means = aggregate_means(bundles)
    assert means["rerank_recall_at_k"] == 0.75
    assert means["ragas_faithfulness"] == 0.85
    assert math.isnan(means["citation_grounding"])

    cfg_pass = ExperimentConfig(
        experiment_name="exp",
        dataset_name="ds",
        variants=[VariantConfig(name="v1", graph_slug="rag_corrective_default")],
        thresholds=ThresholdConfig(
            min_rerank_recall_at_k=0.7,
            min_citation_grounding=0.0,
            min_abstention_accuracy=0.0,
            min_ragas_faithfulness=0.8,
        ),
    )
    assert check_thresholds(means, cfg_pass) == []

    cfg_fail = ExperimentConfig(
        experiment_name="exp",
        dataset_name="ds",
        variants=[VariantConfig(name="v1", graph_slug="rag_corrective_default")],
        thresholds=ThresholdConfig(
            min_rerank_recall_at_k=0.9,
            min_citation_grounding=0.5,
            min_abstention_accuracy=0.0,
            min_ragas_faithfulness=0.8,
        ),
    )
    failures = check_thresholds(means, cfg_fail)
    assert any("rerank_recall_at_k" in msg for msg in failures)
    assert any("citation_grounding" in msg and "non-finite" in msg for msg in failures)


def test_athena_rag_client_login_and_traceparent():
    captured: dict[str, object] = {}

    class StubHandler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            if self.path == "/api/v1/auth/login":
                captured["login_body"] = body
                payload = json.dumps({"access_token": "tok_test_123"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            if self.path == "/api/v1/admin/graphs/rag/execute":
                captured["auth"] = self.headers.get("Authorization")
                captured["traceparent"] = self.headers.get("traceparent")
                captured["exec_body"] = body
                payload = json.dumps(
                    {
                        "run_id": "ragrun_stub",
                        "trace_id": "",
                        "graph_version_id": "gver_rag_corrective_default_v1",
                        "status": "completed",
                        "corpus_fingerprint": "fp_stub",
                        "final_output": {"answer": "ok"},
                        "rag_trace": {},
                    }
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            self.send_response(404)
            self.end_headers()

        def log_message(self, format: str, *args: object) -> None:
            return

    tid, tp = build_traceparent("a" * 32)
    assert tid == "a" * 32
    assert tp.startswith("00-" + "a" * 32 + "-")

    server = HTTPServer(("127.0.0.1", 0), StubHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    client = AthenaRagClient(
        base_url=f"http://127.0.0.1:{port}",
        email="admin@example.com",
        password="secret",
    )
    try:
        resp = client.execute_rag(
            query="年假天数",
            variant=VariantConfig(name="v1", graph_slug="rag_corrective_default"),
            default_kb_ids=["kb_1"],
            trace_id="b" * 32,
        )
        assert captured["login_body"] == {"email": "admin@example.com", "password": "secret"}
        assert captured["auth"] == "Bearer tok_test_123"
        assert str(captured["traceparent"]).startswith("00-" + "b" * 32 + "-")
        assert resp.run_id == "ragrun_stub"
        assert resp.trace_id == "b" * 32
        assert resp.corpus_fingerprint == "fp_stub"
    finally:
        client.close()
        server.shutdown()
        server.server_close()


def test_duplicate_citation_index_is_rejected():
    case = RagCaseSpec(
        query="报销标准",
        expected_answerable=True,
        expected_evidence=[ExpectedEvidence(document_id="doc_travel")],
    )
    resp = _sample_response(
        retrieved_hits=[{"chunk_id": "c1", "document_id": "doc_travel"}],
        reranked_items=[{"chunk_id": "c1", "document_id": "doc_travel"}],
        final_output={
            "answer": "标准为 500 元[1]。",
            "sufficiency": "SUFFICIENT",
            "citations": [
                {"index": 1, "chunk_id": "fake", "document_id": "doc_travel"},
                {"index": 1, "chunk_id": "c1", "document_id": "doc_travel"},
            ],
        },
    )
    scores = evaluate_deterministic(case, resp, top_k=5)
    assert scores["citation_grounding"] == 0.0


def test_abstention_accuracy_rejects_fabricated_citations():
    case = RagCaseSpec(query="不存在的政策", expected_answerable=False, expected_evidence=[])
    resp_with_fake_cit = _sample_response(
        retrieved_hits=[],
        reranked_items=[],
        final_output={
            "answer": "未找到",
            "sufficiency": "INSUFFICIENT",
            "citations": [{"index": 1, "chunk_id": "fake", "document_id": "doc_fake"}],
        },
    )
    scores = evaluate_deterministic(case, resp_with_fake_cit, top_k=5)
    assert scores["abstention_accuracy"] == 0.0


def test_athena_rag_client_session_token_cookie_reuse():
    seen_cookies: list[str] = []

    class StubHandler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            _ = self.rfile.read(length)
            seen_cookies.append(self.headers.get("Cookie") or "")
            payload = json.dumps(
                {
                    "run_id": "ragrun_tok",
                    "trace_id": "e" * 32,
                    "graph_version_id": "gver_rag_corrective_default_v1",
                    "status": "completed",
                    "corpus_fingerprint": "fp_tok",
                    "final_output": {"answer": "ok"},
                    "rag_trace": {},
                }
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, format: str, *args: object) -> None:
            return

    server = HTTPServer(("127.0.0.1", 0), StubHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    client = AthenaRagClient(
        base_url=f"http://127.0.0.1:{port}",
        session_token="sess_direct_123",
    )
    try:
        variant = VariantConfig(name="v1", graph_slug="rag_corrective_default")
        c1 = client._get_cookie_client()
        c2 = client._get_cookie_client()
        assert c1 is c2
        resp = client.execute_rag(query="测试", variant=variant, trace_id="e" * 32)
        assert resp.run_id == "ragrun_tok"
        assert seen_cookies == ["athena_session=sess_direct_123"]
    finally:
        client.close()
        server.shutdown()
        server.server_close()


def test_athena_rag_client_cookie_auth_retry_and_structured_api_error():
    state = {"exec_calls": 0, "mode": "retry_then_ok"}

    class StubHandler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            _ = self.rfile.read(length)
            if self.path == "/api/v1/auth/login":
                payload = json.dumps({"ok": True}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Set-Cookie", "athena_session=sess_cookie_1; Path=/")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            if self.path == "/api/v1/admin/graphs/rag/execute":
                state["exec_calls"] += 1
                cookie = self.headers.get("Cookie") or ""
                if "athena_session=sess_cookie_1" not in cookie:
                    self.send_response(401)
                    self.end_headers()
                    return
                if state["mode"] == "retry_then_ok" and state["exec_calls"] == 1:
                    payload = json.dumps({"code": "rag_execution_busy"}).encode("utf-8")
                    self.send_response(429)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                    return
                if state["mode"] == "fail":
                    payload = json.dumps({"code": "rag_graph_not_found"}).encode("utf-8")
                    self.send_response(404)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                    return
                payload = json.dumps(
                    {
                        "run_id": "ragrun_cookie",
                        "trace_id": "c" * 32,
                        "graph_version_id": "gver_rag_corrective_default_v1",
                        "status": "completed",
                        "corpus_fingerprint": "fp_cookie",
                        "final_output": {
                            "answer": "答案[1]",
                            "sufficiency": "SUFFICIENT",
                            "citations": [{"index": 1, "chunk_id": "c1", "document_id": "d1"}],
                        },
                        "rag_trace": {
                            "rounds": 1,
                            "raw_candidates": [{"round": 1, "query_results": [{"query": "q", "hits": [{"chunk_id": "c1", "document_id": "d1"}]}]}],
                            "reranked_evidence": {"items": [{"chunk_id": "c1", "document_id": "d1"}]},
                        },
                    }
                ).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            self.send_response(404)
            self.end_headers()

        def log_message(self, format: str, *args: object) -> None:
            return

    class FakeItem:
        id = "case_001"
        input = {"query": "年假", "knowledge_base_ids": ["kb_1"]}
        expected_output = {
            "expected_answerable": True,
            "expected_evidence": [{"document_id": "d1"}],
        }
        metadata = {"pinned_corpus_fingerprint": "fp_old", "tags": ["hr"]}

    server = HTTPServer(("127.0.0.1", 0), StubHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    client = AthenaRagClient(
        base_url=f"http://127.0.0.1:{port}",
        email="admin@example.com",
        password="secret",
    )
    try:
        case = parse_dataset_item(FakeItem())
        assert case.case_id == "case_001"
        assert case.knowledge_base_ids == ["kb_1"]
        trace_id, bundle = evaluate_single_case(
            client,
            case,
            VariantConfig(name="v1", graph_slug="rag_corrective_default"),
            top_k=5,
            skip_ragas=True,
            faithfulness_threshold=0.75,
        )
        assert state["exec_calls"] == 2
        assert trace_id == "c" * 32
        assert bundle.corpus_drifted is True
        assert bundle.failure_stage == "PASS"

        state["mode"] = "fail"
        try:
            client.execute_rag(
                query="不存在",
                variant=VariantConfig(name="v1", graph_slug="rag_corrective_default"),
                trace_id="d" * 32,
            )
            raise AssertionError("expected AthenaApiError")
        except AthenaApiError as exc:
            assert exc.status_code == 404
            assert exc.code == "rag_graph_not_found"
            assert exc.trace_id == "d" * 32
    finally:
        client.close()
        server.shutdown()
        server.server_close()


def test_ragas_model_config_separation_and_validation():
    default_cfg = load_ragas_model_config({})
    assert default_cfg.llm_base_url == "http://127.0.0.1:3425/v1"
    assert default_cfg.llm_api_key == "magpie"
    assert default_cfg.llm_model == "opencode-go/deepseek-v4.1-flash"
    assert default_cfg.embedding_base_url == "http://127.0.0.1:11435/v1"
    assert default_cfg.embedding_api_key == ""
    assert default_cfg.embedding_model == "bge-m3"

    cfg = load_ragas_model_config(
        {
            "RAGAS_LLM_BASE_URL": "http://127.0.0.1:4000/v1",
            "RAGAS_LLM_API_KEY": "llm-key",
            "RAGAS_LLM_MODEL": "deepseek-chat",
            "RAGAS_EMBEDDING_BASE_URL": "http://127.0.0.1:11434/v1",
            "RAGAS_EMBEDDING_API_KEY": "emb-key",
            "RAGAS_EMBEDDING_MODEL": "bge-large",
        }
    )
    assert cfg.llm_base_url == "http://127.0.0.1:4000/v1"
    assert cfg.llm_api_key == "llm-key"
    assert cfg.llm_model == "deepseek-chat"
    assert cfg.embedding_base_url == "http://127.0.0.1:11434/v1"
    assert cfg.embedding_api_key == "emb-key"
    assert cfg.embedding_model == "bge-large"

    cfg_override_llm_only = load_ragas_model_config(
        {
            "RAGAS_LLM_BASE_URL": "http://127.0.0.1:4000/v1",
            "RAGAS_LLM_API_KEY": "",
        }
    )
    assert cfg_override_llm_only.llm_base_url == "http://127.0.0.1:4000/v1"
    assert cfg_override_llm_only.llm_api_key == ""
    assert cfg_override_llm_only.embedding_base_url == DEFAULT_RAGAS_EMBEDDING_BASE_URL
    assert cfg_override_llm_only.embedding_api_key == ""
