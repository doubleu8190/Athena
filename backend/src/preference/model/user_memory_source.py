"""用户显式记忆来源枚举（对应 UserMemorySource.java）。"""

from __future__ import annotations

from enum import StrEnum


class UserMemorySource(StrEnum):
    MANUAL = "manual"
    CHAT_EXPLICIT = "chat_explicit"
