"""个人工作偏好与显式记忆管理模块（对应 com.athena.preference.*）。"""

from preference.controller.preference_controller import build_preference_router
from preference.entity.user_memory_entity import UserMemoryEntity
from preference.entity.user_work_profile_entity import UserWorkProfileEntity
from preference.mapper.user_memory_mapper import UserMemoryMapper
from preference.mapper.user_work_profile_mapper import UserWorkProfileMapper
from preference.model.user_memory_source import UserMemorySource
from preference.service.preference_service import PreferenceService

__all__ = [
    "PreferenceService",
    "UserMemoryEntity",
    "UserMemoryMapper",
    "UserMemorySource",
    "UserWorkProfileEntity",
    "UserWorkProfileMapper",
    "build_preference_router",
]
