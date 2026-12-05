"""远程 /rerank 异步客户端（对应 RemoteRerankClient.java）。"""

from __future__ import annotations

import asyncio
import json
import math
import time
from dataclasses import dataclass

import httpx2

from config.athena_properties import AthenaProperties, RerankProperties


@dataclass(frozen=True, slots=True)
class RerankItem:
    index: int
    relevance_score: float


class RerankError(RuntimeError):
    def __init__(self, code: str, *, retryable: bool = False) -> None:
        self.code = code
        self.retryable = retryable
        super().__init__(code)


class RemoteRerankClient:
    """支持总超时预算、有限短退避重试与禁止重定向的标准 /rerank 客户端。"""

    DEFAULT_CANDIDATE_LIMIT = 32
    MAX_CANDIDATE_LIMIT = 80
    MAX_RETRIES_CAP = 3

    def __init__(
        self,
        properties: AthenaProperties | RerankProperties | None = None,
        *,
        transport: httpx2.AsyncBaseTransport | None = None,
    ) -> None:
        if isinstance(properties, AthenaProperties):
            self._cfg = properties.rerank
        elif isinstance(properties, RerankProperties):
            self._cfg = properties
        else:
            self._cfg = RerankProperties()
        self._transport = transport

    @property
    def is_configured(self) -> bool:
        return bool(self._cfg.base_url.strip())

    @property
    def candidate_limit(self) -> int:
        val = self._cfg.candidate_limit
        return self.DEFAULT_CANDIDATE_LIMIT if val < 1 else min(val, self.MAX_CANDIDATE_LIMIT)

    @property
    def min_score(self) -> float | None:
        return self._cfg.min_score

    async def rerank(self, query: str, documents: list[str], top_n: int) -> list[RerankItem]:
        if not documents:
            return []
        if not self.is_configured:
            raise RerankError("rerank_base_url_missing", retryable=False)
        base = self._cfg.base_url.strip().rstrip("/")
        endpoint = base if base.lower().endswith("/rerank") else f"{base}/rerank"
        headers = {"Content-Type": "application/json"}
        if self._cfg.api_key.strip():
            headers["Authorization"] = f"Bearer {self._cfg.api_key.strip()}"
        body: dict[str, object] = {
            "query": query or "",
            "documents": documents,
            "top_n": max(1, min(top_n, len(documents))),
            "return_documents": False,
        }
        if self._cfg.model.strip():
            body["model"] = self._cfg.model.strip()

        timeout_sec = max(0.1, min(300.0, self._cfg.timeout_seconds))
        deadline = time.monotonic() + timeout_sec
        max_attempts = 1 + max(0, min(self.MAX_RETRIES_CAP, self._cfg.max_retries))
        last_err: RerankError | None = None

        async with httpx2.AsyncClient(follow_redirects=False, transport=self._transport) as client:
            for attempt in range(max_attempts):
                remaining = deadline - time.monotonic()
                if remaining < 0.05:
                    raise last_err or RerankError("rerank_upstream_unavailable", retryable=True)
                try:
                    resp = await client.post(
                        endpoint,
                        headers=headers,
                        json=body,
                        timeout=httpx2.Timeout(remaining, connect=min(5.0, remaining)),
                    )
                    if resp.status_code == 429 or resp.status_code >= 500:
                        raise RerankError("rerank_upstream_error", retryable=True)
                    if resp.status_code < 200 or resp.status_code >= 300:
                        raise RerankError("rerank_upstream_rejected", retryable=False)
                    return self._parse_response(resp.content, len(documents))
                except RerankError as err:
                    if not err.retryable or attempt + 1 >= max_attempts:
                        raise
                    last_err = err
                    await asyncio.sleep(0.2)
                except httpx2.HTTPError:
                    err = RerankError("rerank_upstream_unavailable", retryable=True)
                    if attempt + 1 >= max_attempts:
                        raise err from None
                    last_err = err
                    await asyncio.sleep(0.2)
        raise last_err or RerankError("rerank_upstream_unavailable", retryable=True)

    @staticmethod
    def _parse_response(raw_body: bytes, doc_count: int) -> list[RerankItem]:
        try:
            payload = json.loads(raw_body.decode("utf-8"))
        except Exception as exc:
            raise RerankError("rerank_response_invalid_json", retryable=False) from exc
        if isinstance(payload, dict) and isinstance(payload.get("results"), list):
            items_raw = payload["results"]
        elif isinstance(payload, list):
            items_raw = payload
        else:
            raise RerankError("rerank_response_invalid", retryable=False)
        seen: set[int] = set()
        items: list[RerankItem] = []
        for raw in items_raw:
            if not isinstance(raw, dict):
                raise RerankError("rerank_item_invalid", retryable=False)
            idx = raw.get("index")
            if not isinstance(idx, int) or isinstance(idx, bool) or idx < 0 or idx >= doc_count or idx in seen:
                raise RerankError("rerank_index_invalid", retryable=False)
            seen.add(idx)
            raw_score = raw.get("relevance_score", raw.get("score"))
            if not isinstance(raw_score, (int, float)) or isinstance(raw_score, bool):
                raise RerankError("rerank_score_invalid", retryable=False)
            score = float(raw_score)
            if not math.isfinite(score):
                raise RerankError("rerank_score_invalid", retryable=False)
            items.append(RerankItem(index=idx, relevance_score=score))
        items.sort(key=lambda item: (-item.relevance_score, item.index))
        return items
