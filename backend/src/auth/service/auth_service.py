"""认证与会话管理服务（对应 AuthService.java，实现 Authenticator 端口）。"""

from __future__ import annotations

import secrets
from datetime import timedelta

from config.athena_properties import AthenaProperties
from config.time_config import TimeConfig
from org.client.feishu_client import FeishuClient
from org.entity.user_entity import UserEntity
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository
from security.crypto.argon2_password_hasher import Argon2PasswordHasher
from security.model.auth_context import AuthContext
from security.model.auth_user import AuthUser
from security.model.user_role import UserRole
from web.domain_exception import DomainException

from auth.entity.auth_session_entity import AuthSessionEntity
from auth.model.auth_models import (
    AuthProvidersResponse,
    ChangePasswordRequest,
    LoginRequest,
    MockLoginRequest,
    MockUserItem,
    MockUserListResponse,
    UpdateMeRequest,
    UserDepartmentItem,
    UserResponse,
)
from auth.repository.auth_session_repository import AuthSessionRepository
from auth.service.login_rate_limiter import LoginRateLimiter
from auth.service.oauth_state_store import OAuthStateStore
from common.hashes import Hashes
from common.ids import Ids


class AuthService:
    """提供本地密码登录、飞书 SSO、Mock 快捷登录与会话 Cookie 校验。"""

    SESSION_TTL_DAYS = 7

    def __init__(
        self,
        properties: AthenaProperties,
        user_repository: UserRepository,
        auth_session_repository: AuthSessionRepository,
        password_hasher: Argon2PasswordHasher,
        rate_limiter: LoginRateLimiter,
        oauth_state_store: OAuthStateStore,
        feishu_client: FeishuClient | None = None,
        *,
        user_department_repository: UserDepartmentRepository | None = None,
        department_repository: DepartmentRepository | None = None,
        dept_admin_scope_repository: DeptAdminScopeRepository | None = None,
    ) -> None:
        self._properties = properties
        self._user_repository = user_repository
        self._auth_session_repository = auth_session_repository
        self._password_hasher = password_hasher
        self._rate_limiter = rate_limiter
        self._oauth_state_store = oauth_state_store
        self._feishu_client = feishu_client
        self._user_department_repository = user_department_repository
        self._department_repository = department_repository
        self._dept_admin_scope_repository = dept_admin_scope_repository

    def providers(self) -> AuthProvidersResponse:
        return AuthProvidersResponse(
            local_login_enabled=True,
            feishu_enabled=bool(self._feishu_client and self._feishu_client.is_enabled),
            mock_enabled=not self._properties.is_production and self._properties.auth_mock_enabled,
        )

    async def authenticate(self, token: str) -> AuthContext | None:
        if not token or not token.strip():
            return None
        now = TimeConfig.utc_now()
        token_hash = Hashes.sha256_hex(token.strip())
        session_row = await self._auth_session_repository.select_active_by_token_hash(token_hash, now)
        if session_row is None:
            return None
        user = await self._user_repository.select_by_id(session_row.user_id)
        if user is None or user.status != "active" or user.deleted_time is not None:
            return None
        return AuthContext(user=self._to_auth_user(user), session_id=session_row.id)

    async def login(self, req: LoginRequest, client_key: str) -> tuple[UserResponse, str]:
        email = req.email.strip().lower()
        await self._rate_limiter.check_and_record(f"{client_key}:{email}")
        user = await self._user_repository.select_by_email(email)
        pw_hash = user.password_hash if user is not None else self._password_hasher.dummy_hash
        valid = self._password_hasher.verify_password(req.password, pw_hash)
        if user is None or not valid or user.deleted_time is not None or user.status != "active":
            raise DomainException(401, "invalid_credentials")
        await self._rate_limiter.reset(f"{client_key}:{email}")
        token = await self._issue_session(user.id)
        return await self._build_user_response(user), token

    async def logout(self, ctx: AuthContext) -> None:
        await self._auth_session_repository.revoke_by_id(ctx.session_id, TimeConfig.utc_now())

    async def get_me(self, ctx: AuthContext) -> UserResponse:
        user = await self._user_repository.select_by_id(ctx.user.id)
        if user is None or user.deleted_time is not None or user.status != "active":
            raise DomainException(404, "user_not_found")
        return await self._build_user_response(user)

    async def update_me(self, ctx: AuthContext, req: UpdateMeRequest) -> UserResponse:
        user = await self._user_repository.select_by_id(ctx.user.id)
        if user is None or user.deleted_time is not None or user.status != "active":
            raise DomainException(404, "user_not_found")
        user.display_name = (req.display_name or "").strip()
        user.updated_at = TimeConfig.utc_now()
        await self._user_repository.upsert(user)
        return await self._build_user_response(user)

    async def change_password(self, ctx: AuthContext, req: ChangePasswordRequest) -> None:
        user = await self._user_repository.select_by_id(ctx.user.id)
        if user is None or user.deleted_time is not None or user.status != "active":
            raise DomainException(401, "not_authenticated")
        if user.auth_provider != "local":
            raise DomainException(400, "password_change_not_supported")
        await self._rate_limiter.check_and_record(f"change_password:{user.id}")
        if not self._password_hasher.verify_password(req.current_password, user.password_hash):
            raise DomainException(401, "invalid_credentials")
        now = TimeConfig.utc_now()
        user.password_hash = self._password_hasher.hash_password(req.new_password)
        user.updated_at = now
        await self._user_repository.upsert(user)
        await self._auth_session_repository.revoke_all_for_user(user.id, now)

    async def list_mock_users(self) -> MockUserListResponse:
        if self._properties.is_production or not self._properties.auth_mock_enabled:
            raise DomainException(404, "mock_auth_disabled")
        users = await self._user_repository.list_users(status="active", limit=50)
        items: list[MockUserItem] = []
        for u in users:
            departments, managed_department_ids = await self._load_user_org_fields(u.id)
            items.append(
                MockUserItem(
                    id=u.id,
                    email=u.email,
                    display_name=u.display_name,
                    role=u.role,
                    employee_no=u.employee_no,
                    avatar_url=u.avatar_url,
                    job_title=u.job_title,
                    departments=departments,
                    managed_department_ids=managed_department_ids,
                )
            )
        return MockUserListResponse(items=items)

    async def mock_login(self, req: MockLoginRequest) -> tuple[UserResponse, str]:
        if self._properties.is_production or not self._properties.auth_mock_enabled:
            raise DomainException(404, "mock_auth_disabled")
        user = await self._user_repository.select_by_id(req.user_id)
        if user is None or user.status != "active" or user.deleted_time is not None:
            raise DomainException(404, "user_not_found")
        token = await self._issue_session(user.id)
        return await self._build_user_response(user), token

    async def feishu_authorize_url(self) -> str:
        if self._feishu_client is None or not self._feishu_client.is_enabled:
            raise DomainException(503, "feishu_disabled")
        state = await self._oauth_state_store.issue()
        return self._feishu_client.build_authorize_url(state)

    async def feishu_callback(self, code: str, state: str) -> str:
        if self._feishu_client is None or not self._feishu_client.is_enabled:
            raise DomainException(503, "feishu_disabled")
        if not await self._oauth_state_store.consume(state):
            raise DomainException(400, "oauth_state_invalid")
        info = await self._feishu_client.exchange_code_for_user(code)
        open_id = str(info.get("open_id") or "").strip()
        if not open_id:
            raise DomainException(401, "feishu_auth_failed")
        user = await self._user_repository.select_by_external_id(open_id)
        if user is None or user.deleted_time is not None or user.status != "active":
            raise DomainException(403, "user_not_provisioned")
        return await self._issue_session(user.id)

    async def _issue_session(self, user_id: str) -> str:
        raw_token = secrets.token_urlsafe(48)
        now = TimeConfig.utc_now()
        entity = AuthSessionEntity(
            id=Ids.new_id("asess"),
            user_id=user_id,
            token_hash=Hashes.sha256_hex(raw_token),
            created_at=now,
            expires_at=now + timedelta(days=self.SESSION_TTL_DAYS),
            last_seen_at=now,
        )
        await self._auth_session_repository.insert(entity)
        return raw_token

    async def _load_user_org_fields(
        self, user_id: str
    ) -> tuple[list[UserDepartmentItem], list[str]]:
        """加载用户所属部门摘要与部门管理员管辖部门 ID 列表，防止前端渲染崩溃。"""
        departments: list[UserDepartmentItem] = []
        if self._user_department_repository is not None and self._department_repository is not None:
            bindings = await self._user_department_repository.list_by_user_id(user_id)
            for binding in bindings:
                dept = await self._department_repository.select_by_id(binding.department_id)
                if dept is None:
                    continue
                departments.append(
                    UserDepartmentItem(
                        id=dept.id,
                        name=dept.name,
                        path=dept.path or "",
                        is_primary=bool(binding.is_primary),
                    )
                )
        managed_department_ids: list[str] = []
        if self._dept_admin_scope_repository is not None:
            scopes = await self._dept_admin_scope_repository.list_by_user_id(user_id)
            managed_department_ids = [s.department_id for s in scopes]
        return departments, managed_department_ids

    async def _build_user_response(self, user: UserEntity) -> UserResponse:
        departments, managed_department_ids = await self._load_user_org_fields(user.id)
        return self._to_user_response(
            user,
            departments=departments,
            managed_department_ids=managed_department_ids,
        )

    @staticmethod
    def _to_auth_user(user: UserEntity) -> AuthUser:
        return AuthUser(
            id=user.id,
            email=user.email,
            display_name=user.display_name,
            status=user.status,
            role=UserRole.from_value(user.role),
            auth_provider=user.auth_provider,
            avatar_url=user.avatar_url,
            job_title=user.job_title,
            created_at=user.created_at,
            updated_at=user.updated_at,
            employee_no=user.employee_no,
        )

    @staticmethod
    def _to_user_response(
        user: UserEntity,
        *,
        departments: list[UserDepartmentItem] | None = None,
        managed_department_ids: list[str] | None = None,
    ) -> UserResponse:
        return UserResponse(
            id=user.id,
            email=user.email,
            display_name=user.display_name,
            status=user.status,
            role=user.role,
            auth_provider=user.auth_provider,
            employee_no=user.employee_no,
            avatar_url=user.avatar_url,
            job_title=user.job_title,
            departments=list(departments or []),
            managed_department_ids=list(managed_department_ids or []),
            created_at=user.created_at,
            updated_at=user.updated_at,
        )
