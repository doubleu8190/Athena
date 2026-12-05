"""远程 OpenAI 兼容 Embedding 客户端（对应 RemoteEmbeddingClient.java）。"""

from __future__ import annotations

import math

from config.athena_properties import AthenaProperties
from config.http_client_config import HttpClientConfig
from web.domain_exception import DomainException


class RemoteEmbeddingClient:
    def __init__(self, properties: AthenaProperties) -> None:
        self._cfg = properties.embedding

    @property
    def is_configured(self) -> bool:
        return bool(self._cfg.base_url.strip())

    @property
    def profile_id(self) -> str:
        return f"remote:{self._cfg.model}:{self._cfg.dimensions}"

    async def embed(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        if not self.is_configured:
            raise DomainException(503, "embedding_base_url_missing")
        url = f"{self._cfg.base_url.rstrip('/')}/embeddings"
        headers = {"Content-Type": "application/json"}
        if self._cfg.api_key.strip():
            headers["Authorization"] = f"Bearer {self._cfg.api_key.strip()}"
        body: dict[str, object] = {
            "model": self._cfg.model,
            "input": texts,
            "encoding_format": "float",
        }
        if self._cfg.send_dimensions:
            body["dimensions"] = self._cfg.dimensions
        async with HttpClientConfig.create_async_client(
            timeout_seconds=self._cfg.timeout_seconds
        ) as client:
            resp = await client.post(url, headers=headers, json=body)
        if resp.status_code < 200 or resp.status_code >= 300:
            raise DomainException(502, "embedding_upstream_error")
        data = resp.json().get("data") or []
        ordered = sorted(data, key=lambda item: int(item.get("index", 0)))
        vectors: list[list[float]] = []
        for item in ordered:
            vec = [float(v) for v in item.get("embedding", [])]
            if len(vec) != self._cfg.dimensions or not all(math.isfinite(v) for v in vec):
                raise DomainException(502, "embedding_response_invalid")
            vectors.append(vec)
        if len(vectors) != len(texts):
            raise DomainException(502, "embedding_response_invalid")
        return vectors
