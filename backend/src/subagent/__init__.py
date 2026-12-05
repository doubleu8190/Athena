"""子智能体配置管理模块（对应 com.athena.subagent.*）。"""

from subagent.api.subagent_api import build_subagent_router
from subagent.entity.subagent_entity import SubagentEntity
from subagent.repository.subagent_repository import SubagentRepository
from subagent.service.subagent_service import SubagentService

__all__ = ["SubagentEntity", "SubagentRepository", "SubagentService", "build_subagent_router"]
