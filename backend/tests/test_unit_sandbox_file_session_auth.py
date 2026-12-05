"""Unit tests for SandboxWorkspaceService, SessionFileService, SessionService, and AuthService."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock

import pytest
from auth.model.auth_models import (
    ChangePasswordRequest,
    LoginRequest,
    MockLoginRequest,
    UpdateMeRequest,
)
from auth.service.auth_service import AuthService
from config.athena_properties import AthenaProperties, SandboxProperties
from file.entity.session_file_entity import SessionFileEntity
from file.service.session_file_service import SessionFileService
from org.entity.user_entity import UserEntity
from sandbox.sandbox_models import SandboxArtifactFile
from sandbox.sandbox_workspace_service import SandboxWorkspaceService
from security.crypto.argon2_password_hasher import Argon2PasswordHasher
from security.model.auth_context import AuthContext
from security.model.auth_user import AuthUser
from security.model.user_role import UserRole
from session.entity.session_entity import SessionEntity
from session.model.session_models import CreateSessionRequest, UpdateSessionRequest
from session.service.session_service import SessionService
from web.domain_exception import DomainException


def _now() -> datetime:
    return datetime.now(timezone.utc)


# ---------------------------------------------------------------------------
# SandboxWorkspaceService tests
# ---------------------------------------------------------------------------


def test_sandbox_workspace_service_load_and_persist() -> None:
    file_svc = MagicMock()
    files = {
        "f1": (SimpleNamespace(filename="dir/report.csv"), b"12345"),
        "f2": (SimpleNamespace(filename="report.csv"), b"67890"),
        "f3": (SimpleNamespace(filename=".."), b"abc"),
        "f4": (SimpleNamespace(filename="huge.bin"), b"x" * 100),
    }
    file_svc.download_file = AsyncMock(side_effect=lambda sid, oid, fid: files[fid])

    async def _save_art(sid: str, oid: str, tcid: str, idx: int, name: str, data: bytes) -> Any:
        if name == "fail.txt":
            raise RuntimeError("storage down")
        return SimpleNamespace(
            id=f"art_{idx}", filename=name, mime_type="text/plain", size_bytes=len(data)
        )

    file_svc.save_artifact = AsyncMock(side_effect=_save_art)

    props = AthenaProperties(
        sandbox=SandboxProperties(
            max_input_total_bytes=50,
            max_artifacts=5,
            max_artifact_bytes=20,
            max_artifacts_total_bytes=30,
        )
    )
    svc = SandboxWorkspaceService(file_svc, props)

    # Empty input
    assert asyncio.run(svc.load_input_files("s1", "u1", [])) == ()

    # Dedupe & sanitize filenames
    loaded = asyncio.run(svc.load_input_files("s1", "u1", ["f1", "f1", "f2", "f3"]))
    assert [f.filename for f in loaded] == ["report.csv", "report_2.csv", "input_file"]

    # Exceeds max_input_total_bytes
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.load_input_files("s1", "u1", ["f4"]))
    assert exc.value.code == "sandbox_input_files_too_large"

    # persist_artifacts: empty / missing tool_call_id
    assert asyncio.run(svc.persist_artifacts("s1", "u1", "", [])) == ()
    assert asyncio.run(svc.persist_artifacts("s1", "u1", "tc1", [])) == ()

    # persist_artifacts: skips oversized, survives save error, enforces total limit
    arts = [
        SandboxArtifactFile("too_big.bin", b"x" * 25, 25),
        SandboxArtifactFile("a.txt", b"1234567890123456", 16),  # 16 bytes -> saved
        SandboxArtifactFile("fail.txt", b"123", 3),            # raises -> logged & skipped
        SandboxArtifactFile("b.txt", b"1234567890", 10),        # 10 bytes -> total 26 -> saved
        SandboxArtifactFile("c.txt", b"123456", 6),            # 6 bytes -> total 32 > 30 -> skipped
    ]
    saved = asyncio.run(svc.persist_artifacts("s1", "u1", "tc_1", arts))
    assert [s.filename for s in saved] == ["a.txt", "b.txt"]


# ---------------------------------------------------------------------------
# SessionFileService tests
# ---------------------------------------------------------------------------


def test_session_file_service_upload_extract_read_artifact_and_delete() -> None:
    files: dict[str, SessionFileEntity] = {}
    by_idem: dict[tuple[str, str, str], SessionFileEntity] = {}
    stored_bytes: dict[str, bytes] = {}

    file_repo = MagicMock()

    async def _ins(e: SessionFileEntity) -> None:
        files[e.id] = e
        if getattr(e, "idempotency_key", None):
            by_idem[(e.session_id, e.owner_id, e.idempotency_key)] = e

    file_repo.insert = AsyncMock(side_effect=_ins)
    file_repo.select_by_idempotency_key = AsyncMock(
        side_effect=lambda sid, oid, key: by_idem.get((sid, oid, key))
    )
    file_repo.list_visible = AsyncMock(
        side_effect=lambda sid, oid, after_file_id=None, limit=50: list(files.values())[:limit]
    )
    file_repo.get_visible = AsyncMock(side_effect=lambda sid, oid, fid: files.get(fid))
    file_repo.soft_delete = AsyncMock(side_effect=lambda sid, oid, fid, ts: files.pop(fid, None) is not None)

    sess_repo = MagicMock()
    sess_repo.select_visible = AsyncMock(side_effect=lambda oid, sid: SimpleNamespace(id=sid) if sid == "s1" else None)

    storage = MagicMock()

    async def _put(key: str, data: bytes, ct: str = "") -> None:
        stored_bytes[key] = data

    storage.put_bytes = AsyncMock(side_effect=_put)
    storage.get_bytes = AsyncMock(side_effect=lambda key: stored_bytes[key])

    parser = MagicMock()
    parser.parse.return_value = "Parsed PDF"

    svc = SessionFileService(file_repo, sess_repo, storage, document_parser=parser)

    # Session not found / invalid size
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.upload_file("s_missing", "u1", "a.txt", b"hi"))
    assert exc.value.status_code == 404

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.upload_file("s1", "u1", "a.txt", b""))
    assert exc.value.code == "file_size_invalid"

    # Upload text file + idempotent replay + conflict
    f_txt = asyncio.run(
        svc.upload_file("s1", "u1", "note.txt", b"Hello Athena!", label=" notes ", idempotency_key="k1")
    )
    assert f_txt.extraction_status == "ready"
    f_replay = asyncio.run(
        svc.upload_file("s1", "u1", "note.txt", b"Hello Athena!", idempotency_key="k1")
    )
    assert f_replay.id == f_txt.id

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.upload_file("s1", "u1", "note.txt", b"Different!", idempotency_key="k1")
        )
    assert exc.value.status_code == 409

    # Upload PDF (uses parser with 2 args returning str) & binary (no extraction) & failing parser
    f_pdf = asyncio.run(svc.upload_file("s1", "u1", "doc.pdf", b"%PDF"))
    assert f_pdf.extraction_status == "ready"
    parser.parse.assert_called_with("doc.pdf", b"%PDF")

    # Verify real DocumentParserService integration on HTML upload
    svc_real_parser = SessionFileService(file_repo, sess_repo, storage)
    f_html = asyncio.run(svc_real_parser.upload_file("s1", "u1", "page.html", b"<h1>Hi</h1>"))
    assert f_html.extraction_status == "ready"
    html_text = asyncio.run(svc_real_parser.read_text("s1", "u1", f_html.id))
    assert "Hi" in html_text.content and html_text.source_kind == "extracted_document"

    f_bin = asyncio.run(svc.upload_file("s1", "u1", "img.png", b"\x89PNG", mime_type="image/png"))
    assert f_bin.extraction_status == "none"

    parser.parse.side_effect = RuntimeError("bad pdf")
    f_fail = asyncio.run(svc.upload_file("s1", "u1", "bad.pdf", b"%PDF"))
    assert f_fail.extraction_status == "failed"

    # save_artifact
    art = asyncio.run(svc.save_artifact("s1", "u1", "tc_1", 0, "out.csv", b"a,b\n1,2"))
    assert art.source == "artifact"

    # list_files, get_file, download_file, open_preview
    listed = asyncio.run(svc.list_files("s1", "u1", limit=2))
    assert len(listed.items) == 2 and listed.next_after_file_id is not None
    assert asyncio.run(svc.get_file("s1", "u1", f_txt.id)).id == f_txt.id
    ent, raw = asyncio.run(svc.open_preview("s1", "u1", f_txt.id))
    assert raw == b"Hello Athena!"

    # read_text: extracted file returns source_kind='extracted_document'
    chunk1 = asyncio.run(svc.read_text("s1", "u1", f_txt.id, offset=0, limit_bytes=5))
    assert chunk1.content == "Hello" and chunk1.truncated is True and chunk1.source_kind == "extracted_document"
    chunk2 = asyncio.run(svc.read_text("s1", "u1", art.id, offset=0, limit_bytes=100))
    assert chunk2.source_kind == "raw_text" and chunk2.eof is True

    # delete_file & missing errors
    asyncio.run(svc.delete_file("s1", "u1", f_txt.id))
    with pytest.raises(DomainException):
        asyncio.run(svc.delete_file("s1", "u1", f_txt.id))
    with pytest.raises(DomainException):
        asyncio.run(svc.get_file("s1", "u1", "missing"))
    with pytest.raises(DomainException):
        asyncio.run(svc.read_text("s1", "u1", "missing"))


# ---------------------------------------------------------------------------
# SessionService tests
# ---------------------------------------------------------------------------


def test_session_service_crud_and_project_checks() -> None:
    sessions: dict[str, SessionEntity] = {}
    sess_repo = MagicMock()

    async def _ins(e: SessionEntity) -> None:
        sessions[e.id] = e

    sess_repo.insert = AsyncMock(side_effect=_ins)
    sess_repo.update_entity = AsyncMock(side_effect=_ins)
    sess_repo.select_visible = AsyncMock(side_effect=lambda oid, sid: sessions.get(sid))
    sess_repo.list_by_owner = AsyncMock(side_effect=lambda oid, **kw: list(sessions.values()))
    sess_repo.count_by_owner = AsyncMock(side_effect=lambda oid, **kw: len(sessions))
    sess_repo.soft_delete = AsyncMock(side_effect=lambda oid, sid, ts: sessions.pop(sid, None) is not None)

    proj_repo = MagicMock()
    proj_repo.select_visible = AsyncMock(
        side_effect=lambda oid, pid: SimpleNamespace(id=pid) if pid == "proj_1" else None
    )

    svc = SessionService(sess_repo, proj_repo)

    # Bad project
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.create_session("u1", CreateSessionRequest(project_id="proj_missing")))
    assert exc.value.code == "project_not_found"

    # Default title & user title
    s1 = asyncio.run(svc.create_session("u1", CreateSessionRequest(project_id="proj_1")))
    assert s1.title == "新对话" and s1.title_source == "default"
    s2 = asyncio.run(svc.create_session("u1", CreateSessionRequest(title="  My Chat  ")))
    assert s2.title == "My Chat" and s2.title_source == "user"

    # list & get
    listed = asyncio.run(svc.list_sessions("u1", q="My"))
    assert listed.total == 2
    assert asyncio.run(svc.get_session("u1", s1.id)).id == s1.id
    with pytest.raises(DomainException):
        asyncio.run(svc.get_session("u1", "sess_none"))

    # update_session
    upd = asyncio.run(
        svc.update_session("u1", s1.id, UpdateSessionRequest(title="Renamed", project_id=None))
    )
    assert upd.title == "Renamed" and upd.project_id is None

    with pytest.raises(DomainException):
        asyncio.run(
            svc.update_session("u1", s1.id, UpdateSessionRequest(project_id="proj_bad"))
        )

    # delete_session
    asyncio.run(svc.delete_session("u1", s1.id))
    with pytest.raises(DomainException):
        asyncio.run(svc.delete_session("u1", s1.id))


# ---------------------------------------------------------------------------
# AuthService tests
# ---------------------------------------------------------------------------


def test_auth_service_login_me_password_mock_and_feishu() -> None:
    hasher = Argon2PasswordHasher()
    now = _now()
    user_local = UserEntity(
        id="usr_1",
        email="alice@example.com",
        password_hash=hasher.hash_password("OldPass123456!"),
        display_name="Alice",
        status="active",
        role="super_admin",
        auth_provider="local",
        created_at=now,
        updated_at=now,
    )
    user_feishu = UserEntity(
        id="usr_2",
        email="bob@example.com",
        password_hash=None,
        display_name="Bob",
        status="active",
        role="member",
        auth_provider="feishu",
        external_id="ou_bob",
        created_at=now,
        updated_at=now,
    )
    users = {user_local.id: user_local, user_feishu.id: user_feishu}
    auth_sessions: dict[str, Any] = {}

    user_repo = MagicMock()
    user_repo.select_by_id = AsyncMock(side_effect=lambda uid: users.get(uid))
    user_repo.select_by_email = AsyncMock(
        side_effect=lambda email: next((u for u in users.values() if u.email == email), None)
    )
    user_repo.select_by_external_id = AsyncMock(
        side_effect=lambda ext: next((u for u in users.values() if u.external_id == ext), None)
    )
    user_repo.list_users = AsyncMock(return_value=[user_local, user_feishu])
    user_repo.upsert = AsyncMock()

    sess_repo = MagicMock()

    async def _ins_asess(e: Any) -> None:
        auth_sessions[e.token_hash] = e

    sess_repo.insert = AsyncMock(side_effect=_ins_asess)
    sess_repo.select_active_by_token_hash = AsyncMock(
        side_effect=lambda th, now_ts: auth_sessions.get(th)
    )
    sess_repo.revoke_by_id = AsyncMock()
    sess_repo.revoke_all_for_user = AsyncMock()

    rate_limiter = MagicMock()
    rate_limiter.check_and_record = AsyncMock()
    rate_limiter.reset = AsyncMock()

    oauth_store = MagicMock()
    oauth_store.issue = AsyncMock(return_value="st_1")
    oauth_store.consume = AsyncMock(side_effect=lambda st: st == "st_1")

    feishu = MagicMock()
    feishu.is_enabled = True
    feishu.build_authorize_url.return_value = "https://feishu/auth?state=st_1"
    feishu.exchange_code_for_user = AsyncMock(return_value={"open_id": "ou_bob"})

    user_dept_repo = MagicMock()
    user_dept_repo.list_by_user_id = AsyncMock(
        return_value=[SimpleNamespace(department_id="dept_1", is_primary=True)]
    )
    dept_repo = MagicMock()
    dept_repo.select_by_id = AsyncMock(
        return_value=SimpleNamespace(id="dept_1", name="Eng", path="/dept_1")
    )
    scope_repo = MagicMock()
    scope_repo.list_by_user_id = AsyncMock(return_value=[SimpleNamespace(department_id="dept_1")])

    props = AthenaProperties(environment="development", auth_mock_enabled=True)
    svc = AuthService(
        props,
        user_repo,
        sess_repo,
        hasher,
        rate_limiter,
        oauth_store,
        feishu,
        user_department_repository=user_dept_repo,
        department_repository=dept_repo,
        dept_admin_scope_repository=scope_repo,
    )

    # providers
    prov = svc.providers()
    assert prov.local_login_enabled and prov.feishu_enabled and prov.mock_enabled

    # login success + authenticate + logout
    resp, tok = asyncio.run(
        svc.login(LoginRequest(email="Alice@Example.com", password="OldPass123456!"), "127.0.0.1")
    )
    assert resp.email == "alice@example.com" and len(resp.departments) == 1
    ctx = asyncio.run(svc.authenticate(tok))
    assert ctx is not None and ctx.user.id == "usr_1"
    assert asyncio.run(svc.authenticate("")) is None
    assert asyncio.run(svc.authenticate("invalid_tok")) is None

    # login wrong password
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.login(LoginRequest(email="alice@example.com", password="wrong"), "127.0.0.1"))
    assert exc.value.status_code == 401

    # get_me, update_me, change_password
    assert asyncio.run(svc.get_me(ctx)).id == "usr_1"
    upd = asyncio.run(svc.update_me(ctx, UpdateMeRequest(display_name="  Alice New  ")))
    assert upd.display_name == "Alice New"

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.change_password(
                ctx,
                ChangePasswordRequest(
                    current_password="WrongPassword1!", new_password="NewPassword1234!"
                ),
            )
        )
    assert exc.value.status_code == 401

    asyncio.run(
        svc.change_password(
            ctx,
            ChangePasswordRequest(
                current_password="OldPass123456!", new_password="NewPassword1234!"
            ),
        )
    )
    sess_repo.revoke_all_for_user.assert_awaited_once()

    # Non-local user cannot change password
    ctx_feishu = AuthContext(user=svc._to_auth_user(user_feishu), session_id="as_2")
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.change_password(
                ctx_feishu,
                ChangePasswordRequest(
                    current_password="OldPass123456!", new_password="NewPassword1234!"
                ),
            )
        )
    assert exc.value.code == "password_change_not_supported"

    # logout
    asyncio.run(svc.logout(ctx))
    sess_repo.revoke_by_id.assert_awaited_once()

    # mock users & mock login
    assert len(asyncio.run(svc.list_mock_users()).items) == 2
    m_user, m_tok = asyncio.run(svc.mock_login(MockLoginRequest(user_id="usr_2")))
    assert m_user.id == "usr_2" and m_tok

    # Feishu authorize & callback (valid, bad state, unprovisioned)
    assert "state=st_1" in asyncio.run(svc.feishu_authorize_url())
    f_tok = asyncio.run(svc.feishu_callback("code1", "st_1"))
    assert f_tok
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.feishu_callback("code1", "bad_state"))
    assert exc.value.code == "oauth_state_invalid"

    # auth_mock_enabled=False disables mock
    svc_prod = AuthService(
        AthenaProperties(auth_mock_enabled=False),
        user_repo,
        sess_repo,
        hasher,
        rate_limiter,
        oauth_store,
        None,
    )
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc_prod.list_mock_users())
    assert exc.value.status_code == 404
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc_prod.feishu_authorize_url())
    assert exc.value.code == "feishu_disabled"
