"""Run HTTP 控制器（对应 RunController.java，含 SSE 流与 /reasoning 接口）。"""

from __future__ import annotations

from fastapi import APIRouter, Query, Request
from fastapi.responses import StreamingResponse
from security.filter.auth_precheck_filter import require_auth

from run.model.run_models import (
    ReasoningPageResponse,
    RunAnswerRequest,
    RunEventListResponse,
    RunListResponse,
    RunResponse,
    RunRetryRequest,
    RunSubmitRequest,
    RunToolApprovalRequest,
    RunToolCallDetailResponse,
    RunToolCallListResponse,
)
from run.service.run_reasoning_service import RunReasoningService
from run.service.run_service import RunService
from run.service.run_stream_service import RunStreamService


def build_run_router(
    run_service: RunService,
    reasoning_service: RunReasoningService,
    stream_service: RunStreamService,
) -> APIRouter:
    router = APIRouter(prefix="/api/v1/sessions/{session_id}/runs", tags=["runs"])

    @router.post("", response_model=RunResponse, status_code=201)
    async def submit_run(request: Request, session_id: str, body: RunSubmitRequest) -> RunResponse:
        return await run_service.submit_run(session_id, require_auth(request).user.id, body)

    @router.get("", response_model=RunListResponse)
    async def list_runs(
        request: Request,
        session_id: str,
        limit: int = Query(default=20, ge=1, le=100),
    ) -> RunListResponse:
        return await run_service.list_runs(session_id, require_auth(request).user.id, limit=limit)

    @router.get("/{run_id}", response_model=RunResponse)
    async def get_run(request: Request, session_id: str, run_id: str) -> RunResponse:
        return await run_service.get_run(session_id, require_auth(request).user.id, run_id)

    @router.get("/{run_id}/reasoning", response_model=ReasoningPageResponse)
    async def list_reasoning(
        request: Request,
        session_id: str,
        run_id: str,
        after_round: int = Query(default=0, ge=0),
        limit: int = Query(default=8, ge=1, le=20),
    ) -> ReasoningPageResponse:
        return await reasoning_service.list_rounds(
            session_id,
            require_auth(request).user.id,
            run_id,
            after_round=after_round,
            limit=limit,
        )

    @router.post("/{run_id}/cancel", response_model=RunResponse)
    async def cancel_run(request: Request, session_id: str, run_id: str) -> RunResponse:
        return await run_service.cancel_run(session_id, require_auth(request).user.id, run_id)

    @router.post("/{run_id}/retry", response_model=RunResponse)
    async def retry_run(
        request: Request, session_id: str, run_id: str, body: RunRetryRequest
    ) -> RunResponse:
        return await run_service.retry_run(session_id, require_auth(request).user.id, run_id, body)

    @router.get("/{run_id}/events", response_model=RunEventListResponse)
    async def list_events(
        request: Request,
        session_id: str,
        run_id: str,
        after_sequence: int = Query(default=0, ge=0),
        limit: int = Query(default=50, ge=1, le=100),
    ) -> RunEventListResponse:
        return await run_service.list_events(
            session_id,
            require_auth(request).user.id,
            run_id,
            after_sequence=after_sequence,
            limit=limit,
        )

    @router.get("/{run_id}/tool-calls", response_model=RunToolCallListResponse)
    async def list_tool_calls(
        request: Request,
        session_id: str,
        run_id: str,
        after_ordinal: int = Query(default=0, ge=0),
        limit: int = Query(default=50, ge=1, le=100),
    ) -> RunToolCallListResponse:
        return await run_service.list_tool_calls(
            session_id,
            require_auth(request).user.id,
            run_id,
            after_ordinal=after_ordinal,
            limit=limit,
        )

    @router.get("/{run_id}/tool-calls/{call_id}", response_model=RunToolCallDetailResponse)
    async def get_tool_call(
        request: Request, session_id: str, run_id: str, call_id: str
    ) -> RunToolCallDetailResponse:
        return await run_service.get_tool_call(
            session_id, require_auth(request).user.id, run_id, call_id
        )

    @router.post("/{run_id}/tool-calls/{call_id}/approval", response_model=RunResponse)
    async def decide_tool_approval(
        request: Request,
        session_id: str,
        run_id: str,
        call_id: str,
        body: RunToolApprovalRequest,
    ) -> RunResponse:
        return await run_service.decide_tool_approval(
            session_id, require_auth(request).user.id, run_id, call_id, body
        )

    @router.post(
        "/{run_id}/input-requests/{input_request_id}/answer",
        response_model=RunResponse,
    )
    async def answer_input(
        request: Request,
        session_id: str,
        run_id: str,
        input_request_id: str,
        body: RunAnswerRequest,
    ) -> RunResponse:
        return await run_service.answer_input(
            session_id, require_auth(request).user.id, run_id, input_request_id, body
        )

    @router.get("/{run_id}/stream")
    async def stream_run(
        request: Request,
        session_id: str,
        run_id: str,
        after_sequence: int = Query(default=0, ge=0),
    ) -> StreamingResponse:
        owner_id = require_auth(request).user.id
        effective_after = after_sequence
        last_event_id = request.headers.get("last-event-id")
        if last_event_id and last_event_id.strip().isdigit():
            effective_after = max(effective_after, int(last_event_id.strip()))
        return StreamingResponse(
            stream_service.stream_events(
                session_id, owner_id, run_id, after_seq=effective_after
            ),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache, no-transform", "X-Accel-Buffering": "no"},
        )

    return router
