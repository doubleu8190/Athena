"""个人工作偏好与显式记忆管理模块（对应 com.athena.preference.*）。"""

from preference.controller.preference_controller import build_preference_router
from preference.entity.user_memory_entity import UserMemoryEntity
from preference.entity.user_work_profile_entity import UserWorkProfileEntity
from preference.model.user_memory_source import UserMemorySource
from preference.repository.user_memory_repository import UserMemoryRepository
from preference.repository.user_work_profile_repository import UserWorkProfileRepository
from preference.service.preference_service import PreferenceService

__all__ = [
    "PreferenceService",
    "UserMemoryEntity",
    "UserMemoryRepository",
    "UserMemorySource",
    "UserWorkProfileEntity",
    "UserWorkProfileRepository",
    "build_preference_router",
]
