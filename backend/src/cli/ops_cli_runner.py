"""离线运维 CLI 入口（对应 com.athena.cli.OpsCliRunner）。"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from datetime import timedelta

from config.athena_properties import AthenaProperties
from config.database import DatabaseManager
from config.time_config import TimeConfig
from file.repository.session_file_repository import SessionFileRepository
from org.client.feishu_client import FeishuClient
from org.entity.user_entity import UserEntity
from org.repository.department_repository import DepartmentRepository
from org.repository.dept_admin_scope_repository import DeptAdminScopeRepository
from org.repository.user_department_repository import UserDepartmentRepository
from org.repository.user_repository import UserRepository
from org.service.org_service import OrgService
from security.crypto.argon2_password_hasher import Argon2PasswordHasher
from skill.repository.skill_execution_repository import SkillExecutionRepository
from skill.repository.skill_version_repository import SkillVersionRepository
from storage.object_storage_service import ObjectStorageService
from web.domain_exception import DomainException

from common.ids import Ids


class OpsCliRunner:
    """支持 bootstrap-super-admin、promote-admin、sync-feishu-org 与 file-maintenance 离线运维子命令。"""

    MIN_PASSWORD_LEN = 12
    MAX_PASSWORD_LEN = 128
    MIN_RETENTION_SECONDS = 86400
    MAX_PAGE_SIZE = 1000
    MAX_DELETE_BATCH_SIZE = 100
    FILE_OBJECT_PREFIXES: tuple[str, ...] = (
        "session-files/",
        "session-files-extracted/",
        "session-artifacts/",
        "skills/",
        "skill-logs/",
    )

    def __init__(self, properties: AthenaProperties) -> None:
        self._properties = properties

    async def bootstrap_super_admin(
        self,
        email: str,
        password: str,
        *,
        display_name: str = "Super Admin",
    ) -> int:
        norm_email = (email or "").strip().lower()
        if not norm_email or "@" not in norm_email:
            print("error: --email is required", file=sys.stderr)
            return 2
        if not password:
            print(
                "error: password is required via --password, --password-stdin, or ATHENA_SUPER_ADMIN_PASSWORD",
                file=sys.stderr,
            )
            return 2
        if len(password) < self.MIN_PASSWORD_LEN or len(password) > self.MAX_PASSWORD_LEN:
            print("password_invalid: must be 12..128 characters", file=sys.stderr)
            return 1
        db = DatabaseManager(self._properties.database)
        try:
            user_repository = UserRepository(db.session_factory)
            hasher = Argon2PasswordHasher()
            now = TimeConfig.utc_now()
            existing = await user_repository.select_by_email(norm_email)
            if existing is not None:
                if existing.auth_provider != "local":
                    print("admin_promotion_unavailable: non-local user", file=sys.stderr)
                    return 1
                existing.password_hash = hasher.hash_password(password)
                existing.role = "super_admin"
                existing.status = "active"
                if display_name.strip():
                    existing.display_name = display_name.strip()
                existing.updated_at = now
                await user_repository.upsert(existing)
                print(f"super_admin_reset user_id={existing.id} email={existing.email}")
            else:
                entity = UserEntity(
                    id=Ids.new_id("usr"),
                    email=norm_email,
                    password_hash=hasher.hash_password(password),
                    display_name=display_name.strip() or "Super Admin",
                    status="active",
                    role="super_admin",
                    auth_provider="local",
                    created_at=now,
                    updated_at=now,
                )
                await user_repository.upsert(entity)
                print(f"super_admin_created user_id={entity.id} email={entity.email}")
            return 0
        finally:
            await db.aclose()

    async def promote_admin(self, email: str | None = None, *, user_id: str | None = None) -> int:
        norm_email = (email or "").strip().lower()
        norm_uid = (user_id or "").strip()
        if not norm_email and not norm_uid:
            print("error: --email or --user-id is required", file=sys.stderr)
            return 2
        db = DatabaseManager(self._properties.database)
        try:
            user_repository = UserRepository(db.session_factory)
            user = (
                await user_repository.select_by_id(norm_uid)
                if norm_uid
                else await user_repository.select_by_email(norm_email)
            )
            if user is None or user.deleted_time is not None or user.status != "active":
                print(f"active user not found: {norm_uid or norm_email}", file=sys.stderr)
                return 1
            user.role = "super_admin"
            user.updated_at = TimeConfig.utc_now()
            await user_repository.upsert(user)
            print(f"admin_promoted user_id={user.id} email={user.email}")
            return 0
        finally:
            await db.aclose()

    async def sync_feishu_org(self) -> int:
        """离线触发飞书通讯录组织树原子同步（对应 OpsCliRunner.runSyncFeishuOrg）。"""
        db = DatabaseManager(self._properties.database)
        try:
            sessions = db.session_factory
            org_service = OrgService(
                DepartmentRepository(sessions),
                UserRepository(sessions),
                UserDepartmentRepository(sessions),
                DeptAdminScopeRepository(sessions),
                FeishuClient(self._properties),
            )
            try:
                summary = await org_service.sync_from_feishu()
            except DomainException as exc:
                print(exc.code, file=sys.stderr)
                return 1
            print(
                f"feishu_org_sync_completed "
                f"departments_upserted={getattr(summary, 'departments_upserted', 0)} "
                f"departments_archived={getattr(summary, 'departments_archived', 0)} "
                f"users_upserted={getattr(summary, 'users_upserted', 0)} "
                f"users_disabled={getattr(summary, 'users_disabled', 0)} "
                f"sessions_revoked={getattr(summary, 'sessions_revoked', 0)}"
            )
            return 0
        finally:
            await db.aclose()

    async def file_maintenance(
        self,
        *,
        execute: bool = False,
        confirm_all_writers_stopped: bool = False,
        retention_seconds: int = MIN_RETENTION_SECONDS,
        page_size: int = MAX_PAGE_SIZE,
        delete_batch_size: int = MAX_DELETE_BATCH_SIZE,
        prefixes: tuple[str, ...] | None = None,
    ) -> int:
        if execute and not confirm_all_writers_stopped:
            print("error: --execute requires --confirm-all-writers-stopped", file=sys.stderr)
            return 2
        if retention_seconds < self.MIN_RETENTION_SECONDS:
            print("file_maintenance_grace_period_invalid", file=sys.stderr)
            return 2
        if page_size < 1 or page_size > self.MAX_PAGE_SIZE:
            print("file_maintenance_page_size_invalid", file=sys.stderr)
            return 2
        if delete_batch_size < 1 or delete_batch_size > self.MAX_DELETE_BATCH_SIZE:
            print("file_maintenance_delete_batch_invalid", file=sys.stderr)
            return 2

        db = DatabaseManager(self._properties.database)
        try:
            file_repository = SessionFileRepository(db.session_factory)
            skill_version_repository = SkillVersionRepository(db.session_factory)
            skill_execution_repository = SkillExecutionRepository(db.session_factory)
            storage = ObjectStorageService(self._properties)
            if not storage.is_configured:
                print("storage not configured", file=sys.stderr)
                return 1

            cutoff = TimeConfig.utc_now() - timedelta(seconds=retention_seconds)
            # 汇总会话文件、Skill 包与 Skill 执行日志全部活跃对象引用，防止误删非孤儿对象
            referenced = set(await file_repository.list_all_object_keys())
            referenced.update(await skill_version_repository.list_all_object_keys())
            referenced.update(await skill_execution_repository.list_all_object_keys())
            counters = {
                "examined": 0,
                "candidates": 0,
                "referenced": 0,
                "eligible": 0,
                "deleted": 0,
                "failed": 0,
            }
            pending_deletes: list[str] = []

            for prefix in prefixes or self.FILE_OBJECT_PREFIXES:
                stored = await storage.list_prefix(prefix)
                for obj in stored:
                    counters["examined"] += 1
                    last_mod = getattr(obj, "last_modified", None)
                    if last_mod is not None and last_mod > cutoff:
                        continue
                    counters["candidates"] += 1
                    if obj.object_key in referenced:
                        counters["referenced"] += 1
                        continue
                    counters["eligible"] += 1
                    if execute:
                        pending_deletes.append(obj.object_key)
                        if len(pending_deletes) >= delete_batch_size:
                            await self._delete_batch(storage, pending_deletes, counters)
                            pending_deletes.clear()

            if execute and pending_deletes:
                await self._delete_batch(storage, pending_deletes, counters)
                pending_deletes.clear()

            summary = {
                "mode": "execute" if execute else "dry-run",
                "examined_count": counters["examined"],
                "candidate_count": counters["candidates"],
                "referenced_count": counters["referenced"],
                "eligible_count": counters["eligible"],
                "deleted_count": counters["deleted"],
                "failed_count": counters["failed"],
            }
            print(json.dumps(summary, ensure_ascii=False))
            return 1 if counters["failed"] > 0 else 0
        finally:
            await db.aclose()

    @staticmethod
    async def _delete_batch(
        storage: ObjectStorageService,
        keys: list[str],
        counters: dict[str, int],
    ) -> None:
        for key in keys:
            try:
                await storage.delete_object(key)
                counters["deleted"] += 1
            except Exception:
                counters["failed"] += 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="athena-cli")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_boot = sub.add_parser("bootstrap-super-admin")
    p_boot.add_argument("--email", required=True)
    p_boot.add_argument("--password", default=None)
    p_boot.add_argument("--password-stdin", action="store_true")
    p_boot.add_argument("--display-name", default="Super Admin")

    p_prom = sub.add_parser("promote-admin")
    p_prom.add_argument("--email", default=None)
    p_prom.add_argument("--user-id", default=None)

    sub.add_parser("sync-feishu-org")

    p_fm = sub.add_parser("file-maintenance")
    p_fm.add_argument("--dry-run", action="store_true")
    p_fm.add_argument("--execute", action="store_true")
    p_fm.add_argument("--confirm-all-writers-stopped", action="store_true")
    p_fm.add_argument(
        "--retention-seconds", type=int, default=OpsCliRunner.MIN_RETENTION_SECONDS
    )
    p_fm.add_argument("--page-size", type=int, default=OpsCliRunner.MAX_PAGE_SIZE)
    p_fm.add_argument(
        "--delete-batch-size", type=int, default=OpsCliRunner.MAX_DELETE_BATCH_SIZE
    )
    p_fm.add_argument("--prefix", default=None)
    return parser


def _resolve_password(args: argparse.Namespace) -> str:
    if args.password_stdin:
        return sys.stdin.readline().rstrip("\r\n")
    if args.password is not None:
        return str(args.password)
    return os.environ.get("ATHENA_SUPER_ADMIN_PASSWORD", "")


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    runner = OpsCliRunner(AthenaProperties.from_environment())
    if args.cmd == "bootstrap-super-admin":
        password = _resolve_password(args)
        return asyncio.run(
            runner.bootstrap_super_admin(args.email, password, display_name=args.display_name)
        )
    if args.cmd == "promote-admin":
        return asyncio.run(runner.promote_admin(args.email, user_id=args.user_id))
    if args.cmd == "sync-feishu-org":
        return asyncio.run(runner.sync_feishu_org())
    if args.cmd == "file-maintenance":
        prefixes = (args.prefix,) if args.prefix else None
        return asyncio.run(
            runner.file_maintenance(
                execute=bool(args.execute) and not bool(args.dry_run),
                confirm_all_writers_stopped=bool(args.confirm_all_writers_stopped),
                retention_seconds=args.retention_seconds,
                page_size=args.page_size,
                delete_batch_size=args.delete_batch_size,
                prefixes=prefixes,
            )
        )
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
