from __future__ import annotations

import math
import os
from collections.abc import Mapping
from typing import Any

from .models import RagCaseSpec, RagExecuteResponse, RagasModelConfig

DEFAULT_RAGAS_LLM_BASE_URL = "http://127.0.0.1:3425/v1"
DEFAULT_RAGAS_LLM_API_KEY = "magpie"
DEFAULT_RAGAS_LLM_MODEL = "opencode-go/deepseek-v4.1-flash"
DEFAULT_RAGAS_EMBEDDING_BASE_URL = "http://127.0.0.1:11435/v1"
DEFAULT_RAGAS_EMBEDDING_API_KEY = ""
DEFAULT_RAGAS_EMBEDDING_MODEL = "bge-m3"
EMPTY_API_KEY_FALLBACK = "not-needed"


def load_ragas_model_config(env: Mapping[str, str] | None = None) -> RagasModelConfig:
    source = os.environ if env is None else env
    llm_api_key = (
        source["RAGAS_LLM_API_KEY"].strip()
        if "RAGAS_LLM_API_KEY" in source
        else DEFAULT_RAGAS_LLM_API_KEY
    )
    embedding_api_key = source.get("RAGAS_EMBEDDING_API_KEY", DEFAULT_RAGAS_EMBEDDING_API_KEY).strip()

    return RagasModelConfig(
        llm_base_url=source.get("RAGAS_LLM_BASE_URL", DEFAULT_RAGAS_LLM_BASE_URL).strip()
        or DEFAULT_RAGAS_LLM_BASE_URL,
        llm_api_key=llm_api_key,
        llm_model=source.get("RAGAS_LLM_MODEL", DEFAULT_RAGAS_LLM_MODEL).strip() or DEFAULT_RAGAS_LLM_MODEL,
        embedding_base_url=source.get("RAGAS_EMBEDDING_BASE_URL", DEFAULT_RAGAS_EMBEDDING_BASE_URL).strip()
        or DEFAULT_RAGAS_EMBEDDING_BASE_URL,
        embedding_api_key=embedding_api_key,
        embedding_model=source.get("RAGAS_EMBEDDING_MODEL", DEFAULT_RAGAS_EMBEDDING_MODEL).strip()
        or DEFAULT_RAGAS_EMBEDDING_MODEL,
    )


def build_ragas_models(
    config: RagasModelConfig,
    llm_temperature: float | None = None,
) -> tuple[Any, Any]:
    from langchain_openai import ChatOpenAI, OpenAIEmbeddings
    from ragas.embeddings import LangchainEmbeddingsWrapper
    from ragas.llms import LangchainLLMWrapper

    # openai 客户端拒绝空 api_key，本地无鉴权服务需使用非空占位值。
    llm_kwargs: dict[str, Any] = {
        "base_url": config.llm_base_url,
        "api_key": config.llm_api_key or EMPTY_API_KEY_FALLBACK,
        "model": config.llm_model,
    }
    if llm_temperature is not None:
        llm_kwargs["temperature"] = llm_temperature

    llm = LangchainLLMWrapper(ChatOpenAI(**llm_kwargs))
    embeddings = LangchainEmbeddingsWrapper(
        OpenAIEmbeddings(
            base_url=config.embedding_base_url,
            api_key=config.embedding_api_key or EMPTY_API_KEY_FALLBACK,
            model=config.embedding_model,
        )
    )
    return llm, embeddings


def evaluate_with_ragas(
    case: RagCaseSpec,
    response: RagExecuteResponse,
    config: RagasModelConfig,
) -> dict[str, float]:
    from ragas import SingleTurnSample, evaluate
    from ragas.metrics import (
        AnswerCorrectness,
        ContextPrecision,
        ContextRecall,
        Faithfulness,
    )

    final_output: dict[str, Any] = response.final_output if isinstance(response.final_output, dict) else {}
    reranked = response.rag_trace.get("reranked_evidence") if isinstance(response.rag_trace, dict) else {}
    items = reranked.get("items") if isinstance(reranked, dict) else []
    contexts = [str(i.get("text") or "") for i in (items or []) if isinstance(i, dict) and i.get("text")]

    sample = SingleTurnSample(
        user_input=case.query,
        response=str(final_output.get("answer") or ""),
        retrieved_contexts=contexts,
        reference=case.reference_answer or "",
    )

    llm, embeddings = build_ragas_models(config, llm_temperature=0)

    result = evaluate(
        dataset=[sample],
        metrics=[Faithfulness(), ContextRecall(), ContextPrecision(), AnswerCorrectness()],
        llm=llm,
        embeddings=embeddings,
        show_progress=False,
    )
    row = result.to_pandas().iloc[0].to_dict()

    def _finite_score(key: str) -> float:
        raw = row.get(key)
        if raw is None:
            return float("nan")
        value = float(raw)
        return round(value, 4) if math.isfinite(value) else float("nan")

    return {
        "ragas_faithfulness": _finite_score("faithfulness"),
        "ragas_context_recall": _finite_score("context_recall"),
        "ragas_context_precision": _finite_score("context_precision"),
        "ragas_answer_correctness": _finite_score("answer_correctness"),
    }
