"""个人 Skill 管理服务（对应 PersonalSkillService.java）。"""

from __future__ import annotations

from security.model.auth_context import AuthContext
from web.domain_exception import DomainException

from skill.model.skill_models import (
    CreateMarkdownSkillRequest,
    SkillAdminDetailsResponse,
    SkillListResponse,
    SkillMarkdownParseResponse,
    SkillPersonalCreateRequest,
    SkillPersonalToggleRequest,
    SkillPersonalVersionRequest,
)
from skill.service.skill_service import SkillService


class PersonalSkillService:
    def __init__(self, skill_service: SkillService) -> None:
        self._skill_service = skill_service

    async def create_personal_skill(
        self, ctx: AuthContext, req: SkillPersonalCreateRequest
    ) -> SkillAdminDetailsResponse:
        guide = req.resolved_guide()
        if not guide:
            raise DomainException(422, "skill_markdown_empty")
        created = await self._skill_service.create_markdown_skill(
            ctx,
            CreateMarkdownSkillRequest(
                slug=req.slug,
                name=req.name,
                description=req.description,
                guide=guide,
                version_label=req.version_label,
                visibility_scope="personal",
                owner_department_id=None,
                requires_approval=False,
            ),
        )
        entity = await self._skill_service.require_personal_skill(ctx.user.id, created.id)
        return await self._skill_service.get_skill_details_for_owner(entity)

    async def list_personal_skills(self, ctx: AuthContext) -> SkillListResponse:
        return await self._skill_service.list_personal_skills(ctx.user.id)

    def parse_personal_document(
        self, filename: str, raw_bytes: bytes
    ) -> SkillMarkdownParseResponse:
        if not raw_bytes:
            raise DomainException(422, "upload_empty")
        text = raw_bytes.decode("utf-8", errors="replace")
        return self._skill_service.parse_markdown(text)

    async def get_personal_skill(
        self, ctx: AuthContext, skill_id: str
    ) -> SkillAdminDetailsResponse:
        entity = await self._skill_service.require_personal_skill(ctx.user.id, skill_id)
        return await self._skill_service.get_skill_details_for_owner(entity)

    async def update_personal_skill(
        self, ctx: AuthContext, skill_id: str, req: SkillPersonalToggleRequest
    ) -> SkillAdminDetailsResponse:
        entity = await self._skill_service.require_personal_skill(ctx.user.id, skill_id)
        return await self._skill_service.update_personal_entity(
            entity, name=req.name, description=req.description, enabled=req.enabled
        )

    async def delete_personal_skill(self, ctx: AuthContext, skill_id: str) -> None:
        await self._skill_service.require_personal_skill(ctx.user.id, skill_id)
        await self._skill_service.delete_skill(ctx, skill_id)

    async def add_personal_version(
        self, ctx: AuthContext, skill_id: str, req: SkillPersonalVersionRequest
    ) -> SkillAdminDetailsResponse:
        guide = req.resolved_guide()
        if not guide:
            raise DomainException(422, "skill_markdown_empty")
        entity = await self._skill_service.require_personal_skill(ctx.user.id, skill_id)
        return await self._skill_service.add_personal_version_entity(
            ctx.user.id,
            entity,
            guide,
            req.version_label,
            req.activate,
            name=req.name,
            description=req.description,
        )
