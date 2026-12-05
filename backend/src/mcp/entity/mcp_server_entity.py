"""MCP Server ORM 实体（对应 McpServerEntity.java）。"""

from __future__ import annotations

from datetime import datetime
from typing import Any

from config.database import Base
from sqlalchemy import Boolean, DateTime, Integer, LargeBinary, String
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column, synonym


class McpServerEntity(Base):
    __tablename__ = "mcp_servers"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    transport: Mapped[str] = mapped_column(String(32), nullable=False)
    config_json: Mapped[dict[str, Any]] = mapped_column(JSONB, nullable=False, default=dict)
    secrets_ciphertext: Mapped[bytes | None] = mapped_column(LargeBinary, nullable=True)
    secrets_nonce: Mapped[bytes | None] = mapped_column(LargeBinary, nullable=True)
    key_version: Mapped[int | None] = mapped_column(Integer, nullable=True)
    config_version: Mapped[int] = mapped_column(Integer, nullable=False, default=1)
    enabled: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    visibility_scope: Mapped[str] = mapped_column(String(32), nullable=False, default="company")
    created_by: Mapped[str | None] = mapped_column(String(64), nullable=True)
    owner_department_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    tools_discovered_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    deleted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    secret_ciphertext = synonym("secrets_ciphertext")
    secret_nonce = synonym("secrets_nonce")
    secret_key_version = synonym("key_version")
    owner_id = synonym("created_by")
    deleted_time = synonym("deleted_at")
    extra_metadata = synonym("config_json")

    def _cfg(self) -> dict[str, Any]:
        if self.config_json is None:
            self.config_json = {}
        return self.config_json

    @property
    def endpoint_url(self) -> str | None:
        return self._cfg().get("url") or self._cfg().get("endpoint_url")

    @endpoint_url.setter
    def endpoint_url(self, value: str | None) -> None:
        cfg = dict(self._cfg())
        if value is None:
            cfg.pop("url", None)
            cfg.pop("endpoint_url", None)
        else:
            cfg["url"] = value
        self.config_json = cfg

    @property
    def command(self) -> str | None:
        return self._cfg().get("command")

    @command.setter
    def command(self, value: str | None) -> None:
        cfg = dict(self._cfg())
        if value is None:
            cfg.pop("command", None)
        else:
            cfg["command"] = value
        self.config_json = cfg

    @property
    def args(self) -> list[str]:
        val = self._cfg().get("args")
        return list(val) if isinstance(val, list) else []

    @args.setter
    def args(self, value: list[str] | None) -> None:
        cfg = dict(self._cfg())
        cfg["args"] = list(value or [])
        self.config_json = cfg

    @property
    def description(self) -> str | None:
        return self._cfg().get("description")

    @description.setter
    def description(self, value: str | None) -> None:
        cfg = dict(self._cfg())
        if value is None:
            cfg.pop("description", None)
        else:
            cfg["description"] = value
        self.config_json = cfg
