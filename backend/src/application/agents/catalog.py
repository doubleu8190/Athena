"""Custom Agent、Skill 和 Run 能力目录的严格版本化应用模型。"""

from __future__ import annotations

from typing import Annotated, Literal

from pydantic import Field, StrictStr, field_validator, model_validator

from .contracts import MAX_ID_CHARS, StrictAgentModel


def _required_text(value: str, *, name: str) -> str:
    """规范化受限目录字段并拒绝空值。"""
    normalized = value.strip()
    if not normalized:
        raise ValueError(f"{name}_required")
    return normalized


class AgentDefinitionConfig(StrictAgentModel):
    """可复用的精简 Custom Agent 配置；工具白名单和业务 Schema 不属于首版。"""

    name: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    description: Annotated[StrictStr, Field(min_length=1, max_length=2000)]
    instructions: Annotated[StrictStr, Field(min_length=1, max_length=20_000)]
    required_skills: Annotated[tuple[StrictStr, ...], Field(max_length=64)] = ()
    model: Annotated[StrictStr | None, Field(max_length=MAX_ID_CHARS)] = None

    @field_validator("name", "description", "instructions", "model")
    @classmethod
    def normalize_text(cls, value: str | None, info) -> str | None:
        """去除角色文本外围空白，省略模型时保持 None。"""
        if value is None:
            return None
        return _required_text(value, name=f"agent_{info.field_name}")

    @field_validator("required_skills", mode="before")
    @classmethod
    def normalize_required_skills(cls, values: object) -> tuple[str, ...]:
        """验证 JSON 列表边界并规范化必需 Skill 标识。"""
        if not isinstance(values, (list, tuple)) or any(
            not isinstance(value, str) for value in values
        ):
            raise ValueError("agent_required_skills_invalid")
        result = tuple(_required_text(value, name="required_skill") for value in values)
        if len(set(result)) != len(result):
            raise ValueError("agent_required_skills_duplicate")
        return result


class AgentDefinitionRevision(StrictAgentModel):
    """带内容摘要的不可变 Agent 定义版本。"""

    definition: AgentDefinitionConfig
    revision: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    content_sha256: Annotated[StrictStr, Field(pattern=r"^[0-9a-f]{64}$")]

    @field_validator("revision")
    @classmethod
    def normalize_revision(cls, value: str) -> str:
        """规范化不可变 Agent 定义版本号。"""
        return _required_text(value, name="agent_revision")


class SkillDefinitionConfig(StrictAgentModel):
    """Skill 的版本化正文和资源清单。"""

    name: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    description: Annotated[StrictStr, Field(min_length=1, max_length=2000)]
    instructions: Annotated[StrictStr, Field(min_length=1, max_length=40_000)]
    resource_refs: Annotated[tuple[StrictStr, ...], Field(max_length=128)] = ()
    tool_dependencies: Annotated[tuple[StrictStr, ...], Field(max_length=128)] = ()

    @field_validator("name", "description", "instructions")
    @classmethod
    def normalize_text(cls, value: str, info) -> str:
        """规范化 Skill 标识与说明。"""
        return _required_text(value, name=f"skill_{info.field_name}")

    @field_validator("resource_refs", "tool_dependencies", mode="before")
    @classmethod
    def normalize_refs(cls, values: object, info) -> tuple[str, ...]:
        """验证 JSON 列表形状并拒绝空或重复资源依赖。"""
        if not isinstance(values, (list, tuple)) or any(
            not isinstance(value, str) for value in values
        ):
            raise ValueError(f"skill_{info.field_name}_invalid")
        result = tuple(_required_text(value, name=info.field_name) for value in values)
        if len(set(result)) != len(result):
            raise ValueError(f"skill_{info.field_name}_duplicate")
        return result


class SkillDefinitionRevision(StrictAgentModel):
    """带内容摘要的不可变 Skill 定义版本。"""

    definition: SkillDefinitionConfig
    revision: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    content_sha256: Annotated[StrictStr, Field(pattern=r"^[0-9a-f]{64}$")]

    @field_validator("revision")
    @classmethod
    def normalize_revision(cls, value: str) -> str:
        """规范化不可变 Skill 定义版本号。"""
        return _required_text(value, name="skill_revision")


class CatalogVersionRef(StrictAgentModel):
    """Run 能力快照中一个不可变目录引用。"""

    catalog: Literal["agent", "skill", "tool"]
    name: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    revision: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    content_sha256: Annotated[StrictStr, Field(pattern=r"^[0-9a-f]{64}$")]

    @field_validator("catalog", "name", "revision")
    @classmethod
    def normalize_identity(cls, value: str, info) -> str:
        """规范化目录类型、名称与版本。"""
        return _required_text(value, name=f"catalog_{info.field_name}")


class RunCatalogSnapshot(StrictAgentModel):
    """不可变 Run 能力目录快照，不承载授权或秘密。"""

    run_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    snapshot_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    revisions: Annotated[tuple[CatalogVersionRef, ...], Field(max_length=512)]

    @field_validator("run_id", "snapshot_id")
    @classmethod
    def normalize_identity(cls, value: str, info) -> str:
        """规范化快照的 Run 与身份字段。"""
        return _required_text(value, name=f"run_snapshot_{info.field_name}")

    @model_validator(mode="after")
    def validate_revisions(self) -> RunCatalogSnapshot:
        """基于规范化后的目录引用拒绝重复的 catalog/name 键。"""
        identities = tuple((value.catalog, value.name) for value in self.revisions)
        if len(set(identities)) != len(identities):
            raise ValueError("run_catalog_revisions_duplicate")
        return self


__all__ = [
    "AgentDefinitionConfig",
    "AgentDefinitionRevision",
    "CatalogVersionRef",
    "RunCatalogSnapshot",
    "SkillDefinitionConfig",
    "SkillDefinitionRevision",
]
