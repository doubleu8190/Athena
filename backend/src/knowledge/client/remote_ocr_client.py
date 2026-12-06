"""远程独立 OCR 服务客户端（对接 Athena_OCR /v1/ocr/recognize）。"""

from __future__ import annotations

import mimetypes
from collections.abc import Callable

import httpx2
from config.athena_properties import AthenaProperties
from config.http_client_config import HttpClientConfig
from web.domain_exception import DomainException


class RemoteOcrClient:
    """基于同步 httpx2.Client 的远程 OCR 服务客户端，支持图片识别与 PDF 按页分批识别。"""

    def __init__(
        self,
        properties: AthenaProperties,
        *,
        client_factory: Callable[[float], httpx2.Client] | None = None,
    ) -> None:
        self._cfg = properties.ocr
        self._client_factory = client_factory or (
            lambda timeout: HttpClientConfig.create_sync_client(timeout_seconds=timeout)
        )

    @property
    def is_configured(self) -> bool:
        return bool(self._cfg.base_url.strip())

    @property
    def min_text_chars(self) -> int:
        return max(0, self._cfg.min_text_chars)

    def recognize_image(self, filename: str, content: bytes) -> str:
        """调用远程 OCR 服务识别单张图片并返回纯文本。"""
        if not self.is_configured:
            raise DomainException(422, "knowledge_ocr_unavailable")
        payload = self._post_recognize(
            filename=filename,
            content=content,
            data={"skip_text_pages": "false"},
        )
        return str(payload.get("text") or "").strip()

    def recognize_pdf_pages(
        self,
        filename: str,
        content: bytes,
        pages: list[int],
    ) -> dict[int, str]:
        """按 max_pages_per_batch 分批请求远程 OCR 服务识别指定 PDF 页码。"""
        if not pages:
            return {}
        if not self.is_configured:
            raise DomainException(422, "knowledge_ocr_unavailable")

        batch_size = max(1, self._cfg.max_pages_per_batch)
        results: dict[int, str] = {}
        for offset in range(0, len(pages), batch_size):
            batch = pages[offset : offset + batch_size]
            pages_spec = ",".join(str(p) for p in batch)
            payload = self._post_recognize(
                filename=filename,
                content=content,
                data={
                    "pages": pages_spec,
                    "skip_text_pages": "false",
                },
            )
            pages_raw = payload.get("pages")
            if isinstance(pages_raw, list):
                for page_item in pages_raw:
                    if not isinstance(page_item, dict):
                        continue
                    page_no = int(page_item.get("page", 0))
                    if page_no > 0:
                        results[page_no] = str(page_item.get("text") or "").strip()
        return results

    def _post_recognize(
        self,
        *,
        filename: str,
        content: bytes,
        data: dict[str, str],
    ) -> dict[str, object]:
        url = f"{self._cfg.base_url.rstrip('/')}/v1/ocr/recognize"
        headers: dict[str, str] = {}
        if self._cfg.api_key.strip():
            headers["Authorization"] = f"Bearer {self._cfg.api_key.strip()}"

        mime_type = mimetypes.guess_type(filename)[0] or "application/octet-stream"
        try:
            with self._client_factory(self._cfg.timeout_seconds) as client:
                resp = client.post(
                    url,
                    headers=headers,
                    files={"file": (filename, content, mime_type)},
                    data=data,
                )
        except httpx2.HTTPError as exc:
            raise DomainException(502, "knowledge_ocr_upstream_error") from exc

        if resp.status_code < 200 or resp.status_code >= 300:
            raise DomainException(502, "knowledge_ocr_upstream_error")

        try:
            body = resp.json()
        except ValueError as exc:
            raise DomainException(502, "knowledge_ocr_upstream_error") from exc
        if not isinstance(body, dict):
            raise DomainException(502, "knowledge_ocr_upstream_error")
        return body
