"""Unit tests for ObjectStorageService, OpsCliRunner, and SecretCipher."""

from __future__ import annotations

import asyncio
import base64
import io
import json
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from cli.ops_cli_runner import OpsCliRunner, _resolve_password, build_parser, main as cli_main
from common.secret_cipher_exception import SecretCipherException
from common.secret_purpose import SecretPurpose
from config.athena_properties import AthenaProperties, StorageProperties
from minio.error import S3Error
from security.crypto.secret_cipher import SecretCipher
from storage.object_storage_service import ObjectStorageService, StoredObjectInfo
from web.domain_exception import DomainException


# ---------------------------------------------------------------------------
# ObjectStorageService tests
# ---------------------------------------------------------------------------


def _make_storage_props(configured: bool = True) -> AthenaProperties:
    if configured:
        return AthenaProperties(
            storage=StorageProperties(
                endpoint="localhost:9000",
                access_key="minio",
                secret_key="minio123",
                bucket="athena",
                secure=False,
            )
        )
    return AthenaProperties(
        storage=StorageProperties(
            endpoint="",
            access_key="",
            secret_key="",
            bucket="",
            secure=False,
        )
    )


def _s3_error(code: str) -> S3Error:
    return S3Error(
        code=code,
        message="err",
        resource="/bucket/key",
        request_id="req1",
        host_id="host1",
        response=MagicMock(),
    )


class _FakeMinioResponse:
    def __init__(self, data: bytes) -> None:
        self._buf = io.BytesIO(data)
        self.closed = False
        self.released = False

    def read(self, amt: int | None = None) -> bytes:
        return self._buf.read() if amt is None else self._buf.read(amt)

    def close(self) -> None:
        self.closed = True

    def release_conn(self) -> None:
        self.released = True


def test_object_storage_unconfigured() -> None:
    svc = ObjectStorageService(_make_storage_props(False))
    assert svc.is_configured is False
    assert asyncio.run(svc.bucket_ready()) is False

    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.put_bytes("session-files/a.txt", b"hi"))
    assert exc.value.status_code == 503
    assert exc.value.code == "file_storage_unavailable"


def test_object_storage_put_get_delete_list_and_errors() -> None:
    fake_client = MagicMock()
    with patch("storage.object_storage_service.Minio", return_value=fake_client):
        svc = ObjectStorageService(_make_storage_props(True))

    assert svc.is_configured is True

    # Invalid keys
    for bad_key in ["", "   ", "../session-files/a", "session-files/../a", "other/a.txt"]:
        with pytest.raises(DomainException) as exc:
            asyncio.run(svc.put_bytes(bad_key, b"x"))
        assert exc.value.status_code == 422
        assert exc.value.code == "storage_key_invalid"

    # put_bytes success (strips leading slash)
    asyncio.run(svc.put_bytes("/session-files/a.txt", b"hello", "text/plain"))
    fake_client.put_object.assert_called_once()
    assert fake_client.put_object.call_args.args[1] == "session-files/a.txt"

    # put_bytes failure -> 503
    fake_client.put_object.side_effect = RuntimeError("boom")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.put_bytes("session-files/a.txt", b"hello"))
    assert exc.value.status_code == 503
    fake_client.put_object.side_effect = None

    # get_bytes success (full and within max_bytes)
    resp1 = _FakeMinioResponse(b"hello")
    fake_client.get_object.return_value = resp1
    assert asyncio.run(svc.get_bytes("session-files/a.txt")) == b"hello"
    assert resp1.closed and resp1.released

    resp2 = _FakeMinioResponse(b"hello")
    fake_client.get_object.return_value = resp2
    assert asyncio.run(svc.get_bytes("session-files/a.txt", max_bytes=5)) == b"hello"
    assert resp2.closed and resp2.released

    # get_bytes exceeds max_bytes -> 422 file_too_large
    resp3 = _FakeMinioResponse(b"hello world")
    fake_client.get_object.return_value = resp3
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_bytes("session-files/a.txt", max_bytes=5))
    assert exc.value.status_code == 422
    assert exc.value.code == "file_too_large"
    assert resp3.closed and resp3.released

    # get_bytes S3Error NoSuchKey -> 404
    fake_client.get_object.side_effect = _s3_error("NoSuchKey")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_bytes("session-files/missing.txt"))
    assert exc.value.status_code == 404
    assert exc.value.code == "file_not_found"

    # get_bytes other S3Error -> 503
    fake_client.get_object.side_effect = _s3_error("AccessDenied")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_bytes("session-files/denied.txt"))
    assert exc.value.status_code == 503

    # get_bytes generic error -> 503
    fake_client.get_object.side_effect = RuntimeError("net")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_bytes("session-files/err.txt"))
    assert exc.value.status_code == 503
    fake_client.get_object.side_effect = None

    # delete_object success
    asyncio.run(svc.delete_object("knowledge/doc.pdf"))
    fake_client.remove_object.assert_called_once_with("athena", "knowledge/doc.pdf")

    # delete_object NoSuchKey ignored
    fake_client.remove_object.side_effect = _s3_error("NoSuchObject")
    asyncio.run(svc.delete_object("knowledge/missing.pdf"))

    # delete_object other S3Error -> 503
    fake_client.remove_object.side_effect = _s3_error("InternalError")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_object("knowledge/fail.pdf"))
    assert exc.value.status_code == 503

    # delete_object generic error -> 503
    fake_client.remove_object.side_effect = RuntimeError("boom")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_object("knowledge/fail2.pdf"))
    assert exc.value.status_code == 503
    fake_client.remove_object.side_effect = None

    # list_prefix invalid prefix
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_prefix("unknown/"))
    assert exc.value.status_code == 422

    # list_prefix success
    now = datetime.now(timezone.utc)
    fake_client.list_objects.return_value = [
        SimpleNamespace(object_name="skills/s1.zip", size=123, last_modified=now),
        SimpleNamespace(object_name="skills/s2.zip", size=None, last_modified=None),
    ]
    items = asyncio.run(svc.list_prefix("skills/"))
    assert items == [
        StoredObjectInfo("skills/s1.zip", 123, now),
        StoredObjectInfo("skills/s2.zip", 0, None),
    ]

    # list_prefix error -> 503
    fake_client.list_objects.side_effect = RuntimeError("list err")
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.list_prefix("skills/"))
    assert exc.value.status_code == 503
    fake_client.list_objects.side_effect = None

    # bucket_ready True / False / exception
    fake_client.bucket_exists.return_value = True
    assert asyncio.run(svc.bucket_ready()) is True
    fake_client.bucket_exists.return_value = False
    assert asyncio.run(svc.bucket_ready()) is False
    fake_client.bucket_exists.side_effect = RuntimeError("down")
    assert asyncio.run(svc.bucket_ready()) is False


# ---------------------------------------------------------------------------
# SecretCipher tests
# ---------------------------------------------------------------------------


def test_secret_cipher_validation_and_roundtrip(monkeypatch: pytest.MonkeyPatch) -> None:
    raw_key = b"k" * 32
    b64_key = base64.b64encode(raw_key).decode("ascii")

    # __init__ validation
    with pytest.raises(SecretCipherException):
        SecretCipher(b"short", 1)
    with pytest.raises(SecretCipherException):
        SecretCipher(raw_key, 0)

    # from_encoded_key validation
    with pytest.raises(SecretCipherException):
        SecretCipher.from_encoded_key("", 1)
    with pytest.raises(SecretCipherException):
        SecretCipher.from_encoded_key(None, 1)
    with pytest.raises(SecretCipherException):
        SecretCipher.from_encoded_key(b64_key, 0)
    with pytest.raises(SecretCipherException):
        SecretCipher.from_encoded_key("not-valid-base64!!!", 1)

    # from_environment
    monkeypatch.delenv("ATHENA_MCP_SECRET_KEY", raising=False)
    with pytest.raises(SecretCipherException):
        SecretCipher.from_environment()

    monkeypatch.setenv("ATHENA_MCP_SECRET_KEY", b64_key)
    monkeypatch.setenv("ATHENA_MCP_SECRET_KEY_VERSION", "bad")
    with pytest.raises(SecretCipherException):
        SecretCipher.from_environment()

    monkeypatch.setenv("ATHENA_MCP_SECRET_KEY_VERSION", " ")
    cipher_default = SecretCipher.from_environment()
    assert cipher_default.key_version == 1

    monkeypatch.setenv("ATHENA_MCP_SECRET_KEY_VERSION", "3")
    cipher = SecretCipher.from_environment()
    assert cipher.key_version == 3

    # seal & open happy path
    sealed = cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, {"api_key": "sk-123"})
    assert sealed.key_version == 3
    opened = cipher.open(
        "owner-1", SecretPurpose.LLM_API_KEY, sealed.ciphertext, sealed.nonce, sealed.key_version
    )
    assert opened == {"api_key": "sk-123"}

    # seal invalid arguments
    with pytest.raises(SecretCipherException):
        cipher.seal("", SecretPurpose.LLM_API_KEY, {"a": "b"})
    with pytest.raises(SecretCipherException):
        cipher.seal("owner-1", None, {"a": "b"})  # type: ignore[arg-type]
    with pytest.raises(SecretCipherException):
        cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, None)  # type: ignore[arg-type]
    with pytest.raises(SecretCipherException):
        cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, {"a\x00": "b"})
    with pytest.raises(SecretCipherException):
        cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, {"a": "b\x00"})
    with pytest.raises(SecretCipherException):
        cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, {"big": "x" * (16 * 1024 + 1)})

    # open invalid arguments / wrong version / wrong nonce / wrong aad / tampered ciphertext
    with pytest.raises(SecretCipherException):
        cipher.open("", SecretPurpose.LLM_API_KEY, sealed.ciphertext, sealed.nonce, 3)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.LLM_API_KEY, sealed.ciphertext, sealed.nonce, 2)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.LLM_API_KEY, sealed.ciphertext, b"short", 3)
    with pytest.raises(SecretCipherException):
        cipher.open("other-owner", SecretPurpose.LLM_API_KEY, sealed.ciphertext, sealed.nonce, 3)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.HTTP_HEADERS, sealed.ciphertext, sealed.nonce, 3)

    # open non-dict JSON or non-str values or oversized plaintext
    nonce = b"\x01" * 12
    aad = cipher._associated_data("owner-1", SecretPurpose.LLM_API_KEY, 3)
    ct_list = cipher._aesgcm.encrypt(nonce, b"[1,2,3]", aad)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.LLM_API_KEY, ct_list, nonce, 3)

    ct_int_val = cipher._aesgcm.encrypt(nonce, b'{"k": 1}', aad)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.LLM_API_KEY, ct_int_val, nonce, 3)

    ct_big = cipher._aesgcm.encrypt(nonce, b"x" * (16 * 1024 + 10), aad)
    with pytest.raises(SecretCipherException):
        cipher.open("owner-1", SecretPurpose.LLM_API_KEY, ct_big, nonce, 3)

    # encrypt exception branch
    fake_gcm = MagicMock()
    fake_gcm.encrypt.side_effect = RuntimeError("enc fail")
    with patch.object(cipher, "_aesgcm", fake_gcm):
        with pytest.raises(SecretCipherException):
            cipher.seal("owner-1", SecretPurpose.LLM_API_KEY, {"a": "b"})


# ---------------------------------------------------------------------------
# OpsCliRunner tests
# ---------------------------------------------------------------------------


class _FakeDb:
    def __init__(self, _cfg: Any = None) -> None:
        self.session_factory = MagicMock()
        self.closed = False

    async def aclose(self) -> None:
        self.closed = True


def test_ops_cli_bootstrap_super_admin(capsys: pytest.CaptureFixture[str]) -> None:
    runner = OpsCliRunner(AthenaProperties())

    # Validation failures
    assert asyncio.run(runner.bootstrap_super_admin("invalid", "Pass123456789!")) == 2
    assert asyncio.run(runner.bootstrap_super_admin("a@b.com", "")) == 2
    assert asyncio.run(runner.bootstrap_super_admin("a@b.com", "short")) == 1
    assert asyncio.run(runner.bootstrap_super_admin("a@b.com", "x" * 129)) == 1

    # Create new user
    fake_repo = MagicMock()
    fake_repo.select_by_email = AsyncMock(return_value=None)
    fake_repo.upsert = AsyncMock()
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.UserRepository", return_value=fake_repo),
    ):
        rc = asyncio.run(runner.bootstrap_super_admin("Admin@Example.com", "StrongPass1234!"))
    assert rc == 0
    assert "super_admin_created" in capsys.readouterr().out
    fake_repo.upsert.assert_awaited_once()

    # Reset existing local user
    existing_local = SimpleNamespace(
        id="usr_1",
        email="admin@example.com",
        auth_provider="local",
        password_hash="",
        role="user",
        status="disabled",
        display_name="Old",
        updated_at=None,
    )
    fake_repo.select_by_email = AsyncMock(return_value=existing_local)
    fake_repo.upsert = AsyncMock()
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.UserRepository", return_value=fake_repo),
    ):
        rc = asyncio.run(
            runner.bootstrap_super_admin("admin@example.com", "StrongPass1234!", display_name="New Name")
        )
    assert rc == 0
    assert existing_local.role == "super_admin"
    assert existing_local.status == "active"
    assert existing_local.display_name == "New Name"
    assert "super_admin_reset" in capsys.readouterr().out

    # Reject non-local user
    existing_feishu = SimpleNamespace(id="usr_2", email="f@example.com", auth_provider="feishu")
    fake_repo.select_by_email = AsyncMock(return_value=existing_feishu)
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.UserRepository", return_value=fake_repo),
    ):
        rc = asyncio.run(runner.bootstrap_super_admin("f@example.com", "StrongPass1234!"))
    assert rc == 1
    assert "admin_promotion_unavailable" in capsys.readouterr().err


def test_ops_cli_promote_admin(capsys: pytest.CaptureFixture[str]) -> None:
    runner = OpsCliRunner(AthenaProperties())
    assert asyncio.run(runner.promote_admin()) == 2

    fake_repo = MagicMock()
    # Not found
    fake_repo.select_by_email = AsyncMock(return_value=None)
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.UserRepository", return_value=fake_repo),
    ):
        assert asyncio.run(runner.promote_admin(email="x@y.com")) == 1

    # Found by user_id and promoted
    user = SimpleNamespace(
        id="usr_9",
        email="u@y.com",
        status="active",
        deleted_time=None,
        role="user",
        updated_at=None,
    )
    fake_repo.select_by_id = AsyncMock(return_value=user)
    fake_repo.upsert = AsyncMock()
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.UserRepository", return_value=fake_repo),
    ):
        assert asyncio.run(runner.promote_admin(user_id="usr_9")) == 0
    assert user.role == "super_admin"
    assert "admin_promoted" in capsys.readouterr().out


def test_ops_cli_sync_feishu_org(capsys: pytest.CaptureFixture[str]) -> None:
    runner = OpsCliRunner(AthenaProperties())
    summary = SimpleNamespace(
        departments_upserted=2,
        departments_archived=1,
        users_upserted=3,
        users_disabled=0,
        sessions_revoked=1,
    )
    fake_org = MagicMock()
    fake_org.sync_from_feishu = AsyncMock(return_value=summary)
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.OrgService", return_value=fake_org),
    ):
        assert asyncio.run(runner.sync_feishu_org()) == 0
    assert "feishu_org_sync_completed" in capsys.readouterr().out

    fake_org.sync_from_feishu = AsyncMock(side_effect=DomainException(400, "feishu_disabled"))
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.OrgService", return_value=fake_org),
    ):
        assert asyncio.run(runner.sync_feishu_org()) == 1
    assert "feishu_disabled" in capsys.readouterr().err


def test_ops_cli_file_maintenance(capsys: pytest.CaptureFixture[str]) -> None:
    runner = OpsCliRunner(AthenaProperties())

    # Guard checks
    assert asyncio.run(runner.file_maintenance(execute=True, confirm_all_writers_stopped=False)) == 2
    assert asyncio.run(runner.file_maintenance(retention_seconds=100)) == 2
    assert asyncio.run(runner.file_maintenance(page_size=0)) == 2
    assert asyncio.run(runner.file_maintenance(delete_batch_size=0)) == 2

    # Storage unconfigured -> 1
    unconfigured_storage = MagicMock(is_configured=False)
    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.ObjectStorageService", return_value=unconfigured_storage),
    ):
        assert asyncio.run(runner.file_maintenance()) == 1

    # Dry-run and execute with batching and failure
    now = datetime.now(timezone.utc)
    old = now - timedelta(days=3)
    recent = now - timedelta(minutes=5)

    objects = [
        StoredObjectInfo("session-files/recent.txt", 10, recent),
        StoredObjectInfo("session-files/ref.txt", 10, old),
        StoredObjectInfo("session-files/orphan1.txt", 10, old),
        StoredObjectInfo("session-files/orphan2.txt", 10, old),
        StoredObjectInfo("session-files/orphan_fail.txt", 10, old),
    ]
    fake_file_repo = MagicMock()
    fake_file_repo.list_all_object_keys = AsyncMock(return_value={"session-files/ref.txt"})
    fake_skill_ver_repo = MagicMock()
    fake_skill_ver_repo.list_all_object_keys = AsyncMock(return_value={"skills/s1/v1/package.zip"})
    fake_skill_exe_repo = MagicMock()
    fake_skill_exe_repo.list_all_object_keys = AsyncMock(return_value={"skill-logs/c1.log"})

    fake_storage = MagicMock(is_configured=True)
    fake_storage.list_prefix = AsyncMock(return_value=objects)

    async def _delete(key: str) -> None:
        if "fail" in key:
            raise RuntimeError("del err")

    fake_storage.delete_object = AsyncMock(side_effect=_delete)

    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.SessionFileRepository", return_value=fake_file_repo),
        patch("cli.ops_cli_runner.SkillVersionRepository", return_value=fake_skill_ver_repo),
        patch("cli.ops_cli_runner.SkillExecutionRepository", return_value=fake_skill_exe_repo),
        patch("cli.ops_cli_runner.ObjectStorageService", return_value=fake_storage),
    ):
        rc_dry = asyncio.run(runner.file_maintenance(prefixes=("session-files/",)))
    assert rc_dry == 0
    dry_out = json.loads(capsys.readouterr().out)
    assert dry_out["mode"] == "dry-run"
    assert dry_out["examined_count"] == 5
    assert dry_out["candidate_count"] == 4
    assert dry_out["referenced_count"] == 1
    assert dry_out["eligible_count"] == 3
    assert dry_out["deleted_count"] == 0

    with (
        patch("cli.ops_cli_runner.DatabaseManager", _FakeDb),
        patch("cli.ops_cli_runner.SessionFileRepository", return_value=fake_file_repo),
        patch("cli.ops_cli_runner.SkillVersionRepository", return_value=fake_skill_ver_repo),
        patch("cli.ops_cli_runner.SkillExecutionRepository", return_value=fake_skill_exe_repo),
        patch("cli.ops_cli_runner.ObjectStorageService", return_value=fake_storage),
    ):
        rc_exec = asyncio.run(
            runner.file_maintenance(
                execute=True,
                confirm_all_writers_stopped=True,
                delete_batch_size=2,
                prefixes=("session-files/",),
            )
        )
    assert rc_exec == 1
    exec_out = json.loads(capsys.readouterr().out)
    assert exec_out["mode"] == "execute"
    assert exec_out["deleted_count"] == 2
    assert exec_out["failed_count"] == 1


def test_ops_cli_parser_and_main(monkeypatch: pytest.MonkeyPatch) -> None:
    parser = build_parser()
    args = parser.parse_args(["bootstrap-super-admin", "--email", "a@b.com", "--password", "pw"])
    assert _resolve_password(args) == "pw"

    args_stdin = parser.parse_args(["bootstrap-super-admin", "--email", "a@b.com", "--password-stdin"])
    monkeypatch.setattr("sys.stdin", io.StringIO("stdin-secret\n"))
    assert _resolve_password(args_stdin) == "stdin-secret"

    args_env = parser.parse_args(["bootstrap-super-admin", "--email", "a@b.com"])
    monkeypatch.setenv("ATHENA_SUPER_ADMIN_PASSWORD", "env-secret")
    assert _resolve_password(args_env) == "env-secret"

    with (
        patch.object(OpsCliRunner, "bootstrap_super_admin", AsyncMock(return_value=0)) as m_boot,
        patch.object(OpsCliRunner, "promote_admin", AsyncMock(return_value=0)) as m_prom,
        patch.object(OpsCliRunner, "sync_feishu_org", AsyncMock(return_value=0)) as m_sync,
        patch.object(OpsCliRunner, "file_maintenance", AsyncMock(return_value=0)) as m_fm,
    ):
        assert cli_main(["bootstrap-super-admin", "--email", "a@b.com", "--password", "pw"]) == 0
        m_boot.assert_awaited_once()
        assert cli_main(["promote-admin", "--email", "a@b.com"]) == 0
        m_prom.assert_awaited_once()
        assert cli_main(["sync-feishu-org"]) == 0
        m_sync.assert_awaited_once()
        assert cli_main(["file-maintenance", "--dry-run", "--prefix", "session-files/"]) == 0
        m_fm.assert_awaited_once()
