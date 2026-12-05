"""Phase 4 Batch 4B（上传准入、认证组织权限、运维 CLI）纯离线单元测试。"""

from __future__ import annotations

import asyncio
import json
from datetime import UTC, datetime
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock

import httpx
import pytest
from access.model.access_models import GrantTargetType, VisibilityGrantInput
from access.model.resource_type import ResourceType
from access.model.visibility_scope import VisibilityScope
from access.service.access_policy_service import AccessPolicyService
from auth.controller.auth_controller import build_auth_router
from auth.model.auth_models import LoginRequest
from auth.service.auth_service import AuthService
from auth.service.login_rate_limiter import LoginRateLimiter
from auth.service.oauth_state_store import OAuthStateStore
from cli.ops_cli_runner import OpsCliRunner, build_parser
from config.athena_properties import AthenaProperties
from fastapi import FastAPI
from fastapi.testclient import TestClient
from org.entity.department_entity import DepartmentEntity
from org.service.org_service import OrgService
from security.crypto.argon2_password_hasher import Argon2PasswordHasher
from security.filter.upload_admission_filter import (
    UploadAdmissionMiddleware,
    match_upload_policy,
)
from security.model.user_role import UserRole
from web.domain_exception import DomainException

# ==================== 1. UploadAdmissionMiddleware 测试 ====================


@pytest.mark.anyio
async def test_upload_admission_path_limits_and_chunked() -> None:
    gate = asyncio.Event()
    entered = asyncio.Event()

    async def dummy_app(scope: Any, receive: Any, send: Any) -> None:
        path = scope["path"]
        if path == "/api/v1/files":
            entered.set()
            await gate.wait()
        # 消费全部请求体以触发 chunked 计数拦截
        while True:
            msg = await receive()
            if msg.get("type") != "http.request" or not msg.get("more_body", False):
                break
        await send(
            {
                "type": "http.response.start",
                "status": 200,
                "headers": [(b"content-type", b"application/json")],
            }
        )
        await send({"type": "http.response.body", "body": b'{"ok":true}', "more_body": False})

    middleware = UploadAdmissionMiddleware(dummy_app, max_upload_bytes=1024)

    async def call_asgi(
        path: str,
        *,
        headers: list[tuple[bytes, bytes]] | None = None,
        chunks: list[bytes] | None = None,
    ) -> tuple[int, dict[str, Any]]:
        scope = {
            "type": "http",
            "method": "POST",
            "path": path,
            "headers": headers or [],
        }
        chunk_iter = iter(chunks or [b""])

        async def receive() -> dict[str, Any]:
            try:
                data = next(chunk_iter)
                return {"type": "http.request", "body": data, "more_body": True}
            except StopIteration:
                return {"type": "http.request", "body": b"", "more_body": False}

        status_code = 0
        body_parts: list[bytes] = []

        async def send(message: dict[str, Any]) -> None:
            nonlocal status_code
            if message["type"] == "http.response.start":
                status_code = int(message["status"])
            elif message["type"] == "http.response.body":
                body_parts.append(message.get("body") or b"")

        await middleware(scope, receive, send)
        payload = json.loads(b"".join(body_parts).decode("utf-8"))
        return status_code, payload

    # 1. Content-Length 超限 -> 413
    st1, body1 = await call_asgi(
        "/api/v1/knowledge-bases/kb_1/documents/upload",
        headers=[(b"content-length", b"2048")],
    )
    assert st1 == 413
    assert body1["detail"] == "payload_too_large"
    assert body1["code"] == "document_file_too_large"

    # 2. 无 Content-Length 的 Chunked 上传流超限 -> 413
    st2, body2 = await call_asgi(
        "/api/v1/admin/skills/import",
        chunks=[b"a" * 600, b"b" * 600],
    )
    assert st2 == 413
    assert body2["detail"] == "payload_too_large"
    assert body2["code"] == "skill_zip_too_large"

    # 3. personal_json 档（2MB）与 parse-markdown 归入 personal_markdown 档
    st3, body3 = await call_asgi("/api/v1/me/skills", headers=[(b"content-length", b"2048")])
    assert st3 == 413
    assert body3["code"] == "skill_personal_request_too_large"
    st4, body4 = await call_asgi(
        "/api/v1/admin/skills/parse-markdown", headers=[(b"content-length", b"2048")]
    )
    assert st4 == 413
    assert body4["code"] == "skill_markdown_too_large"

    # 4. 与 Java 一致：/api/v1/files、纯 /documents 不属于上传准入范围，不限流
    assert match_upload_policy("POST", "/api/v1/files") is None
    assert match_upload_policy("POST", "/api/v1/knowledge-bases/kb/documents") is None
    for path in (
        "/api/v1/me/skills/s1/versions",
        "/api/v1/admin/skills/s1/versions/markdown",
    ):
        policy = match_upload_policy("POST", path)
        assert policy is not None and policy.kind == "personal_json"
    zip_policy = match_upload_policy("POST", "/api/v1/admin/skills/s1/versions")
    assert zip_policy is not None and zip_policy.kind == "skill"


def test_skill_zip_bomb_and_path_rules() -> None:
    import io
    import zipfile

    from skill.runtime.skill_package_service import SkillPackageService

    def make(files: dict[str, bytes]) -> bytes:
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            for name, data in files.items():
                zf.writestr(name, data)
        return buf.getvalue()

    # 压缩比超过 1000 -> skill_zip_ratio_exceeded（解压前依据头部拦截）
    bomb = make({"SKILL.md": b"# s", "references/a.txt": b"0" * (5 * 1024 * 1024)})
    with pytest.raises(DomainException) as exc:
        SkillPackageService.inspect_package(bomb)
    assert exc.value.code == "skill_zip_ratio_exceeded"

    # 路径含冒号
    with pytest.raises(DomainException) as exc2:
        SkillPackageService.inspect_package(make({"SKILL.md": b"# s", "references/a:b": b"x"}))
    assert exc2.value.code == "skill_package_path_invalid"

    # NFC+小写重名
    with pytest.raises(DomainException) as exc3:
        SkillPackageService.inspect_package(
            make({"SKILL.md": b"# s", "references/A.md": b"1", "references/a.md": b"2"})
        )
    assert exc3.value.code == "skill_zip_path_duplicate"

    # .DS_Store 与 ._ 文件被过滤
    pkg = SkillPackageService.inspect_package(
        make({"SKILL.md": b"# s", "references/.DS_Store": b"x", "references/._a": b"x"})
    )
    assert list(pkg.entries) == ["SKILL.md"]


# ==================== 2. AuthService 测试 ====================


@pytest.mark.anyio
async def test_auth_service_rate_limit_disabled_user_oauth_state_and_cookie() -> None:
    hasher = Argon2PasswordHasher()
    now = datetime.now(UTC)
    active_user = SimpleNamespace(
        id="usr_1",
        email="alice@example.com",
        password_hash=hasher.hash_password("correct-password-123"),
        display_name="Alice",
        status="active",
        role="member",
        auth_provider="local",
        employee_no="E001",
        avatar_url=None,
        job_title="Engineer",
        created_at=now,
        updated_at=now,
        deleted_time=None,
    )
    disabled_user = SimpleNamespace(
        id="usr_2",
        email="bob@example.com",
        password_hash=hasher.hash_password("correct-password-123"),
        display_name="Bob",
        status="disabled",
        role="member",
        auth_provider="local",
        employee_no="E002",
        avatar_url=None,
        job_title="Engineer",
        created_at=now,
        updated_at=now,
        deleted_time=None,
    )

    users_by_email = {"alice@example.com": active_user, "bob@example.com": disabled_user}
    users_by_ext = {"ext_bob": disabled_user}
    user_repository = SimpleNamespace(
        select_by_email=AsyncMock(side_effect=lambda e: users_by_email.get(e)),
        select_by_external_id=AsyncMock(side_effect=lambda eid: users_by_ext.get(eid)),
        select_by_id=AsyncMock(return_value=active_user),
    )
    session_repository = SimpleNamespace(insert=AsyncMock(), revoke_by_id=AsyncMock())
    rate_limiter = LoginRateLimiter()
    oauth_store = OAuthStateStore()
    feishu_client = SimpleNamespace(
        is_enabled=True,
        build_authorize_url=lambda st: f"https://feishu.example.com/auth?state={st}",
        exchange_code_for_user=AsyncMock(return_value={"open_id": "ext_bob"}),
    )
    props = AthenaProperties(cookie_secure=True)
    svc = AuthService(
        properties=props,
        user_repository=user_repository,  # type: ignore[arg-type]
        auth_session_repository=session_repository,  # type: ignore[arg-type]
        password_hasher=hasher,
        rate_limiter=rate_limiter,
        oauth_state_store=oauth_store,
        feishu_client=feishu_client,  # type: ignore[arg-type]
    )

    # 1. 禁用用户拦截
    with pytest.raises(DomainException) as disabled_exc:
        await svc.login(
            LoginRequest(email="bob@example.com", password="correct-password-123"), "127.0.0.1"
        )
    assert disabled_exc.value.status_code == 401
    assert disabled_exc.value.code == "invalid_credentials"

    # 2. 登录限流触发 429
    for _ in range(LoginRateLimiter.MAX_ATTEMPTS):
        with pytest.raises(DomainException) as bad_exc:
            await svc.login(LoginRequest(email="alice@example.com", password="wrong"), "10.0.0.1")
        assert bad_exc.value.status_code == 401
    with pytest.raises(DomainException) as rl_exc:
        await svc.login(LoginRequest(email="alice@example.com", password="wrong"), "10.0.0.1")
    assert rl_exc.value.status_code == 429
    assert rl_exc.value.code == "too_many_login_attempts"

    # 3. OAuth state 校验（无效 state 拒绝，一次性消费防重放，禁用飞书用户返回 403）
    with pytest.raises(DomainException) as state_exc:
        await svc.feishu_callback("code_1", "invalid-state")
    assert state_exc.value.status_code == 400
    assert state_exc.value.code == "oauth_state_invalid"

    auth_url = await svc.feishu_authorize_url()
    issued_state = auth_url.split("state=")[-1]
    with pytest.raises(DomainException) as feishu_disabled_user:
        await svc.feishu_callback("code_1", issued_state)
    assert feishu_disabled_user.value.status_code == 403
    assert feishu_disabled_user.value.code == "user_not_provisioned"
    # 重放同一 state 应被拒绝
    with pytest.raises(DomainException) as replay_exc:
        await svc.feishu_callback("code_1", issued_state)
    assert replay_exc.value.code == "oauth_state_invalid"

    # 4. Cookie 安全属性验证（HttpOnly, SameSite=lax, Secure）
    app = FastAPI()
    app.include_router(build_auth_router(svc, props))
    client = TestClient(app)
    resp = client.post(
        "/api/v1/auth/login",
        json={"email": "alice@example.com", "password": "correct-password-123"},
    )
    assert resp.status_code == 200
    set_cookie = resp.headers.get("set-cookie", "").lower()
    assert "httponly" in set_cookie
    assert "samesite=lax" in set_cookie
    assert "secure" in set_cookie


# ==================== 3. AccessPolicyService & OrgService 测试 ====================


@pytest.mark.anyio
async def test_access_policy_and_org_service_boundaries() -> None:
    now = datetime.now(UTC)
    dept_root = DepartmentEntity(
        id="dept_1",
        external_id="ext_1",
        parent_id=None,
        name="研发部",
        path="/dept_1",
        order_index=1,
        status="active",
        created_at=now,
        updated_at=now,
    )
    dept_child = DepartmentEntity(
        id="dept_2",
        external_id="ext_2",
        parent_id="dept_1",
        name="平台组",
        path="/wrong",
        order_index=2,
        status="active",
        created_at=now,
        updated_at=now,
    )
    admin_user = SimpleNamespace(
        id="usr_admin", role=UserRole.SUPER_ADMIN.value, status="active", deleted_time=None
    )
    target_user = SimpleNamespace(
        id="usr_target", role=UserRole.MEMBER.value, status="active", deleted_time=None
    )

    users = {"usr_admin": admin_user, "usr_target": target_user}
    depts = {"dept_1": dept_root, "dept_2": dept_child}
    recorded_grants: list[Any] = []

    async def replace_grants_fn(_rt: str, _rid: str, entities: list[Any]) -> None:
        recorded_grants.clear()
        recorded_grants.extend(entities)

    access_svc = AccessPolicyService(
        user_repository=SimpleNamespace(
            select_by_id=AsyncMock(side_effect=lambda uid: users.get(uid))
        ),  # type: ignore[arg-type]
        department_repository=SimpleNamespace(
            select_by_id=AsyncMock(side_effect=lambda did: depts.get(did)),
            list_active=AsyncMock(return_value=[dept_root, dept_child]),
        ),  # type: ignore[arg-type]
        user_department_repository=SimpleNamespace(list_by_user_id=AsyncMock(return_value=[])),  # type: ignore[arg-type]
        dept_admin_scope_repository=SimpleNamespace(list_by_user_id=AsyncMock(return_value=[])),  # type: ignore[arg-type]
        grant_repository=SimpleNamespace(replace_grants=replace_grants_fn),  # type: ignore[arg-type]
    )

    # 1. department 作用域不存在时抛 422
    with pytest.raises(DomainException) as missing_dept:
        await access_svc.require_manage_scope(
            "usr_admin", VisibilityScope.DEPARTMENT, "dept_missing"
        )
    assert missing_dept.value.status_code == 422
    assert missing_dept.value.code == "department_not_found"

    # 2. user / department 授权去重与合并
    await access_svc.replace_grants(
        ResourceType.SKILL,
        "sk_1",
        [
            VisibilityGrantInput(target_type=GrantTargetType.USER, target_id="usr_target"),
            VisibilityGrantInput(target_type=GrantTargetType.USER, target_id="usr_target"),
            VisibilityGrantInput(
                target_type=GrantTargetType.DEPARTMENT,
                target_id="dept_1",
                include_subdepartments=False,
            ),
            VisibilityGrantInput(
                target_type=GrantTargetType.DEPARTMENT,
                target_id="dept_1",
                include_subdepartments=True,
            ),
        ],
    )
    assert len(recorded_grants) == 2
    assert recorded_grants[1].include_subdepartments is True

    # 3. 部门层级 path 一致性修正与环检测
    OrgService.reconcile_department_paths([dept_root, dept_child])
    assert dept_child.path == "/dept_1/dept_2"

    dept_root.parent_id = "dept_2"
    with pytest.raises(DomainException) as cycle_exc:
        OrgService.reconcile_department_paths([dept_root, dept_child])
    assert cycle_exc.value.status_code == 422
    assert cycle_exc.value.code == "department_hierarchy_cycle"

    # 4. 飞书同步上游错误映射
    org_svc = OrgService(
        department_repository=SimpleNamespace(list_active=AsyncMock(return_value=[])),  # type: ignore[arg-type]
        user_repository=SimpleNamespace(),  # type: ignore[arg-type]
        user_department_repository=SimpleNamespace(),  # type: ignore[arg-type]
        dept_admin_scope_repository=SimpleNamespace(),  # type: ignore[arg-type]
        feishu_client=SimpleNamespace(
            is_enabled=True,
            get_tenant_access_token=AsyncMock(side_effect=httpx.ConnectError("network down")),
        ),  # type: ignore[arg-type]
    )
    with pytest.raises(DomainException) as sync_exc:
        await org_svc.sync_from_feishu(None)
    assert sync_exc.value.status_code == 502
    assert sync_exc.value.code == "feishu_sync_failed"


# ==================== 4. OpsCliRunner 测试 ====================


@pytest.mark.anyio
async def test_ops_cli_runner_validation_and_parser() -> None:
    parser = build_parser()
    args_boot = parser.parse_args(
        ["bootstrap-super-admin", "--email", "admin@example.com", "--password-stdin"]
    )
    assert args_boot.cmd == "bootstrap-super-admin"
    assert args_boot.email == "admin@example.com"
    assert args_boot.password_stdin is True

    args_prom = parser.parse_args(["promote-admin", "--email", "user@example.com"])
    assert args_prom.cmd == "promote-admin"
    assert args_prom.email == "user@example.com"

    args_fm = parser.parse_args(["file-maintenance", "--execute", "--prefix", "custom/"])
    assert args_fm.cmd == "file-maintenance"
    assert args_fm.execute is True
    assert args_fm.prefix == "custom/"

    runner = OpsCliRunner(AthenaProperties())
    # 密码少于 12 位返回退出码 1（对齐 OpsCliRunner.java）
    assert await runner.bootstrap_super_admin("admin@example.com", "short") == 1
    # 非法邮箱返回退出码 2
    assert await runner.bootstrap_super_admin("invalid-email", "valid-password-1234") == 2
    # promote-admin 缺少 email 和 user_id 返回退出码 2
    assert await runner.promote_admin() == 2
