"""企业与共享 Skill 管理服务（对应 SkillService.java）。"""

from __future__ import annotations

import inspect
import json
import platform
import re
import time
from typing import Any, Literal, cast

from access.model.access_models import ResourceAccessTarget
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_service import AccessPolicyService
from config.time_config import TimeConfig
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.hashes import Hashes
from common.ids import Ids
from skill.entity.skill_entity import SkillEntity
from skill.entity.skill_version_entity import SkillVersionEntity
from skill.model.skill_models import (
    AdminSkillMarkdownVersionRequest,
    CreateMarkdownSkillRequest,
    SkillAdminDetailsResponse,
    SkillConfigurationRequest,
    SkillExecutionResponse,
    SkillListResponse,
    SkillMarkdownParseResponse,
    SkillResponse,
    SkillVersionListResponse,
    SkillVersionResponse,
)
from skill.repository.skill_execution_repository import SkillExecutionRepository
from skill.repository.skill_repository import SkillRepository
from skill.repository.skill_version_repository import SkillVersionRepository
from skill.runtime.markdown_skill_parser import MarkdownSkillParser
from skill.runtime.skill_package_service import SkillPackageService


class SkillService:
    _IDEMPOTENCY_TTL_SECONDS = 600.0
    _IDEMPOTENCY_MAX_ENTRIES = 1024

    def __init__(
        self,
        skill_repository: SkillRepository,
        version_repository: SkillVersionRepository,
        access_policy: AccessPolicyService,
        execution_repository: SkillExecutionRepository | None = None,
        storage: ObjectStorageService | None = None,
    ) -> None:
        self._skill_repository = skill_repository
        self._version_repository = version_repository
        self._access_policy = access_policy
        self._execution_repository = execution_repository
        self._storage = storage
        # 记录 (user_id, operation, idempotency_key) -> (request_fingerprint, skill_id)
        # 仅进程内有效、重启失效；带 TTL 与容量上限，不能替代持久化幂等
        self._idempotency_store: dict[tuple[str, str, str], tuple[str, str, float]] = {}

    async def create_markdown_skill(
        self, ctx: AuthContext, req: CreateMarkdownSkillRequest
    ) -> SkillResponse:
        scope = self._parse_scope(req.resolved_scope())
        if scope is not VisibilityScope.PERSONAL:
            await self._access_policy.require_manage_scope(
                ctx.user.id, scope, req.owner_department_id
            )
        guide = req.resolved_guide()
        if not guide:
            raise DomainException(422, "skill_markdown_empty")
        MarkdownSkillParser.parse(guide)
        now = TimeConfig.utc_now()
        skill_id = Ids.new_id("sk")
        ver_id = Ids.new_id("skv")
        slug = (req.slug or self._derive_slug(req.name, skill_id)).strip()
        skill = SkillEntity(
            id=skill_id,
            slug=slug,
            visibility_scope=scope.value,
            owner_id=ctx.user.id,
            owner_department_id=req.owner_department_id,
            active_version_id=ver_id,
            requires_approval=req.requires_approval,
            enabled=req.enabled,
            created_at=now,
            updated_at=now,
        )
        guide_sha = Hashes.sha256_hex(guide.encode("utf-8"))
        version = SkillVersionEntity(
            id=ver_id,
            skill_id=skill_id,
            version_label=req.resolved_label(),
            guide_markdown=guide,
            # 与 Athena_Java 对齐：name/description 存放在 SkillVersionEntity.manifest JSONB 中
            manifest={
                "name": req.name.strip(),
                "description": req.description.strip(),
                "files": [{"path": "SKILL.md", "text": True}],
                "scripts": [],
            },
            package_sha256=guide_sha,
            dependency_requirements={},
            dependency_check={},
            idempotency_key=ver_id,
            request_fingerprint=guide_sha,
            request_operation="personal_create",
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._persist_skill_with_initial_version(skill, version)
        return self._to_response(skill, version)

    async def create_admin_markdown_skill(
        self,
        ctx: AuthContext,
        req: CreateMarkdownSkillRequest,
        *,
        idempotency_key: str | None = None,
    ) -> SkillAdminDetailsResponse:
        self._require_admin(ctx)
        norm_key = self._normalize_idempotency_key(idempotency_key)
        guide = req.resolved_guide()
        fingerprint = self._compute_fingerprint(
            {
                "op": "create_admin_markdown",
                "name": req.name.strip(),
                "description": req.description.strip(),
                "slug": (req.slug or "").strip(),
                "guide": guide,
                "label": req.resolved_label(),
                "scope": req.resolved_scope(),
                "owner_department_id": req.owner_department_id,
                "requires_approval": req.requires_approval,
                "enabled": req.enabled,
            }
        )
        existing_skill_id = self._check_idempotency(
            ctx.user.id, "create_admin_markdown", norm_key, fingerprint
        )
        if existing_skill_id is not None:
            return await self.get_admin_skill(ctx, existing_skill_id)
        created = await self.create_markdown_skill(ctx, req)
        self._record_idempotency(
            ctx.user.id, "create_admin_markdown", norm_key, fingerprint, created.id
        )
        return await self.get_admin_skill(ctx, created.id)

    async def import_admin_zip(
        self,
        ctx: AuthContext,
        zip_bytes: bytes,
        *,
        slug: str | None = None,
        name: str | None = None,
        description: str | None = None,
        version_label: str = "v1",
        visibility_scope: str = "company",
        owner_department_id: str | None = None,
        requires_approval: bool = True,
        idempotency_key: str | None = None,
    ) -> SkillAdminDetailsResponse:
        """管理员导入 ZIP Skill 包并生成首个激活版本。"""
        self._require_admin(ctx)
        norm_key = self._normalize_idempotency_key(idempotency_key)
        scope = self._parse_scope(visibility_scope)
        await self._access_policy.require_manage_scope(ctx.user.id, scope, owner_department_id)
        pkg = SkillPackageService.inspect_package(zip_bytes)
        entries = pkg.entries
        raw_md = pkg.guide_markdown
        meta, _ = MarkdownSkillParser.parse(raw_md)

        resolved_slug = (slug or str(meta.get("slug") or "")).strip()
        resolved_name = (name or str(meta.get("name") or "")).strip()
        resolved_desc = (description or str(meta.get("description") or "")).strip()
        if not resolved_slug or not resolved_name or not resolved_desc:
            raise DomainException(422, "skill_metadata_missing")

        package_sha = pkg.package_sha256
        fingerprint = self._compute_fingerprint(
            {
                "op": "import_admin_zip",
                "package_sha256": package_sha,
                "slug": resolved_slug,
                "name": resolved_name,
                "description": resolved_desc,
                "version_label": version_label.strip() or "v1",
                "visibility_scope": scope.value,
                "owner_department_id": owner_department_id,
                "requires_approval": requires_approval,
            }
        )
        existing_skill_id = self._check_idempotency(
            ctx.user.id, "import_admin_zip", norm_key, fingerprint
        )
        if existing_skill_id is not None:
            return await self.get_admin_skill(ctx, existing_skill_id)

        now = TimeConfig.utc_now()
        skill_id = Ids.new_id("sk")
        ver_id = Ids.new_id("skv")
        package_key: str | None = None
        if self._storage is not None and self._storage.is_configured:
            package_key = f"skills/{skill_id}/{ver_id}/package.zip"
            await self._storage.put_bytes(package_key, zip_bytes, "application/zip")

        manifest = {
            "name": resolved_name,
            "description": resolved_desc,
            "files": [
                {"path": p, "size": len(b), "text": p.endswith(".md")}
                for p, b in sorted(entries.items())
            ],
            "scripts": [{"path": p, "label": p} for p in pkg.scripts],
        }
        skill = SkillEntity(
            id=skill_id,
            slug=resolved_slug,
            visibility_scope=scope.value,
            owner_id=ctx.user.id,
            owner_department_id=owner_department_id,
            active_version_id=ver_id,
            requires_approval=requires_approval,
            enabled=True,
            created_at=now,
            updated_at=now,
        )
        version = SkillVersionEntity(
            id=ver_id,
            skill_id=skill_id,
            version_label=version_label.strip() or "v1",
            guide_markdown=raw_md,
            manifest=manifest,
            package_object_key=package_key,
            package_sha256=package_sha,
            dependency_requirements={},
            dependency_check={},
            idempotency_key=norm_key or ver_id,
            request_fingerprint=fingerprint,
            request_operation="import",
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._persist_skill_with_initial_version(skill, version)
        self._record_idempotency(ctx.user.id, "import_admin_zip", norm_key, fingerprint, skill_id)
        return await self.get_admin_skill(ctx, skill_id)

    async def _persist_skill_with_initial_version(
        self, skill: SkillEntity, version: SkillVersionEntity
    ) -> None:
        """兼容真实 Repository（同事务防外键环死锁）与测试替身 Repository。"""
        if hasattr(self._skill_repository, "insert_with_initial_version"):
            await self._skill_repository.insert_with_initial_version(skill, version)
            return
        target_ver_id = skill.active_version_id or version.id
        skill.active_version_id = None
        await self._skill_repository.insert(skill)
        await self._version_repository.insert(version)
        skill.active_version_id = target_ver_id
        await self._skill_repository.update_entity(skill)

    def parse_markdown(self, raw_markdown: str) -> SkillMarkdownParseResponse:
        """解析 SKILL.md 文本并返回前端表单所需的 name/description/guide。"""
        meta, body = MarkdownSkillParser.parse(raw_markdown)
        return SkillMarkdownParseResponse(
            name=str(meta.get("name") or ""),
            description=str(meta.get("description") or ""),
            guide=body,
        )

    async def list_readable_skills(self, user_id: str) -> SkillListResponse:
        rows = await self._skill_repository.list_active(enabled_only=True)
        visible = [r for r in rows if await self._access_policy.can_read(user_id, self._target(r))]
        items = [self._to_response(r, await self._get_active_or_latest_version(r)) for r in visible]
        return SkillListResponse(
            items=items,
            total=len(visible),
            page=1,
            page_size=max(len(visible), 20),
        )

    async def list_personal_skills(self, user_id: str) -> SkillListResponse:
        # 个人技能管理页需要展示用户自己已停用的技能，以便查看与重新启用
        rows = await self._skill_repository.list_active(enabled_only=False)
        owned = [
            r
            for r in rows
            if r.visibility_scope == VisibilityScope.PERSONAL.value and r.owner_id == user_id
        ]
        items = [self._to_response(r, await self._get_active_or_latest_version(r)) for r in owned]
        return SkillListResponse(
            items=items,
            total=len(owned),
            page=1,
            page_size=max(len(owned), 20),
        )

    async def list_admin_skills(
        self, ctx: AuthContext, *, page: int = 1, page_size: int = 20
    ) -> SkillListResponse:
        self._require_admin(ctx)
        rows = await self._skill_repository.list_active(enabled_only=False)
        visible = [
            r for r in rows if await self._access_policy.can_read(ctx.user.id, self._target(r))
        ]
        start = max(page - 1, 0) * page_size
        paged = visible[start : start + page_size]
        items = [self._to_response(r, await self._get_active_or_latest_version(r)) for r in paged]
        return SkillListResponse(
            items=items,
            total=len(visible),
            page=page,
            page_size=page_size,
        )

    async def get_admin_skill(self, ctx: AuthContext, skill_id: str) -> SkillAdminDetailsResponse:
        self._require_admin(ctx)
        entity = await self._require_active_skill(skill_id)
        if not await self._access_policy.can_read(ctx.user.id, self._target(entity)):
            raise DomainException(403, "permission_denied")
        versions = await self._version_repository.list_by_skill(skill_id)
        return self._to_admin_details(entity, versions)

    async def configure_skill(
        self, ctx: AuthContext, skill_id: str, req: SkillConfigurationRequest
    ) -> SkillAdminDetailsResponse:
        self._require_admin(ctx)
        entity = await self._require_manageable_skill(ctx, skill_id)
        await self._verify_expected_revision(skill_id, req.expected_revision)
        fields = req.model_fields_set
        if "visibility_scope" in fields or "owner_department_id" in fields:
            scope = self._parse_scope(req.visibility_scope or entity.visibility_scope)
            dept_id = (
                req.owner_department_id
                if "owner_department_id" in fields
                else entity.owner_department_id
            )
            await self._access_policy.require_manage_scope(ctx.user.id, scope, dept_id)
            entity.visibility_scope = scope.value
            entity.owner_department_id = dept_id
        updated_name = req.name.strip() if "name" in fields and req.name is not None else None
        updated_desc = (
            req.description.strip()
            if "description" in fields and req.description is not None
            else None
        )
        if "enabled" in fields and req.enabled is not None:
            entity.enabled = req.enabled
        approval_flag = (
            req.script_requires_approval
            if "script_requires_approval" in fields and req.script_requires_approval is not None
            else req.requires_approval
            if "requires_approval" in fields and req.requires_approval is not None
            else None
        )
        if approval_flag is not None:
            entity.requires_approval = approval_flag

        target_ver_id = (
            req.current_version_id
            if "current_version_id" in fields and req.current_version_id is not None
            else req.active_version_id
            if "active_version_id" in fields and req.active_version_id is not None
            else None
        )
        if target_ver_id is not None:
            ver = await self._version_repository.select_by_id(target_ver_id)
            if ver is None or ver.skill_id != entity.id:
                raise DomainException(404, "skill_version_not_found")
            entity.active_version_id = ver.id
        if updated_name is not None or updated_desc is not None:
            await self._update_active_version_metadata(
                entity, name=updated_name, description=updated_desc
            )
        entity.updated_at = TimeConfig.utc_now()
        await self._skill_repository.update_entity(entity)
        return await self.get_admin_skill(ctx, skill_id)

    async def add_admin_zip_version(
        self,
        ctx: AuthContext,
        skill_id: str,
        zip_bytes: bytes,
        *,
        version_label: str = "v1",
        activate: bool = True,
        idempotency_key: str | None = None,
        expected_revision: int | None = None,
    ) -> SkillAdminDetailsResponse:
        self._require_admin(ctx)
        norm_key = self._normalize_idempotency_key(idempotency_key)
        entity = await self._require_manageable_skill(ctx, skill_id)
        pkg = SkillPackageService.inspect_package(zip_bytes)
        entries = pkg.entries
        raw_md = pkg.guide_markdown
        meta, _ = MarkdownSkillParser.parse(raw_md)
        current_ver = await self._get_active_or_latest_version(entity)
        fallback_name, fallback_desc = self._resolve_name_and_description(entity, current_ver)
        resolved_name = str(meta.get("name") or "").strip() or fallback_name
        resolved_desc = str(meta.get("description") or "").strip() or fallback_desc

        fingerprint = self._compute_fingerprint(
            {
                "op": "add_admin_zip_version",
                "skill_id": skill_id,
                "package_sha256": pkg.package_sha256,
                "version_label": version_label.strip() or "v1",
                "activate": activate,
            }
        )
        existing_skill_id = self._check_idempotency(
            ctx.user.id, "add_admin_zip_version", norm_key, fingerprint
        )
        if existing_skill_id is not None:
            return await self.get_admin_skill(ctx, existing_skill_id)
        await self._verify_expected_revision(skill_id, expected_revision)

        now = TimeConfig.utc_now()
        ver_id = Ids.new_id("skv")
        package_key: str | None = None
        if self._storage is not None and self._storage.is_configured:
            package_key = f"skills/{skill_id}/{ver_id}/package.zip"
            await self._storage.put_bytes(package_key, zip_bytes, "application/zip")
        version = SkillVersionEntity(
            id=ver_id,
            skill_id=skill_id,
            version_label=version_label.strip() or "v1",
            guide_markdown=raw_md,
            manifest={
                "name": resolved_name,
                "description": resolved_desc,
                "files": [
                    {"path": p, "size": len(b), "text": p.endswith(".md")}
                    for p, b in sorted(entries.items())
                ],
                "scripts": [{"path": p, "label": p} for p in pkg.scripts],
            },
            package_object_key=package_key,
            package_sha256=pkg.package_sha256,
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._version_repository.insert(version)
        if activate:
            entity.active_version_id = ver_id
            entity.updated_at = now
            await self._skill_repository.update_entity(entity)
        self._record_idempotency(
            ctx.user.id, "add_admin_zip_version", norm_key, fingerprint, skill_id
        )
        return await self.get_admin_skill(ctx, skill_id)

    async def add_admin_markdown_version(
        self,
        ctx: AuthContext,
        skill_id: str,
        req: AdminSkillMarkdownVersionRequest,
        *,
        idempotency_key: str | None = None,
    ) -> SkillAdminDetailsResponse:
        self._require_admin(ctx)
        norm_key = self._normalize_idempotency_key(idempotency_key)
        entity = await self._require_manageable_skill(ctx, skill_id)
        guide = req.resolved_guide()
        if not guide:
            raise DomainException(422, "skill_markdown_empty")
        meta, _ = MarkdownSkillParser.parse(guide)
        current_ver = await self._get_active_or_latest_version(entity)
        fallback_name, fallback_desc = self._resolve_name_and_description(entity, current_ver)
        resolved_name = (
            req.name.strip()
            if req.name is not None
            else (str(meta.get("name") or "").strip() or fallback_name)
        )
        resolved_desc = (
            req.description.strip()
            if req.description is not None
            else (str(meta.get("description") or "").strip() or fallback_desc)
        )

        fingerprint = self._compute_fingerprint(
            {
                "op": "add_admin_markdown_version",
                "skill_id": skill_id,
                "guide": guide,
                "label": req.resolved_label(),
                "name": req.name.strip() if req.name is not None else None,
                "description": req.description.strip() if req.description is not None else None,
                "activate": req.activate,
            }
        )
        existing_skill_id = self._check_idempotency(
            ctx.user.id, "add_admin_markdown_version", norm_key, fingerprint
        )
        if existing_skill_id is not None:
            return await self.get_admin_skill(ctx, existing_skill_id)
        await self._verify_expected_revision(skill_id, req.expected_revision)

        now = TimeConfig.utc_now()
        ver_id = Ids.new_id("skv")
        guide_sha = Hashes.sha256_hex(guide.encode("utf-8"))
        version = SkillVersionEntity(
            id=ver_id,
            skill_id=skill_id,
            version_label=req.resolved_label(),
            guide_markdown=guide,
            manifest={
                "name": resolved_name,
                "description": resolved_desc,
                "files": [{"path": "SKILL.md", "text": True}],
                "scripts": [],
            },
            package_sha256=guide_sha,
            dependency_requirements={},
            dependency_check={},
            idempotency_key=norm_key or ver_id,
            request_fingerprint=fingerprint,
            request_operation="admin_markdown_version",
            created_by=ctx.user.id,
            created_at=now,
        )
        await self._version_repository.insert(version)
        if req.activate:
            entity.active_version_id = ver_id
        entity.updated_at = now
        await self._skill_repository.update_entity(entity)
        self._record_idempotency(
            ctx.user.id, "add_admin_markdown_version", norm_key, fingerprint, skill_id
        )
        return await self.get_admin_skill(ctx, skill_id)

    async def list_versions(
        self, ctx: AuthContext, skill_id: str, *, page: int = 1, page_size: int = 20
    ) -> SkillVersionListResponse:
        self._require_admin(ctx)
        entity = await self._require_active_skill(skill_id)
        if not await self._access_policy.can_read(ctx.user.id, self._target(entity)):
            raise DomainException(403, "permission_denied")
        all_versions = await self._version_repository.list_by_skill(skill_id)
        total = len(all_versions)
        start = max(page - 1, 0) * page_size
        paged = all_versions[start : start + page_size]
        return SkillVersionListResponse(
            items=[
                self._to_version_response(v, entity, ordinal=total - (start + idx))
                for idx, v in enumerate(paged)
            ],
            total=total,
            page=page,
            page_size=page_size,
        )

    async def get_version(
        self, ctx: AuthContext, skill_id: str, version_id: str
    ) -> SkillVersionResponse:
        self._require_admin(ctx)
        entity = await self._require_active_skill(skill_id)
        if not await self._access_policy.can_read(ctx.user.id, self._target(entity)):
            raise DomainException(403, "permission_denied")
        ver = await self._version_repository.select_by_id(version_id)
        if ver is None or ver.skill_id != skill_id:
            raise DomainException(404, "skill_version_not_found")
        return self._to_version_response(ver, entity, ordinal=1)

    async def get_execution(self, ctx: AuthContext, call_id: str) -> SkillExecutionResponse:
        self._require_admin(ctx)
        if self._execution_repository is None:
            raise DomainException(404, "skill_execution_not_found")
        exe = await self._execution_repository.select_by_call_id(call_id)
        if exe is None:
            raise DomainException(404, "skill_execution_not_found")
        status_val = (
            exe.status if exe.status in {"running", "succeeded", "failed", "unknown"} else "unknown"
        )
        return SkillExecutionResponse(
            id=exe.id,
            call_id=exe.tool_call_id,
            run_id=exe.run_id,
            session_id="",
            skill_id=exe.skill_id,
            skill_version_id=exe.skill_version_id,
            script_path=exe.script_path,
            status=cast(Literal["running", "succeeded", "failed", "unknown"], status_val),
            exit_code=exe.exit_code,
            error_code=None if status_val != "failed" else "skill_script_failed",
            log_available=bool(exe.log_object_key),
            log_truncated=False,
            log_error_code=None,
            cleanup_error_code=None,
            python_version=platform.python_version(),
            input_file_ids=[],
            dependency_check={},
            created_at=exe.created_at,
            finished_at=exe.finished_at,
        )

    async def read_execution_log(self, ctx: AuthContext, call_id: str) -> str:
        self._require_admin(ctx)
        if self._execution_repository is None:
            raise DomainException(404, "skill_execution_not_found")
        exe = await self._execution_repository.select_by_call_id(call_id)
        if exe is None:
            raise DomainException(404, "skill_execution_not_found")
        if not exe.log_object_key or self._storage is None or not self._storage.is_configured:
            return ""
        raw = await self._storage.get_bytes(exe.log_object_key)
        return raw.decode("utf-8", errors="replace")

    async def delete_admin_skill(self, ctx: AuthContext, skill_id: str) -> None:
        """管理员软删除受管 Skill（强制校验管理员角色与管理权限）。"""
        self._require_admin(ctx)
        await self._require_manageable_skill(ctx, skill_id)
        await self._skill_repository.soft_delete(skill_id, TimeConfig.utc_now())

    async def delete_skill(self, ctx: AuthContext, skill_id: str) -> None:
        await self._require_manageable_skill(ctx, skill_id)
        await self._skill_repository.soft_delete(skill_id, TimeConfig.utc_now())

    async def require_personal_skill(self, user_id: str, skill_id: str) -> SkillEntity:
        entity = await self._require_active_skill(skill_id)
        if entity.visibility_scope != VisibilityScope.PERSONAL.value or entity.owner_id != user_id:
            raise DomainException(404, "skill_not_found")
        return entity

    async def get_skill_details_for_owner(self, skill: SkillEntity) -> SkillAdminDetailsResponse:
        versions = await self._version_repository.list_by_skill(skill.id)
        return self._to_admin_details(skill, versions)

    async def add_personal_version_entity(
        self,
        user_id: str,
        skill: SkillEntity,
        guide: str,
        version_label: str,
        activate: bool,
        *,
        name: str | None = None,
        description: str | None = None,
    ) -> SkillAdminDetailsResponse:
        meta, _ = MarkdownSkillParser.parse(guide)
        current_ver = await self._get_active_or_latest_version(skill)
        fallback_name, fallback_desc = self._resolve_name_and_description(skill, current_ver)
        resolved_name = (
            name.strip()
            if name is not None
            else (str(meta.get("name") or "").strip() or fallback_name)
        )
        resolved_desc = (
            description.strip()
            if description is not None
            else (str(meta.get("description") or "").strip() or fallback_desc)
        )
        now = TimeConfig.utc_now()
        ver_id = Ids.new_id("skv")
        version = SkillVersionEntity(
            id=ver_id,
            skill_id=skill.id,
            version_label=version_label.strip(),
            guide_markdown=guide,
            manifest={
                "name": resolved_name,
                "description": resolved_desc,
                "files": [{"path": "SKILL.md", "text": True}],
                "scripts": [],
            },
            created_by=user_id,
            created_at=now,
        )
        await self._version_repository.insert(version)
        if activate:
            skill.active_version_id = ver_id
        skill.updated_at = now
        await self._skill_repository.update_entity(skill)
        return await self.get_skill_details_for_owner(skill)

    async def update_personal_entity(
        self,
        skill: SkillEntity,
        *,
        name: str | None = None,
        description: str | None = None,
        enabled: bool | None = None,
    ) -> SkillAdminDetailsResponse:
        if name is not None or description is not None:
            await self._update_active_version_metadata(
                skill,
                name=name.strip() if name is not None else None,
                description=description.strip() if description is not None else None,
            )
        if enabled is not None:
            skill.enabled = enabled
        skill.updated_at = TimeConfig.utc_now()
        await self._skill_repository.update_entity(skill)
        return await self.get_skill_details_for_owner(skill)

    async def _require_active_skill(self, skill_id: str) -> SkillEntity:
        entity = await self._skill_repository.select_by_id(skill_id)
        if entity is None or entity.deleted_time is not None:
            raise DomainException(404, "skill_not_found")
        return entity

    async def _require_manageable_skill(self, ctx: AuthContext, skill_id: str) -> SkillEntity:
        entity = await self._require_active_skill(skill_id)
        if not await self._access_policy.can_manage(ctx.user.id, self._target(entity)):
            raise DomainException(403, "permission_denied")
        return entity

    async def _verify_expected_revision(self, skill_id: str, expected_revision: int | None) -> None:
        """乐观锁版本冲突校验：若传入 expected_revision 与当前修订号不一致则返回 409。"""
        if expected_revision is None:
            return
        versions = await self._version_repository.list_by_skill(skill_id)
        current_revision = max(len(versions), 1)
        if expected_revision != current_revision:
            raise DomainException(409, "skill_revision_conflict")

    @staticmethod
    def _normalize_idempotency_key(key: str | None) -> str | None:
        if key is None:
            return None
        trimmed = key.strip()
        if not trimmed or len(trimmed) > 128:
            raise DomainException(422, "idempotency_key_invalid")
        return trimmed

    @staticmethod
    def _compute_fingerprint(payload: dict[str, Any]) -> str:
        raw = json.dumps(payload, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
        return Hashes.sha256_hex(raw.encode("utf-8"))

    def _check_idempotency(
        self, user_id: str, operation: str, key: str | None, fingerprint: str
    ) -> str | None:
        if key is None:
            return None
        record = self._idempotency_store.get((user_id, operation, key))
        if record is None:
            return None
        stored_fp, stored_skill_id, stored_at = record
        if time.monotonic() - stored_at > self._IDEMPOTENCY_TTL_SECONDS:
            # 过期记录视为不存在
            self._idempotency_store.pop((user_id, operation, key), None)
            return None
        if stored_fp != fingerprint:
            raise DomainException(409, "idempotency_key_conflict")
        return stored_skill_id

    def _record_idempotency(
        self,
        user_id: str,
        operation: str,
        key: str | None,
        fingerprint: str,
        skill_id: str,
    ) -> None:
        if key is not None:
            store = self._idempotency_store
            now = time.monotonic()
            if len(store) >= self._IDEMPOTENCY_MAX_ENTRIES:
                # 先清过期，仍超限则淘汰最旧（dict 保持插入顺序）
                for k in [
                    k for k, v in store.items() if now - v[2] > self._IDEMPOTENCY_TTL_SECONDS
                ]:
                    store.pop(k, None)
                while len(store) >= self._IDEMPOTENCY_MAX_ENTRIES:
                    store.pop(next(iter(store)))
            store[(user_id, operation, key)] = (fingerprint, skill_id, now)

    @staticmethod
    def _derive_slug(name: str, fallback_id: str) -> str:
        normalized = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")
        return normalized[:64] if normalized else fallback_id

    @staticmethod
    def _target(entity: SkillEntity) -> ResourceAccessTarget:
        return ResourceAccessTarget(
            resource_type=ResourceType.SKILL,
            resource_id=entity.id,
            visibility_scope=VisibilityScope(entity.visibility_scope),
            owner_id=entity.owner_id,
            owner_department_id=entity.owner_department_id,
        )

    @staticmethod
    def _require_admin(ctx: AuthContext) -> None:
        if ctx.user.role not in {UserRole.SUPER_ADMIN, UserRole.DEPT_ADMIN}:
            raise DomainException(403, "admin_required")

    @staticmethod
    def _parse_scope(raw_scope: str) -> VisibilityScope:
        try:
            return VisibilityScope(raw_scope)
        except ValueError as exc:
            raise DomainException(422, "skill_request_invalid") from exc

    async def _get_active_or_latest_version(
        self, skill: SkillEntity
    ) -> SkillVersionEntity | None:
        versions = await self._version_repository.list_by_skill(skill.id)
        if not versions:
            return None
        if skill.active_version_id:
            active = next((v for v in versions if v.id == skill.active_version_id), None)
            if active is not None:
                return active
        return versions[0]

    async def _update_active_version_metadata(
        self,
        skill: SkillEntity,
        *,
        name: str | None = None,
        description: str | None = None,
    ) -> None:
        target = await self._get_active_or_latest_version(skill)
        if target is None:
            return
        manifest = dict(target.manifest or {})
        if name is not None:
            manifest["name"] = name
        if description is not None:
            manifest["description"] = description
        target.manifest = manifest
        update_fn = getattr(self._version_repository, "update_entity", None)
        if callable(update_fn):
            result = update_fn(target)
            if inspect.isawaitable(result):
                await result

    @staticmethod
    def _resolve_name_and_description(
        skill: SkillEntity, version: SkillVersionEntity | None
    ) -> tuple[str, str]:
        manifest = dict(version.manifest or {}) if version is not None else {}
        name = str(manifest.get("name") or "").strip() or skill.slug
        description = str(manifest.get("description") or "").strip()
        return name, description

    @classmethod
    def _to_response(
        cls, entity: SkillEntity, active_version: SkillVersionEntity | None = None
    ) -> SkillResponse:
        scope_val = (
            entity.visibility_scope
            if entity.visibility_scope in {"company", "department", "personal"}
            else "company"
        )
        name, description = cls._resolve_name_and_description(entity, active_version)
        has_scripts = bool(active_version and (active_version.manifest or {}).get("scripts"))
        fmt: Literal["markdown", "package"] = (
            "package" if active_version and active_version.package_object_key else "markdown"
        )
        return SkillResponse(
            id=entity.id,
            slug=entity.slug,
            name=name,
            description=description,
            scope=cast(Literal["company", "department", "personal"], scope_val),
            visibility_scope=entity.visibility_scope,
            owner_department_id=entity.owner_department_id,
            current_version_id=entity.active_version_id,
            current_version_label=active_version.version_label if active_version else None,
            format=fmt,
            has_scripts=has_scripts,
            featured=False,
            script_requires_approval=entity.requires_approval,
            requires_approval=entity.requires_approval,
            enabled=entity.enabled,
            starter_prompt=None,
            revision=1,
            dependency_check=None,
            visibility_grants=[],
            created_at=entity.created_at,
            updated_at=entity.updated_at,
        )

    @classmethod
    def _to_admin_details(
        cls, entity: SkillEntity, versions: list[SkillVersionEntity]
    ) -> SkillAdminDetailsResponse:
        active = next((v for v in versions if v.id == entity.active_version_id), None) or (
            versions[0] if versions else None
        )
        name, description = cls._resolve_name_and_description(entity, active)
        total = len(versions)
        scope_val = (
            entity.visibility_scope
            if entity.visibility_scope in {"company", "department", "personal"}
            else "company"
        )
        has_scripts = bool(active and (active.manifest or {}).get("scripts"))
        fmt: Literal["markdown", "package"] = (
            "package" if active and active.package_object_key else "markdown"
        )
        return SkillAdminDetailsResponse(
            id=entity.id,
            slug=entity.slug,
            name=name,
            description=description,
            scope=cast(Literal["company", "department", "personal"], scope_val),
            owner_department_id=entity.owner_department_id,
            current_version_id=entity.active_version_id,
            current_version_label=active.version_label if active else None,
            format=fmt,
            has_scripts=has_scripts,
            enabled=entity.enabled,
            featured=False,
            script_requires_approval=entity.requires_approval,
            starter_prompt=None,
            revision=max(total, 1),
            dependency_check=None,
            visibility_grants=[],
            updated_at=entity.updated_at,
            versions=[
                cls._to_version_response(v, entity, ordinal=total - idx)
                for idx, v in enumerate(versions)
            ],
        )

    @classmethod
    def _to_version_response(
        cls, entity: SkillVersionEntity, skill: SkillEntity, *, ordinal: int
    ) -> SkillVersionResponse:
        manifest = dict(entity.manifest or {})
        name, description = cls._resolve_name_and_description(skill, entity)
        raw_files_val = manifest.get("files")
        raw_scripts_val = manifest.get("scripts")
        raw_files = raw_files_val if isinstance(raw_files_val, list) else []
        raw_scripts = raw_scripts_val if isinstance(raw_scripts_val, list) else []
        return SkillVersionResponse(
            id=entity.id,
            skill_id=entity.skill_id,
            slug=skill.slug,
            name=name,
            description=description,
            label=entity.version_label,
            guide=entity.guide_markdown,
            ordinal=ordinal,
            package_sha256=entity.package_sha256 or "",
            dependencies=[],
            dependency_check={},
            files=[dict(f) for f in raw_files if isinstance(f, dict)],
            scripts=[dict(s) for s in raw_scripts if isinstance(s, dict)],
            created_at=entity.created_at,
        )
