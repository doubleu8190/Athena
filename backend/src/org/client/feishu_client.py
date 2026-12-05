"""飞书开放平台 OAuth 与通讯录异步客户端（对应 FeishuClient.java）。"""

from __future__ import annotations

from typing import Any
from urllib.parse import urlencode

import httpx
from config.athena_properties import AthenaProperties
from config.http_client_config import HttpClientConfig
from web.domain_exception import DomainException


class FeishuClient:
    """封装飞书 SSO 授权链接构造、Token 换取及通讯录部门/用户拉取。"""

    def __init__(self, properties: AthenaProperties) -> None:
        self._cfg = properties.feishu

    @property
    def is_enabled(self) -> bool:
        return self._cfg.enabled and bool(self._cfg.app_id and self._cfg.app_secret)

    def build_authorize_url(self, state: str) -> str:
        if not self.is_enabled or not self._cfg.redirect_uri:
            raise DomainException(503, "feishu_disabled")
        base = self._cfg.base_url.rstrip("/")
        query = urlencode(
            {
                "app_id": self._cfg.app_id,
                "redirect_uri": self._cfg.redirect_uri,
                "response_type": "code",
                "state": state,
            }
        )
        return f"{base}/open-apis/authen/v1/authorize?{query}"

    async def get_tenant_access_token(self) -> str:
        if not self.is_enabled:
            raise DomainException(503, "feishu_disabled")
        url = f"{self._cfg.base_url.rstrip('/')}/open-apis/auth/v3/tenant_access_token/internal"
        try:
            async with HttpClientConfig.create_async_client(timeout_seconds=15.0) as client:
                resp = await client.post(
                    url,
                    json={"app_id": self._cfg.app_id, "app_secret": self._cfg.app_secret},
                )
        except (TimeoutError, httpx.HTTPError) as exc:
            raise DomainException(502, "feishu_upstream_error") from exc
        if resp.status_code != 200:
            raise DomainException(502, "feishu_upstream_error")
        data: dict[str, Any] = resp.json()
        if data.get("code", 0) != 0:
            raise DomainException(502, "feishu_upstream_error")
        token = data.get("tenant_access_token")
        if not isinstance(token, str) or not token:
            raise DomainException(502, "feishu_upstream_error")
        return token

    async def exchange_code_for_user(self, code: str) -> dict[str, Any]:
        tenant_token = await self.get_tenant_access_token()
        url = f"{self._cfg.base_url.rstrip('/')}/open-apis/authen/v1/oidc/access_token"
        try:
            async with HttpClientConfig.create_async_client(timeout_seconds=15.0) as client:
                resp = await client.post(
                    url,
                    headers={"Authorization": f"Bearer {tenant_token}"},
                    json={"grant_type": "authorization_code", "code": code},
                )
                if resp.status_code != 200:
                    raise DomainException(502, "feishu_auth_failed")
                body: dict[str, Any] = resp.json()
                user_token = (body.get("data") or {}).get("access_token")
                if not user_token:
                    raise DomainException(502, "feishu_auth_failed")
                info_url = f"{self._cfg.base_url.rstrip('/')}/open-apis/authen/v1/user_info"
                info_resp = await client.get(
                    info_url, headers={"Authorization": f"Bearer {user_token}"}
                )
                if info_resp.status_code != 200:
                    raise DomainException(502, "feishu_auth_failed")
                return dict(info_resp.json().get("data") or {})
        except DomainException:
            raise
        except (TimeoutError, httpx.HTTPError) as exc:
            raise DomainException(502, "feishu_auth_failed") from exc

    async def list_departments(self, tenant_token: str) -> list[dict[str, Any]]:
        """分页拉取飞书通讯录子部门列表。"""
        base = self._cfg.base_url.rstrip("/")
        items: list[dict[str, Any]] = []
        page_token: str | None = None
        try:
            async with HttpClientConfig.create_async_client(timeout_seconds=15.0) as client:
                while True:
                    params: dict[str, Any] = {
                        "department_id_type": "open_department_id",
                        "fetch_child": "true",
                        "page_size": 50,
                    }
                    if page_token:
                        params["page_token"] = page_token
                    resp = await client.get(
                        f"{base}/open-apis/contact/v3/departments/0/children",
                        headers={"Authorization": f"Bearer {tenant_token}"},
                        params=params,
                    )
                    if resp.status_code != 200:
                        raise DomainException(502, "feishu_sync_failed")
                    body: dict[str, Any] = resp.json()
                    if body.get("code", 0) != 0:
                        raise DomainException(502, "feishu_sync_failed")
                    data = body.get("data") or {}
                    raw_items = data.get("items") or []
                    items.extend(dict(item) for item in raw_items if isinstance(item, dict))
                    if not data.get("has_more") or not data.get("page_token"):
                        break
                    page_token = str(data["page_token"])
        except DomainException:
            raise
        except (TimeoutError, httpx.HTTPError) as exc:
            raise DomainException(502, "feishu_sync_failed") from exc
        return items
