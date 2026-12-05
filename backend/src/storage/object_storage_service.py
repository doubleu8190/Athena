"""统一单私有桶对象存储服务（对应 com.athena.storage.ObjectStorageService）。"""

from __future__ import annotations

import asyncio
import io
import logging
from dataclasses import dataclass
from datetime import datetime
from typing import Any

from minio import Minio
from minio.error import S3Error

from config.athena_properties import AthenaProperties
from web.domain_exception import DomainException

logger = logging.getLogger(__name__)


@dataclass(frozen=True, slots=True)
class StoredObjectInfo:
    object_key: str
    size_bytes: int
    last_modified: datetime | None


class ObjectStorageService:
    """基于 MinIO SDK 封装的单私有桶前缀隔离对象存储（支持异步调用）。"""

    ALLOWED_PREFIXES = frozenset(
        {
            "session-files/",
            "session-files-extracted/",
            "session-artifacts/",
            "knowledge/",
            "skills/",
            "skill-logs/",
        }
    )

    def __init__(self, properties: AthenaProperties) -> None:
        cfg = properties.storage
        self._bucket = cfg.bucket.strip()
        self._client: Minio | None = None
        if cfg.endpoint.strip() and cfg.access_key.strip() and cfg.secret_key.strip() and self._bucket:
            self._client = Minio(
                cfg.endpoint.strip(),
                access_key=cfg.access_key.strip(),
                secret_key=cfg.secret_key.strip(),
                secure=cfg.secure,
            )

    @property
    def is_configured(self) -> bool:
        return self._client is not None

    def _require_client(self) -> Minio:
        if self._client is None:
            raise DomainException(503, "file_storage_unavailable")
        return self._client

    def _validate_key(self, object_key: str) -> str:
        key = (object_key or "").strip().lstrip("/")
        if not key or ".." in key or not any(key.startswith(p) for p in self.ALLOWED_PREFIXES):
            raise DomainException(422, "storage_key_invalid")
        return key

    async def put_bytes(
        self,
        object_key: str,
        content: bytes,
        content_type: str = "application/octet-stream",
    ) -> None:
        client = self._require_client()
        key = self._validate_key(object_key)

        def _put() -> None:
            client.put_object(
                self._bucket,
                key,
                io.BytesIO(content),
                length=len(content),
                content_type=content_type,
            )

        try:
            await asyncio.to_thread(_put)
        except Exception as exc:
            logger.warning("storage_put_failed key=%s err=%s", key, type(exc).__name__)
            raise DomainException(503, "file_storage_unavailable") from exc

    async def get_bytes(self, object_key: str, *, max_bytes: int | None = None) -> bytes:
        client = self._require_client()
        key = self._validate_key(object_key)

        def _get() -> bytes:
            resp = client.get_object(self._bucket, key)
            try:
                if max_bytes is None:
                    return resp.read()
                data = resp.read(max_bytes + 1)
                if len(data) > max_bytes:
                    raise DomainException(422, "file_too_large")
                return data
            finally:
                resp.close()
                resp.release_conn()

        try:
            return await asyncio.to_thread(_get)
        except DomainException:
            raise
        except S3Error as exc:
            if exc.code in {"NoSuchKey", "NoSuchObject"}:
                raise DomainException(404, "file_not_found") from exc
            raise DomainException(503, "file_storage_unavailable") from exc
        except Exception as exc:
            raise DomainException(503, "file_storage_unavailable") from exc

    async def delete_object(self, object_key: str) -> None:
        client = self._require_client()
        key = self._validate_key(object_key)

        def _delete() -> None:
            client.remove_object(self._bucket, key)

        try:
            await asyncio.to_thread(_delete)
        except S3Error as exc:
            if exc.code in {"NoSuchKey", "NoSuchObject"}:
                return
            raise DomainException(503, "file_storage_unavailable") from exc
        except Exception as exc:
            raise DomainException(503, "file_storage_unavailable") from exc

    async def list_prefix(self, prefix: str) -> list[StoredObjectInfo]:
        client = self._require_client()
        if not any(prefix.startswith(p) for p in self.ALLOWED_PREFIXES):
            raise DomainException(422, "storage_key_invalid")

        def _list() -> list[StoredObjectInfo]:
            items: list[StoredObjectInfo] = []
            for obj in client.list_objects(self._bucket, prefix=prefix, recursive=True):
                items.append(
                    StoredObjectInfo(
                        object_key=obj.object_name,
                        size_bytes=int(obj.size or 0),
                        last_modified=obj.last_modified,
                    )
                )
            return items

        try:
            return await asyncio.to_thread(_list)
        except Exception as exc:
            raise DomainException(503, "file_storage_unavailable") from exc

    async def bucket_ready(self) -> bool:
        if self._client is None:
            return False
        client: Any = self._client
        try:
            return bool(await asyncio.to_thread(client.bucket_exists, self._bucket))
        except Exception:
            return False
