"""按轮次保存与分页查询 LLM 思考过程服务（对应 RunReasoningService.java）。"""

from __future__ import annotations

from session.repository.session_repository import SessionRepository
from web.domain_exception import DomainException

from run.model.run_models import ReasoningPageResponse, ReasoningRoundResponse
from run.repository.run_repository import RunReasoningRepository, RunRepository
from run.service.run_event_publisher import RunEventPublisher


class RunReasoningService:
    """主 Run 每轮思考文本的幂等落库、广播通知与授权分页读取。"""

    def __init__(
        self,
        run_repository: RunRepository,
        reasoning_repository: RunReasoningRepository,
        session_repository: SessionRepository,
        event_publisher: RunEventPublisher,
    ) -> None:
        self._run_repository = run_repository
        self._reasoning_repository = reasoning_repository
        self._session_repository = session_repository
        self._event_publisher = event_publisher

    async def save_round(
        self,
        *,
        run_id: str,
        session_id: str,
        round_no: int,
        text: str,
    ) -> bool:
        if round_no <= 0 or not text or not text.strip():
            return False
        inserted = await self._reasoning_repository.insert_idempotent(run_id, round_no, text)
        if inserted:
            await self._event_publisher.publish_persisted(
                run_id,
                session_id,
                "run_reasoning_round_saved",
                {"round_no": round_no},
            )
        return True

    async def list_rounds(
        self,
        session_id: str,
        owner_id: str,
        run_id: str,
        *,
        after_round: int = 0,
        limit: int = 8,
    ) -> ReasoningPageResponse:
        if after_round < 0 or limit < 1 or limit > 20:
            raise DomainException(422, "run_reasoning_query_invalid")
        run = await self._run_repository.select_by_id_session_owner(run_id, session_id, owner_id)
        sess = await self._session_repository.select_visible(owner_id, session_id)
        if run is None or run.depth != 0 or sess is None:
            raise DomainException(404, "run_not_found")
        rows, next_after = await self._reasoning_repository.list_page(
            run_id, after_round=after_round, limit=limit
        )
        return ReasoningPageResponse(
            items=[ReasoningRoundResponse(round_no=r.round_no, text=r.text) for r in rows],
            next_after_round=next_after,
        )
