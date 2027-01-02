from __future__ import annotations

import argparse
import math
import os
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

import yaml

from .athena_client import AthenaApiError, AthenaRagClient
from .attribution import classify_failure_stage
from .metrics_det import evaluate_deterministic
from .metrics_ragas import evaluate_with_ragas, load_ragas_model_config
from .models import (
    CaseScoreBundle,
    ExpectedEvidence,
    ExperimentConfig,
    RagCaseSpec,
    RagasModelConfig,
    VariantConfig,
)


def parse_dataset_item(item: Any) -> RagCaseSpec:
    inp = item.input if isinstance(item.input, dict) else {}
    exp = item.expected_output if isinstance(item.expected_output, dict) else {}
    meta = item.metadata if isinstance(item.metadata, dict) else {}
    ev_list = [ExpectedEvidence.model_validate(e) for e in (exp.get("expected_evidence") or [])]
    return RagCaseSpec(
        case_id=str(getattr(item, "id", "")),
        query=str(inp.get("query") or ""),
        knowledge_base_ids=inp.get("knowledge_base_ids"),
        expected_answerable=bool(exp.get("expected_answerable", True)),
        reference_answer=str(exp.get("reference_answer") or ""),
        expected_evidence=ev_list,
        pinned_corpus_fingerprint=meta.get("pinned_corpus_fingerprint"),
        tags=list(meta.get("tags") or []),
    )


def check_corpus_drift(pinned: str | None, actual: str) -> bool:
    return bool(pinned and actual and pinned != actual)


def evaluate_single_case(
    client: AthenaRagClient,
    case: RagCaseSpec,
    variant: VariantConfig,
    top_k: int,
    skip_ragas: bool,
    faithfulness_threshold: float,
    ragas_config: RagasModelConfig | None = None,
) -> tuple[str, CaseScoreBundle]:
    response = client.execute_rag(
        query=case.query,
        variant=variant,
        default_kb_ids=case.knowledge_base_ids,
    )
    det_scores = evaluate_deterministic(case, response, top_k=top_k)
    ragas_scores: dict[str, float] = {}
    if not skip_ragas:
        if ragas_config is None:
            raise ValueError("启用 RAGAS 评判时必须提供 ragas_config")
        ragas_scores = evaluate_with_ragas(
            case=case,
            response=response,
            config=ragas_config,
        )
    failure_stage = classify_failure_stage(det_scores, ragas_scores, response, faithfulness_threshold)
    drifted = check_corpus_drift(case.pinned_corpus_fingerprint, response.corpus_fingerprint)
    return response.trace_id, CaseScoreBundle(
        deterministic=det_scores,
        ragas=ragas_scores,
        failure_stage=failure_stage,
        corpus_drifted=drifted,
    )


MAX_EVAL_CONCURRENCY = 16


def aggregate_means(bundles: list[CaseScoreBundle]) -> dict[str, float]:
    if not bundles:
        return {}
    totals: dict[str, float] = {}
    counts: dict[str, int] = {}
    seen_keys: set[str] = set()
    for b in bundles:
        for k, v in {**b.deterministic, **b.ragas}.items():
            seen_keys.add(k)
            value = float(v)
            if not math.isfinite(value):
                continue
            totals[k] = totals.get(k, 0.0) + value
            counts[k] = counts.get(k, 0) + 1
    result: dict[str, float] = {}
    for k in sorted(seen_keys):
        if counts.get(k, 0) > 0:
            result[k] = round(totals[k] / counts[k], 4)
        else:
            result[k] = float("nan")
    return result


def check_thresholds(means: dict[str, float], cfg: ExperimentConfig) -> list[str]:
    failures: list[str] = []
    t = cfg.thresholds
    checks = [
        ("rerank_recall_at_k", t.min_rerank_recall_at_k),
        ("citation_grounding", t.min_citation_grounding),
        ("abstention_accuracy", t.min_abstention_accuracy),
        ("ragas_faithfulness", t.min_ragas_faithfulness),
    ]
    for metric, minimum in checks:
        if minimum <= 0 or metric not in means:
            continue
        value = means[metric]
        if not math.isfinite(value):
            failures.append(f"{metric}={value} is non-finite")
        elif value < minimum:
            failures.append(f"{metric}={value} < {minimum}")
    return failures


def run_experiment(config_path: Path, skip_ragas: bool, strict_corpus: bool) -> int:
    from langfuse import Langfuse

    raw = yaml.safe_load(config_path.read_text(encoding="utf-8"))
    cfg = ExperimentConfig.model_validate(raw)
    strict = strict_corpus or cfg.strict_corpus_fingerprint

    langfuse = Langfuse()
    dataset = langfuse.get_dataset(cfg.dataset_name)
    cases = [parse_dataset_item(item) for item in dataset.items]
    if not cases:
        print(f"[ERROR] 数据集为空: {cfg.dataset_name}", file=sys.stderr)
        return 1
    ragas_config: RagasModelConfig | None = None
    if not skip_ragas:
        try:
            ragas_config = load_ragas_model_config()
        except ValueError as exc:
            print(f"[ERROR] 启用 RAGAS 评判时配置缺失: {exc}", file=sys.stderr)
            return 1

    client = AthenaRagClient(
        base_url=os.environ.get("ATHENA_BASE_URL", "http://localhost:8000"),
        email=os.environ.get("ATHENA_ADMIN_EMAIL"),
        password=os.environ.get("ATHENA_ADMIN_PASSWORD"),
        bearer_token=os.environ.get("ATHENA_BEARER_TOKEN"),
        session_token=os.environ.get("ATHENA_SESSION_TOKEN"),
        session_cookie_name=os.environ.get("ATHENA_SESSION_COOKIE_NAME", "athena_session"),
    )

    exit_code = 0
    try:
        for variant in cfg.variants:
            run_name = f"{cfg.experiment_name}:{variant.name}"
            bundles: list[CaseScoreBundle] = []
            drifted_count = 0
            workers = max(1, min(cfg.max_concurrency, MAX_EVAL_CONCURRENCY))
            with ThreadPoolExecutor(max_workers=workers) as pool:
                futures = [
                    (
                        case,
                        item,
                        pool.submit(
                            evaluate_single_case,
                            client,
                            case,
                            variant,
                            cfg.top_k,
                            skip_ragas,
                            cfg.thresholds.min_ragas_faithfulness or 0.75,
                            ragas_config,
                        ),
                    )
                    for item, case in zip(dataset.items, cases)
                ]
                for case, item, future in futures:
                    try:
                        trace_id, bundle = future.result()
                    except AthenaApiError as exc:
                        print(
                            f"[ERROR] 用例执行失败 variant={variant.name} case_id={case.case_id}"
                            f" status={exc.status_code} code={exc.code} trace_id={exc.trace_id}",
                            file=sys.stderr,
                        )
                        exit_code = 1
                        continue
                    except Exception as exc:
                        print(
                            f"[ERROR] 用例执行失败 variant={variant.name} case_id={case.case_id}"
                            f" err_type={type(exc).__name__}",
                            file=sys.stderr,
                        )
                        exit_code = 1
                        continue
                    bundles.append(bundle)
                    if bundle.corpus_drifted:
                        drifted_count += 1
                    item.link(
                        langfuse.trace(id=trace_id),
                        run_name,
                        run_metadata={"variant": variant.name, "corpus_drifted": bundle.corpus_drifted},
                    )
                    for name, value in {**bundle.deterministic, **bundle.ragas}.items():
                        if math.isfinite(float(value)):
                            langfuse.score(trace_id=trace_id, name=name, value=value)
                    langfuse.score(trace_id=trace_id, name="failure_stage", value=bundle.failure_stage)

            means = aggregate_means(bundles)
            gate_failures = check_thresholds(means, cfg)
            print(f"## Variant: {variant.name} (cases={len(bundles)}, drifted={drifted_count})")
            for key, val in means.items():
                print(f"- {key}: {val}")
            if drifted_count > 0:
                print(f"[WARNING] 检测到语料漂移用例数: {drifted_count}")
                if strict and exit_code == 0:
                    exit_code = 2
            if gate_failures:
                print(f"[FAIL] 门禁未通过: {', '.join(gate_failures)}")
                exit_code = 1
    finally:
        try:
            langfuse.flush()
        except Exception as exc:
            print(
                f"[WARNING] Langfuse flush 失败: {type(exc).__name__}: {exc}",
                file=sys.stderr,
            )
        client.close()
    return exit_code


def main() -> None:
    parser = argparse.ArgumentParser(description="执行 Athena Corrective RAG 多变体 A/B 实验")
    parser.add_argument("--config", required=True, type=Path)
    parser.add_argument("--skip-ragas", action="store_true")
    parser.add_argument("--strict-corpus", action="store_true")
    args = parser.parse_args()
    sys.exit(run_experiment(args.config, args.skip_ragas, args.strict_corpus))


if __name__ == "__main__":
    main()
