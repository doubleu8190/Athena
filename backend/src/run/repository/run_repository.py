"""Run 与事件/工具调用/推理轮次异步 Repository 集合（对应 com.athena.run.repository.*）。"""

from __future__ import annotations

from collections.abc import Sequence
from datetime import timedelta

from config.time_config import TimeConfig
from message.entity.conversation_message_entity import ConversationMessageEntity
from session.entity.session_entity import SessionEntity
from sqlalchemy import func, select, update
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from run.entity.run_entity import RunEntity
from run.entity.run_event_entity import RunEventEntity
from run.entity.run_reasoning_round_entity import (
    RunInputRequestEntity,
    RunReasoningRoundEntity,
    RunRequestEntity,
    SessionContextSummaryEntity,
)
from run.entity.run_tool_call_entity import RunToolCallEntity


class RunRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: RunEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def insert_submission(
        self,
        sess: SessionEntity,
        message: ConversationMessageEntity,
        run: RunEntity,
        run_request: RunRequestEntity,
    ) -> None:
        """同事务写入会话序号、Run、用户消息与幂等键，保证双向延迟外键在 COMMIT 时一致。"""
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(sess)
                session.add(run)
                await session.flush()
                session.add(message)
                session.add(run_request)

    async def select_by_id(self, run_id: str) -> RunEntity | None:
        async with self._sessions() as session:
            return await session.get(RunEntity, run_id)

    async def select_by_id_session_owner(
        self, run_id: str, session_id: str, owner_id: str
    ) -> RunEntity | None:
        async with self._sessions() as session:
            stmt = select(RunEntity).where(
                RunEntity.id == run_id,
                RunEntity.session_id == session_id,
                RunEntity.owner_id == owner_id,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def list_by_session(
        self, session_id: str, owner_id: str, *, limit: int = 20
    ) -> list[RunEntity]:
        async with self._sessions() as session:
            stmt = (
                select(RunEntity)
                .where(
                    RunEntity.session_id == session_id,
                    RunEntity.owner_id == owner_id,
                    RunEntity.depth == 0,
                )
                .order_by(RunEntity.created_at.desc())
                .limit(limit)
            )
            return list((await session.execute(stmt)).scalars().all())

    async def list_by_parent_run_id(self, parent_run_id: str) -> list[RunEntity]:
        async with self._sessions() as session:
            stmt = (
                select(RunEntity)
                .where(RunEntity.parent_run_id == parent_run_id)
                .order_by(RunEntity.created_at.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def claim_next_queued(self, worker_id: str, lease_seconds: int) -> RunEntity | None:
        from datetime import timedelta

        now = TimeConfig.utc_now()
        async with self._sessions() as session:
            async with session.begin():
                stmt = (
                    select(RunEntity)
                    .where(RunEntity.status == "queued")
                    .order_by(RunEntity.queued_at.asc())
                    .limit(1)
                    .with_for_update(skip_locked=True)
                )
                row = (await session.execute(stmt)).scalar_one_or_none()
                if row is None:
                    return None
                row.status = "running"
                row.worker_id = worker_id
                row.execution_epoch += 1
                row.lease_expires_at = now + timedelta(seconds=lease_seconds)
                row.first_started_at = row.first_started_at or now
                row.updated_at = now
                return row

    async def renew_lease(self, run_id: str, worker_id: str, lease_seconds: int) -> bool:
        now = TimeConfig.utc_now()
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(RunEntity)
                    .where(
                        RunEntity.id == run_id,
                        RunEntity.status == "running",
                        RunEntity.worker_id == worker_id,
                    )
                    .values(
                        lease_expires_at=now + timedelta(seconds=lease_seconds),
                        updated_at=now,
                    )
                )
                return int(getattr(res, "rowcount", 0) or 0) > 0

    async def reclaim_expired_leases(self) -> int:
        """回收租约已过期的僵尸 running Run，将其重新放回 queued 等待重试。"""
        now = TimeConfig.utc_now()
        async with self._sessions() as session:
            async with session.begin():
                res = await session.execute(
                    update(RunEntity)
                    .where(
                        RunEntity.status == "running",
                        RunEntity.lease_expires_at.is_not(None),
                        RunEntity.lease_expires_at < now,
                    )
                    .values(
                        status="queued",
                        worker_id=None,
                        lease_expires_at=None,
                        queued_at=now,
                        updated_at=now,
                    )
                )
                return int(getattr(res, "rowcount", 0) or 0)

    async def update_entity(self, entity: RunEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)


class RunEventRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def append(self, entity: RunEventEntity) -> int:
        async with self._sessions() as session:
            async with session.begin():
                max_seq = (
                    await session.execute(
                        select(func.coalesce(func.max(RunEventEntity.sequence), 0)).where(
                            RunEventEntity.run_id == entity.run_id
                        )
                    )
                ).scalar_one()
                entity.sequence = int(max_seq) + 1
                session.add(entity)
                return entity.sequence

    async def list_after_sequence(
        self, run_id: str, *, after_sequence: int = 0, limit: int = 50
    ) -> list[RunEventEntity]:
        return await self.list_after(run_id, after_sequence=after_sequence, limit=limit)

    async def list_after(
        self, run_id: str, *, after_sequence: int = 0, limit: int = 50
    ) -> list[RunEventEntity]:
        async with self._sessions() as session:
            stmt = (
                select(RunEventEntity)
                .where(
                    RunEventEntity.run_id == run_id,
                    RunEventEntity.sequence > after_sequence,
                )
                .order_by(RunEventEntity.sequence.asc())
                .limit(limit)
            )
            return list((await session.execute(stmt)).scalars().all())


class RunToolCallRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: RunToolCallEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def list_by_run(self, run_id: str) -> list[RunToolCallEntity]:
        async with self._sessions() as session:
            stmt = (
                select(RunToolCallEntity)
                .where(RunToolCallEntity.run_id == run_id)
                .order_by(RunToolCallEntity.ordinal.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def select_by_id(self, call_id: str) -> RunToolCallEntity | None:
        async with self._sessions() as session:
            return await session.get(RunToolCallEntity, call_id)

    async def update_entity(self, entity: RunToolCallEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)


class RunReasoningRepository:
    """按轮次持久化与分页查询主 Run 的 LLM 思考过程（对应 RunReasoningRepository.java）。"""

    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert_idempotent(self, run_id: str, round_no: int, text: str) -> bool:
        async with self._sessions() as session:
            async with session.begin():
                stmt = (
                    pg_insert(RunReasoningRoundEntity)
                    .values(
                        run_id=run_id,
                        round_no=round_no,
                        text=text,
                        created_at=TimeConfig.utc_now(),
                    )
                    .on_conflict_do_nothing(index_elements=["run_id", "round_no"])
                )
                res = await session.execute(stmt)
                return int(getattr(res, "rowcount", 0) or 0) > 0

    async def list_page(
        self, run_id: str, *, after_round: int = 0, limit: int = 8
    ) -> tuple[list[RunReasoningRoundEntity], int | None]:
        async with self._sessions() as session:
            stmt = (
                select(RunReasoningRoundEntity)
                .where(
                    RunReasoningRoundEntity.run_id == run_id,
                    RunReasoningRoundEntity.round_no > after_round,
                )
                .order_by(RunReasoningRoundEntity.round_no.asc())
                .limit(limit + 1)
            )
            rows = list((await session.execute(stmt)).scalars().all())
            has_more = len(rows) > limit
            page = rows[:limit]
            next_after = page[-1].round_no if has_more and page else None
            return page, next_after

    async def find_run_ids_with_reasoning(self, run_ids: Sequence[str]) -> set[str]:
        if not run_ids:
            return set()
        async with self._sessions() as session:
            stmt = (
                select(RunReasoningRoundEntity.run_id)
                .where(RunReasoningRoundEntity.run_id.in_(list(run_ids)))
                .distinct()
            )
            return set((await session.execute(stmt)).scalars().all())


class RunInputRequestRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: RunInputRequestEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_by_id(self, request_id: str) -> RunInputRequestEntity | None:
        async with self._sessions() as session:
            return await session.get(RunInputRequestEntity, request_id)

    async def list_by_run(self, run_id: str) -> list[RunInputRequestEntity]:
        async with self._sessions() as session:
            stmt = (
                select(RunInputRequestEntity)
                .where(RunInputRequestEntity.run_id == run_id)
                .order_by(RunInputRequestEntity.created_at.asc())
            )
            return list((await session.execute(stmt)).scalars().all())

    async def update_entity(self, entity: RunInputRequestEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.merge(entity)


class RunRequestRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def select_by_key(
        self, session_id: str, owner_id: str, request_id: str
    ) -> RunRequestEntity | None:
        async with self._sessions() as session:
            stmt = select(RunRequestEntity).where(
                RunRequestEntity.session_id == session_id,
                RunRequestEntity.owner_id == owner_id,
                RunRequestEntity.request_id == request_id,
            )
            return (await session.execute(stmt)).scalar_one_or_none()

    async def insert(self, entity: RunRequestEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)


class SessionContextSummaryRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, entity: SessionContextSummaryEntity) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(entity)

    async def select_latest(self, session_id: str) -> SessionContextSummaryEntity | None:
        async with self._sessions() as session:
            stmt = (
                select(SessionContextSummaryEntity)
                .where(SessionContextSummaryEntity.session_id == session_id)
                .order_by(SessionContextSummaryEntity.covered_through_sequence.desc())
                .limit(1)
            )
            return (await session.execute(stmt)).scalar_one_or_none()
