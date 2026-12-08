"""LLM 模型档案与压缩策略管理服务（对应 ModelProfileService.java）。"""

from __future__ import annotations

import inspect
from urllib.parse import urlparse

from config.time_config import TimeConfig
from security.crypto.secret_cipher import SecretCipher
from security.model.auth_context import AuthContext
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from common.ids import Ids
from common.secret_purpose import SecretPurpose
from llm.entity.llm_compression_policy_version_entity import LlmCompressionPolicyVersionEntity
from llm.entity.llm_current_compression_policy_entity import LlmCurrentCompressionPolicyEntity
from llm.entity.llm_default_model_profile_entity import LlmDefaultModelProfileEntity
from llm.entity.llm_model_profile_version_entity import LlmModelProfileVersionEntity
from llm.model.llm_models import (
    CompressionPolicyRequest,
    CompressionPolicyResponse,
    CreateModelProfileRequest,
    ModelProfileListResponse,
    ModelProfileResponse,
    UpdateModelProfileRequest,
    UserModelCatalogItemResponse,
    UserModelCatalogResponse,
)
from llm.repository.llm_compression_policy_version_repository import (
    LlmCompressionPolicyVersionRepository,
)
from llm.repository.llm_current_compression_policy_repository import (
    LlmCurrentCompressionPolicyRepository,
)
from llm.repository.llm_default_model_profile_repository import LlmDefaultModelProfileRepository
from llm.repository.llm_model_profile_version_repository import LlmModelProfileVersionRepository


class ModelProfileService:
    def __init__(
        self,
        profile_repository: LlmModelProfileVersionRepository,
        default_repository: LlmDefaultModelProfileRepository,
        policy_repository: LlmCompressionPolicyVersionRepository,
        current_policy_repository: LlmCurrentCompressionPolicyRepository,
        secret_cipher: SecretCipher | None = None,
    ) -> None:
        self._profile_repository = profile_repository
        self._default_repository = default_repository
        self._policy_repository = policy_repository
        self._current_policy_repository = current_policy_repository
        self._secret_cipher = secret_cipher

    async def create_profile(
        self, ctx: AuthContext, req: CreateModelProfileRequest
    ) -> ModelProfileResponse:
        self._require_super_admin(ctx)
        self._validate_profile_invariants(
            base_url=req.base_url,
            context_window_tokens=req.context_window_tokens,
            max_output_tokens=req.max_output_tokens,
            supports_tools=req.supports_tools,
            supports_parallel_tool_calls=req.supports_parallel_tool_calls,
        )
        if self._secret_cipher is None:
            raise DomainException(503, "mcp_secret_key_missing")
        now = TimeConfig.utc_now()
        profile_id = Ids.new_id("llm")
        sealed = self._secret_cipher.seal(
            profile_id, SecretPurpose.LLM_API_KEY, {"api_key": req.api_key}
        )
        entity = LlmModelProfileVersionEntity(
            id=Ids.new_id("llmv"),
            profile_id=profile_id,
            version=1,
            name=req.name.strip(),
            protocol="chat_completions",
            model=req.model.strip(),
            base_url=req.base_url.strip(),
            api_key_ciphertext=sealed.ciphertext,
            api_key_nonce=sealed.nonce,
            api_key_version=sealed.key_version,
            scenario_label=self._normalize_scenario_label(req.scenario_label),
            scenario_description=self._normalize_scenario_label(req.scenario_description),
            tokenizer_encoding=req.tokenizer_encoding,
            context_window_tokens=req.context_window_tokens,
            max_output_tokens=req.max_output_tokens,
            temperature=req.temperature,
            request_timeout_seconds=req.request_timeout_seconds,
            max_concurrency=req.max_concurrency,
            supports_stream=req.supports_stream,
            supports_tools=req.supports_tools,
            supports_parallel_tool_calls=req.supports_parallel_tool_calls,
            supports_vision=req.supports_vision,
            enabled=req.enabled,
            created_at=now,
            updated_at=now,
        )
        await self._profile_repository.insert(entity)
        return self._to_response(entity, is_default=False)

    async def list_profiles(self, ctx: AuthContext) -> ModelProfileListResponse:
        """管理员：列出全部未软删除模型配置与当前默认模型标识。"""
        self._require_super_admin(ctx)
        default_row = await self._default_repository.get_default()
        default_id = default_row.profile_id if default_row is not None else None
        rows = await self._profile_repository.list_latest_all()
        return ModelProfileListResponse(
            items=[self._to_response(r, is_default=(r.profile_id == default_id)) for r in rows],
            default_profile_id=default_id,
        )

    async def list_user_catalog(self) -> UserModelCatalogResponse:
        """普通用户：返回已启用的模型目录（严格脱敏）。"""
        default_row = await self._default_repository.get_default()
        raw_default_id = default_row.profile_id if default_row is not None else None
        rows = [r for r in await self._profile_repository.list_latest_all() if r.enabled]
        visible_default_id = (
            raw_default_id if any(r.profile_id == raw_default_id for r in rows) else None
        )
        items = [
            UserModelCatalogItemResponse(
                id=r.profile_id,
                name=r.name,
                scenario_label=r.scenario_label,
                scenario_description=r.scenario_description,
                is_default=(r.profile_id == visible_default_id),
                supports_vision=r.supports_vision,
            )
            for r in rows
        ]
        return UserModelCatalogResponse(items=items, default_model_id=visible_default_id)

    async def update_profile(
        self, ctx: AuthContext, profile_id: str, req: UpdateModelProfileRequest
    ) -> ModelProfileResponse:
        """管理员：局部更新模型配置；未传或传 null 的 api_key 严格保留原密文。"""
        self._require_super_admin(ctx)
        mutated_fields = req.model_fields_set - {"expected_version"}
        if not mutated_fields:
            raise DomainException(422, "llm_model_profile_invalid")

        current = await self._profile_repository.select_latest_by_profile_id(profile_id)
        if current is None:
            raise DomainException(404, "model_profile_not_found")
        if req.expected_version is not None and req.expected_version != current.version:
            raise DomainException(409, "model_profile_version_conflict")

        fields = req.model_fields_set
        name = req.name.strip() if "name" in fields and req.name is not None else current.name
        model = req.model.strip() if "model" in fields and req.model is not None else current.model
        base_url = (
            req.base_url.strip()
            if "base_url" in fields and req.base_url is not None
            else current.base_url
        )
        scenario_label = (
            self._normalize_scenario_label(req.scenario_label)
            if "scenario_label" in fields
            else current.scenario_label
        )
        scenario_description = (
            self._normalize_scenario_label(req.scenario_description)
            if "scenario_description" in fields
            else current.scenario_description
        )
        tokenizer_encoding = (
            req.tokenizer_encoding
            if "tokenizer_encoding" in fields and req.tokenizer_encoding is not None
            else current.tokenizer_encoding
        )
        context_window_tokens = (
            req.context_window_tokens
            if "context_window_tokens" in fields and req.context_window_tokens is not None
            else current.context_window_tokens
        )
        max_output_tokens = (
            req.max_output_tokens
            if "max_output_tokens" in fields and req.max_output_tokens is not None
            else current.max_output_tokens
        )
        temperature = req.temperature if "temperature" in fields else current.temperature
        request_timeout_seconds = (
            req.request_timeout_seconds
            if "request_timeout_seconds" in fields and req.request_timeout_seconds is not None
            else current.request_timeout_seconds
        )
        max_concurrency = (
            req.max_concurrency
            if "max_concurrency" in fields and req.max_concurrency is not None
            else current.max_concurrency
        )
        supports_stream = (
            req.supports_stream
            if "supports_stream" in fields and req.supports_stream is not None
            else current.supports_stream
        )
        supports_tools = (
            req.supports_tools
            if "supports_tools" in fields and req.supports_tools is not None
            else current.supports_tools
        )
        supports_parallel_tool_calls = (
            req.supports_parallel_tool_calls
            if "supports_parallel_tool_calls" in fields
            and req.supports_parallel_tool_calls is not None
            else current.supports_parallel_tool_calls
        )
        supports_vision = (
            req.supports_vision
            if "supports_vision" in fields and req.supports_vision is not None
            else current.supports_vision
        )
        enabled = (
            req.enabled if "enabled" in fields and req.enabled is not None else current.enabled
        )

        self._validate_profile_invariants(
            base_url=base_url,
            context_window_tokens=context_window_tokens,
            max_output_tokens=max_output_tokens,
            supports_tools=supports_tools,
            supports_parallel_tool_calls=supports_parallel_tool_calls,
        )

        # 默认模型活跃引用保护：禁止把默认模型降级为停用或不支持流式/工具调用
        default_row = await self._default_repository.get_default()
        is_default = default_row is not None and default_row.profile_id == profile_id
        if is_default and (not enabled or not supports_stream or not supports_tools):
            raise DomainException(409, "model_profile_in_use_as_default")

        # 密钥保留边界：未传或传 null 时绝不改动原密文；仅传入非空字符串时重加密
        ciphertext = current.api_key_ciphertext
        nonce = current.api_key_nonce
        key_version = current.api_key_version
        if "api_key" in fields and req.api_key is not None:
            if not req.api_key.strip():
                raise DomainException(422, "llm_model_credential_invalid")
            if self._secret_cipher is None:
                raise DomainException(503, "mcp_secret_key_missing")
            sealed = self._secret_cipher.seal(
                profile_id, SecretPurpose.LLM_API_KEY, {"api_key": req.api_key}
            )
            ciphertext = sealed.ciphertext
            nonce = sealed.nonce
            key_version = sealed.key_version

        # 原地更新单主键行并递增版本号（与 Athena_Java 单主键 id 对齐）
        now = TimeConfig.utc_now()
        next_entity = LlmModelProfileVersionEntity(
            id=current.id,
            version=current.version + 1,
            name=name,
            protocol="chat_completions",
            model=model,
            base_url=base_url,
            api_key_ciphertext=ciphertext,
            api_key_nonce=nonce,
            api_key_version=key_version,
            scenario_label=scenario_label,
            scenario_description=scenario_description,
            tokenizer_encoding=tokenizer_encoding,
            context_window_tokens=context_window_tokens,
            max_output_tokens=max_output_tokens,
            temperature=temperature,
            request_timeout_seconds=request_timeout_seconds,
            max_concurrency=max_concurrency,
            supports_stream=supports_stream,
            supports_tools=supports_tools,
            supports_parallel_tool_calls=supports_parallel_tool_calls,
            supports_vision=supports_vision,
            enabled=enabled,
            created_at=current.created_at,
            updated_at=now,
        )
        update_fn = getattr(self._profile_repository, "update_entity", None)
        if inspect.iscoroutinefunction(update_fn):
            await update_fn(next_entity)
        else:
            await self._profile_repository.insert(next_entity)
        return self._to_response(next_entity, is_default=is_default)

    async def set_enabled(
        self, ctx: AuthContext, profile_id: str, enabled: bool
    ) -> ModelProfileResponse:
        """管理员：启用或停用指定模型配置。"""
        self._require_super_admin(ctx)
        current = await self._profile_repository.select_latest_by_profile_id(profile_id)
        if current is None:
            raise DomainException(404, "model_profile_not_found")
        default_row = await self._default_repository.get_default()
        is_default = default_row is not None and default_row.profile_id == profile_id
        if not enabled and is_default:
            raise DomainException(409, "model_profile_in_use_as_default")

        now = TimeConfig.utc_now()
        next_entity = LlmModelProfileVersionEntity(
            id=Ids.new_id("llmv"),
            profile_id=profile_id,
            version=current.version + 1,
            name=current.name,
            protocol="chat_completions",
            model=current.model,
            base_url=current.base_url,
            api_key_ciphertext=current.api_key_ciphertext,
            api_key_nonce=current.api_key_nonce,
            api_key_version=current.api_key_version,
            scenario_label=current.scenario_label,
            scenario_description=current.scenario_description,
            tokenizer_encoding=current.tokenizer_encoding,
            context_window_tokens=current.context_window_tokens,
            max_output_tokens=current.max_output_tokens,
            temperature=current.temperature,
            request_timeout_seconds=current.request_timeout_seconds,
            max_concurrency=current.max_concurrency,
            supports_stream=current.supports_stream,
            supports_tools=current.supports_tools,
            supports_parallel_tool_calls=current.supports_parallel_tool_calls,
            supports_vision=current.supports_vision,
            enabled=enabled,
            created_at=now,
            updated_at=now,
        )
        await self._profile_repository.insert(next_entity)
        return self._to_response(next_entity, is_default=is_default)

    async def delete_profile(self, ctx: AuthContext, profile_id: str) -> None:
        """管理员：软删除未被引用的模型配置。"""
        self._require_super_admin(ctx)
        current = await self._profile_repository.select_latest_by_profile_id(profile_id)
        if current is None:
            raise DomainException(404, "model_profile_not_found")
        default_row = await self._default_repository.get_default()
        if default_row is not None and default_row.profile_id == profile_id:
            raise DomainException(409, "model_profile_in_use_as_default")
        await self._profile_repository.soft_delete_by_profile_id(profile_id, TimeConfig.utc_now())

    async def set_default_profile(self, ctx: AuthContext, profile_id: str) -> ModelProfileResponse:
        """管理员：将默认模型切换为指定已启用且支持流式与工具调用的模型。"""
        self._require_super_admin(ctx)
        row = await self._profile_repository.select_latest_by_profile_id(profile_id)
        if row is None or not row.enabled or not row.supports_stream or not row.supports_tools:
            raise DomainException(404, "model_profile_not_found")
        await self._default_repository.upsert(
            LlmDefaultModelProfileEntity(
                singleton_id=1, profile_id=profile_id, updated_at=TimeConfig.utc_now()
            )
        )
        return self._to_response(row, is_default=True)

    async def resolve_runtime_api_key(self, entity: LlmModelProfileVersionEntity) -> str:
        if self._secret_cipher is None:
            raise DomainException(503, "mcp_secret_key_missing")
        opened = self._secret_cipher.open(
            entity.profile_id,
            SecretPurpose.LLM_API_KEY,
            entity.api_key_ciphertext,
            entity.api_key_nonce,
            entity.api_key_version,
        )
        return opened.get("api_key", "")

    async def get_compression_policy(self, ctx: AuthContext) -> CompressionPolicyResponse:
        """管理员：读取当前上下文压缩策略（未配置时返回空字段）。"""
        self._require_super_admin(ctx)
        current = await self._current_policy_repository.get_current()
        if current is None:
            return CompressionPolicyResponse()
        entity = await self._policy_repository.select_by_id(current.policy_version_id)
        if entity is None:
            return CompressionPolicyResponse()
        default_row = await self._default_repository.get_default()
        resolved_profile_id = entity.compression_model_profile_id or (
            default_row.profile_id if default_row else None
        )
        return self._to_compression_policy_response(
            entity,
            compression_model_profile_id=resolved_profile_id,
        )

    async def save_compression_policy(
        self, ctx: AuthContext, req: CompressionPolicyRequest
    ) -> CompressionPolicyResponse:
        """管理员：创建不可变压缩策略版本并切换当前生效指针。"""
        self._require_super_admin(ctx)
        if req.recent_ratio + req.summary_ratio >= 1.0:
            raise DomainException(422, "llm_compression_policy_invalid")
        profile = await self._profile_repository.select_latest_by_profile_id(
            req.compression_model_profile_id
        )
        if profile is None or not profile.enabled:
            raise DomainException(404, "llm_model_profile_not_found")

        # 将 token 预算与比例契约映射落库到既有 ORM 列
        now = TimeConfig.utc_now()
        ver = await self._policy_repository.next_version()
        mapped_trigger = min(max(req.trigger_tokens / 128000.0, 0.15), 0.95)
        mapped_target = min(max(req.recent_ratio, 0.15), 0.90)
        mapped_turns = max(1, min(50, req.recent_token_cap // 1000))
        mapped_summary_tokens = max(256, min(16384, req.summary_token_cap))
        entity = LlmCompressionPolicyVersionEntity(
            id=Ids.new_id("lcp"),
            compression_model_profile_id=req.compression_model_profile_id,
            trigger_tokens=req.trigger_tokens,
            recent_ratio=req.recent_ratio,
            recent_token_cap=req.recent_token_cap,
            summary_ratio=req.summary_ratio,
            summary_token_cap=mapped_summary_tokens,
            version=ver,
            trigger_ratio=mapped_trigger,
            target_ratio=mapped_target,
            keep_recent_turns=mapped_turns,
            created_at=now,
        )
        await self._policy_repository.insert(entity)
        await self._current_policy_repository.upsert(
            LlmCurrentCompressionPolicyEntity(
                singleton_id=1, policy_version_id=entity.id, updated_at=now
            )
        )
        return CompressionPolicyResponse(
            id=entity.id,
            compression_model_profile_id=req.compression_model_profile_id,
            trigger_tokens=req.trigger_tokens,
            recent_ratio=req.recent_ratio,
            recent_token_cap=req.recent_token_cap,
            summary_ratio=req.summary_ratio,
            summary_token_cap=req.summary_token_cap,
            created_at=entity.created_at,
        )

    @staticmethod
    def _require_super_admin(ctx: AuthContext) -> None:
        if ctx.user.role is not UserRole.SUPER_ADMIN:
            raise DomainException(403, "super_admin_required")

    @staticmethod
    def _normalize_scenario_label(label: str | None) -> str | None:
        if label is None:
            return None
        trimmed = label.strip()
        return trimmed if trimmed else None

    @staticmethod
    def _validate_profile_invariants(
        *,
        base_url: str,
        context_window_tokens: int,
        max_output_tokens: int,
        supports_tools: bool,
        supports_parallel_tool_calls: bool,
    ) -> None:
        parsed = urlparse(base_url.strip())
        if parsed.scheme not in {"http", "https"} or not parsed.netloc:
            raise DomainException(422, "llm_model_profile_invalid")
        if max_output_tokens > context_window_tokens:
            raise DomainException(422, "llm_model_profile_invalid")
        if supports_parallel_tool_calls and not supports_tools:
            raise DomainException(422, "llm_model_profile_invalid")

    @staticmethod
    def _to_compression_policy_response(
        entity: LlmCompressionPolicyVersionEntity,
        *,
        compression_model_profile_id: str | None,
    ) -> CompressionPolicyResponse:
        return CompressionPolicyResponse(
            id=entity.id,
            compression_model_profile_id=compression_model_profile_id,
            trigger_tokens=entity.trigger_tokens,
            recent_ratio=entity.recent_ratio,
            recent_token_cap=entity.recent_token_cap,
            summary_ratio=entity.summary_ratio,
            summary_token_cap=entity.summary_token_cap,
            created_at=entity.created_at,
        )

    @staticmethod
    def _to_response(
        entity: LlmModelProfileVersionEntity, *, is_default: bool
    ) -> ModelProfileResponse:
        return ModelProfileResponse(
            id=entity.id,
            profile_id=entity.profile_id,
            version=entity.version,
            name=entity.name,
            protocol="chat_completions",
            model=entity.model,
            base_url=entity.base_url,
            scenario_label=entity.scenario_label,
            scenario_description=getattr(entity, "scenario_description", None),
            tokenizer_encoding=entity.tokenizer_encoding,
            context_window_tokens=entity.context_window_tokens,
            max_output_tokens=entity.max_output_tokens,
            temperature=entity.temperature,
            request_timeout_seconds=entity.request_timeout_seconds,
            execution_timeout_seconds=300.0,
            max_concurrency=entity.max_concurrency,
            supports_stream=entity.supports_stream,
            supports_tools=entity.supports_tools,
            supports_parallel_tool_calls=entity.supports_parallel_tool_calls,
            supports_vision=entity.supports_vision,
            visible_to_users=True,
            enabled=entity.enabled,
            is_default=is_default,
            created_at=entity.created_at,
            updated_at=entity.created_at,
        )
