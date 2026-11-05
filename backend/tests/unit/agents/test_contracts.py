"""Root/Subagent S0 契约边界测试。"""

from datetime import UTC, datetime
import json
from typing import get_type_hints

import pytest
from pydantic import ValidationError

from application.agents.catalog import CatalogVersionRef, RunCatalogSnapshot
from application.agents.contracts import (
    AgentRuntimeDefaults,
    AgentToolErrorCode,
    AgentToolFailure,
    AgentToolFailureEnvelope,
    AgentToolInvocation,
    AgentToolProtocolError,
    AgentToolSuccess,
    AgentToolSuccessData,
    CancelTaskReceipt,
    CloseAgentReceipt,
    FinishTaskReceipt,
    RequestInputReceipt,
    SendMessageReceipt,
    SpawnAgentReceipt,
    SubmitTaskReceipt,
    WaitTaskSnapshot,
    CancelTaskInput,
    CloseAgentInput,
    FinishTaskInput,
    SendMessageInput,
    SpawnAgentInput,
    SubmitTaskInput,
    WaitTasksInput,
    agent_tool_result_adapter,
    agent_tool_result_from_json_mapping,
    schemas_for_role,
    validate_control_tool_batch,
    validate_tool_access,
)
from domain.agents import (
    AgentExecutionIdentity,
    AgentRole,
    AgentTaskState,
    AgentInstanceRecord,
    AgentInstanceState,
    AgentTaskRecord,
    AgentWaitRecord,
    AgentContractError,
    AgentEventEnvelope,
    AgentEventType,
    AgentOperationRecord,
    AgentNotificationRecord,
    InputRequestState,
    InvalidStateTransition,
    OperationAdmissionError,
    OperationState,
    RUN_TRANSITIONS,
    RunState,
    WaitKind,
    WaitEvent,
    MessageEvent,
    TaskStateEvent,
    StreamEnd,
    StreamFinishReason,
    TextDelta,
    ToolCallDelta,
    transition_agent_task,
    transition_run,
)
from domain.agents.entities import admit_external_operation
from domain.leases.entities import LeaseGrant, LeaseKey


def test_run_and_task_transitions_reject_terminal_reopening() -> None:
    assert transition_run(RunState.QUEUED, RunState.RUNNING) is RunState.RUNNING
    assert RunState.FAILED in RUN_TRANSITIONS[RunState.CANCELLING]
    with pytest.raises(InvalidStateTransition):
        transition_run(RunState.RUNNING, RunState.FAILED)
    with pytest.raises(InvalidStateTransition):
        transition_run(RunState.COMPLETED, RunState.RUNNING)
    with pytest.raises(InvalidStateTransition):
        transition_agent_task(AgentTaskState.SUCCEEDED, AgentTaskState.RUNNING)


@pytest.mark.parametrize(
    ("model", "payload"),
    [
        (SpawnAgentInput, {"agent_type": "research", "message": "Find sources"}),
        (SubmitTaskInput, {"agent_id": "a1", "message": "Continue"}),
        (SendMessageInput, {"task_id": "t1", "message": "More context"}),
        (CancelTaskInput, {"task_id": "t1"}),
        (CloseAgentInput, {"agent_id": "a1"}),
    ],
)
def test_tool_inputs_accept_contract_fields_and_reject_extras(model, payload) -> None:
    assert model.model_validate(payload)
    with pytest.raises(ValidationError):
        model.model_validate({**payload, "objective": "not allowed"})


def test_wait_input_is_strict_and_normalizes_ids_before_duplicate_check() -> None:
    assert WaitTasksInput.model_validate(
        {"task_ids": [" t1 "], "mode": "all", "timeout_seconds": 1}
    ).task_ids == ("t1",)
    for payload in (
        {"task_ids": ["t1", " t1 "], "mode": "any", "timeout_seconds": 2},
        {"task_ids": ["t1"], "mode": "any", "timeout_seconds": True},
        {"task_ids": [], "mode": "any", "timeout_seconds": 2},
    ):
        with pytest.raises(ValidationError):
            WaitTasksInput.model_validate(payload)
    with pytest.raises(ValidationError):
        FinishTaskInput.model_validate({"message": "  "})


def test_response_union_keeps_success_and_failure_data_disjoint() -> None:
    success = AgentToolSuccess.model_validate(
        {
            "ok": True,
            "data": {
                "operation": "send_message",
                "message_id": "m1",
                "delivery_status": "accepted",
            },
            "error": None,
        }
    )
    assert success.data.operation == "send_message"
    for invalid in (
        {
            "ok": True,
            "data": {"operation": "send_message", "message_id": "m1", "delivery_status": "accepted"},
            "error": {"code": "not_found", "message": "missing", "retryable": False},
        },
        {
            "ok": False,
            "data": {"operation": "send_message", "message_id": "m1", "delivery_status": "accepted"},
            "error": {"code": "not_found", "message": "missing", "retryable": False},
        },
    ):
        with pytest.raises(ValidationError):
            agent_tool_result_adapter.validate_python(invalid)
    assert AgentToolFailureEnvelope(
        ok=False,
        error=AgentToolFailure(code=AgentToolErrorCode.NOT_FOUND, message="missing", retryable=False),
    ).data is None


def test_role_visibility_and_runtime_guard_are_explicit() -> None:
    root_names = {item["function"]["name"] for item in schemas_for_role(AgentRole.ROOT)}
    subagent_names = {
        item["function"]["name"] for item in schemas_for_role(AgentRole.SUBAGENT)
    }
    assert "spawn_agent" in root_names and "spawn_agent" not in subagent_names
    assert "finish_task" not in root_names and "finish_task" in subagent_names
    with pytest.raises(AgentToolProtocolError):
        validate_tool_access(AgentRole.SUBAGENT, "spawn_agent")
    with pytest.raises(AgentToolProtocolError):
        validate_tool_access("unknown", "ordinary_tool")  # type: ignore[arg-type]
    with pytest.raises(AgentToolProtocolError):
        schemas_for_role("unknown")  # type: ignore[arg-type]


def test_control_tools_are_exclusive_but_regular_tools_can_mix() -> None:
    ordinary = AgentToolInvocation(
        tool_call_id="c1", name="read_file", arguments={"path": "a.txt"}
    )
    mcp = AgentToolInvocation(
        tool_call_id="c2", name="mcp__docs__search", arguments={"query": "x"}
    )
    control = AgentToolInvocation(
        tool_call_id="c3", name="wait_tasks", arguments={"task_ids": ["t1"]}
    )
    validate_control_tool_batch([ordinary, mcp])
    with pytest.raises(AgentToolProtocolError):
        validate_control_tool_batch([control, ordinary])
    with pytest.raises(ValidationError):
        AgentToolInvocation(tool_call_id="c4", name="object", arguments=object())


def test_catalog_snapshot_roundtrips_and_checks_normalized_unique_keys() -> None:
    ref = CatalogVersionRef(
        catalog="agent",
        name="research",
        revision="v1",
        content_sha256="a" * 64,
    )
    snapshot = RunCatalogSnapshot(run_id="r1", snapshot_id="s1", revisions=(ref,))
    assert RunCatalogSnapshot.model_validate_json(snapshot.model_dump_json()) == snapshot
    assert RunCatalogSnapshot.from_json_mapping(snapshot.model_dump(mode="json")) == snapshot
    duplicate = CatalogVersionRef(
        catalog="agent",
        name=" research ",
        revision=" v2 ",
        content_sha256="b" * 64,
    )
    with pytest.raises(ValidationError):
        RunCatalogSnapshot(run_id="r1", snapshot_id="s1", revisions=(ref, duplicate))
    with pytest.raises(ValidationError):
        CatalogVersionRef(
            catalog="anything", name="x", revision="v1", content_sha256="b" * 64
        )


def test_trusted_identity_checks_lease_scope_and_operation_admission() -> None:
    now = datetime.now(UTC)
    lease = LeaseGrant(LeaseKey("root_execution", "r1"), "owner", 1, now)
    identity = AgentExecutionIdentity(
        session_id="s1",
        run_id="r1",
        agent_id="root",
        role=AgentRole.ROOT,
        task_id=None,
        operation_id="o1",
        model_invocation_id="m1",
        generation=1,
        cancellation_epoch=0,
        lease=lease,
    )
    assert identity.role is AgentRole.ROOT
    with pytest.raises(ValueError):
        AgentExecutionIdentity(
            session_id="s1", run_id="r1", agent_id="root", role="unknown", task_id=None,
            operation_id="o1", model_invocation_id="m1", generation=1,
            cancellation_epoch=0, lease=lease,
        )  # type: ignore[arg-type]
    operation = AgentOperationRecord(
        operation_id="o1", run_id="r1", agent_id="root", model_invocation_id="m1",
        call_index=0, tool_call_id="c1", tool_name="mcp__docs__search",
        arguments_hash="h1", arguments={"query": "x"}, state=OperationState.RECORDED,
        generation=1, cancellation_epoch=0,
    )
    admitted = admit_external_operation(
        operation, identity=identity, run_state=RunState.RUNNING,
        agent=AgentInstanceRecord(
            agent_id="root", run_id="r1", role=AgentRole.ROOT,
            state=AgentInstanceState.BUSY, definition_revision=None,
            current_task_id=None, next_queue_sequence=1, context_cursor=0,
        ), task=None, current_generation=1, current_cancellation_epoch=0,
        admission_id="ad1",
    )
    assert admitted.state is OperationState.ADMITTED
    with pytest.raises(OperationAdmissionError):
        admit_external_operation(
            operation, identity=identity, run_state=RunState.CANCELLING,
            agent=AgentInstanceRecord(
                agent_id="root", run_id="r1", role=AgentRole.ROOT,
                state=AgentInstanceState.BUSY, definition_revision=None,
                current_task_id=None, next_queue_sequence=1, context_cursor=0,
            ), task=None, current_generation=1, current_cancellation_epoch=0,
            admission_id="ad2",
        )


def test_stream_requires_complete_normal_tool_end_and_defaults_match_freeze() -> None:
    assert TextDelta("hello").text == "hello"
    assert ToolCallDelta(index=0, name_fragment="read_file")
    assert StreamEnd(StreamFinishReason.TOOL_CALLS)
    defaults = AgentRuntimeDefaults(state_scan_interval_seconds=0.1)
    assert defaults.state_scan_interval_seconds == 0.1
    assert AgentRuntimeDefaults().agent_lease_renew_interval_seconds < 60 / 3


def _subagent_facts(run_state: RunState = RunState.WAITING_AGENTS):
    lease = LeaseGrant(
        LeaseKey("agent_execution", "a1"), "owner", 2, datetime.now(UTC)
    )
    identity = AgentExecutionIdentity(
        session_id="s1", run_id="r1", agent_id="a1", role=AgentRole.SUBAGENT,
        task_id="t1", operation_id="o1", model_invocation_id="m1", generation=2,
        cancellation_epoch=3, lease=lease,
    )
    agent = AgentInstanceRecord(
        agent_id="a1", run_id="r1", role=AgentRole.SUBAGENT,
        state=AgentInstanceState.BUSY, definition_revision="v1",
        current_task_id="t1", next_queue_sequence=2, context_cursor=0,
    )
    task = AgentTaskRecord(
        task_id="t1", run_id="r1", agent_id="a1", sequence=1,
        message="work", state=AgentTaskState.RUNNING, generation=2,
    )
    operation = AgentOperationRecord(
        operation_id="o1", run_id="r1", agent_id="a1", model_invocation_id="m1",
        call_index=0, tool_call_id="c1", tool_name="read_file", arguments_hash="h1",
        arguments={"path": "a"}, state=OperationState.RECORDED, generation=2,
        cancellation_epoch=3,
    )
    return identity, agent, task, operation, run_state


@pytest.mark.parametrize(
    "run_state",
    [
        RunState.RUNNING,
        RunState.WAITING_AGENTS,
        RunState.WAITING_APPROVAL,
        RunState.WAITING_USER,
        RunState.FINALIZING,
    ],
)
def test_subagent_admission_uses_task_identity_and_can_drain_during_root_wait(run_state):
    identity, agent, task, operation, state = _subagent_facts(run_state)
    admitted = admit_external_operation(
        operation, identity=identity, run_state=state, agent=agent, task=task,
        current_generation=2, current_cancellation_epoch=3, admission_id="ad1",
    )
    assert admitted.state is OperationState.ADMITTED
    assert admitted.admission_id == "ad1"


@pytest.mark.parametrize(
    "run_state",
    [RunState.QUEUED, RunState.CANCELLING, RunState.COMPLETED, RunState.FAILED, RunState.CANCELLED],
)
def test_subagent_admission_rejects_run_states_that_cannot_execute(run_state):
    identity, agent, task, operation, _ = _subagent_facts(run_state)
    with pytest.raises(OperationAdmissionError):
        admit_external_operation(
            operation, identity=identity, run_state=run_state, agent=agent, task=task,
            current_generation=2, current_cancellation_epoch=3, admission_id="ad1",
        )


def test_subagent_admission_rejects_wrong_generation_epoch_or_scope():
    identity, agent, task, operation, state = _subagent_facts()
    for kwargs in (
        {"current_generation": 1, "current_cancellation_epoch": 3},
        {"current_generation": 2, "current_cancellation_epoch": 4},
    ):
        with pytest.raises(OperationAdmissionError):
            admit_external_operation(
                operation, identity=identity, run_state=state, agent=agent, task=task,
                admission_id="ad1", **kwargs,
            )
    wrong_task = AgentTaskRecord(
        task_id="t2", run_id="r1", agent_id="a1", sequence=1,
        message="work", state=AgentTaskState.RUNNING, generation=2,
    )
    with pytest.raises(OperationAdmissionError):
        admit_external_operation(
            operation, identity=identity, run_state=state, agent=agent, task=wrong_task,
            current_generation=2, current_cancellation_epoch=3, admission_id="ad1",
        )


def test_root_busy_and_subagent_busy_records_have_distinct_task_invariants():
    root_busy = AgentInstanceRecord(
        agent_id="root", run_id="r1", role=AgentRole.ROOT,
        state=AgentInstanceState.BUSY, definition_revision=None, current_task_id=None,
        next_queue_sequence=1, context_cursor=0,
    )
    assert root_busy.state is AgentInstanceState.BUSY
    with pytest.raises(AgentContractError):
        AgentInstanceRecord(
            agent_id="a1", run_id="r1", role=AgentRole.SUBAGENT,
            state=AgentInstanceState.BUSY, definition_revision="v1", current_task_id=None,
            next_queue_sequence=1, context_cursor=0,
        )
    with pytest.raises(AgentContractError):
        AgentInstanceRecord(
            agent_id="root", run_id="r1", role=AgentRole.ROOT,
            state=AgentInstanceState.BUSY, definition_revision=None, current_task_id="t1",
            next_queue_sequence=1, context_cursor=0,
        )


@pytest.mark.parametrize(
    ("kind", "approval_id", "input_request_id", "task_ids"),
    [
        (WaitKind.APPROVAL, "ap1", None, ()),
        (WaitKind.USER_INPUT, None, "req1", ()),
        (WaitKind.AGENTS, None, None, ("t1",)),
    ],
)
def test_wait_record_requires_kind_specific_resume_identity(kind, approval_id, input_request_id, task_ids):
    wait = AgentWaitRecord(
        wait_id="w1", run_id="r1", owner_id="a1", kind=kind, generation=3,
        target_task_ids=task_ids, match_any=True, deadline_at=None,
        notification_cursor=0, approval_id=approval_id, input_request_id=input_request_id,
    )
    assert wait.generation == 3


@pytest.mark.parametrize(
    ("kind", "approval_id", "input_request_id", "task_ids"),
    [
        (WaitKind.APPROVAL, None, None, ()),
        (WaitKind.USER_INPUT, None, None, ()),
        (WaitKind.AGENTS, None, None, ()),
        (WaitKind.APPROVAL, "ap1", None, ("t1",)),
        (WaitKind.USER_INPUT, None, "req1", ("t1",)),
        (WaitKind.AGENTS, "ap1", None, ("t1",)),
    ],
)
def test_wait_record_rejects_missing_or_cross_kind_resume_identity(kind, approval_id, input_request_id, task_ids):
    with pytest.raises(AgentContractError):
        AgentWaitRecord(
            wait_id="w1", run_id="r1", owner_id="a1", kind=kind, generation=3,
            target_task_ids=task_ids, match_any=True, deadline_at=None,
            notification_cursor=0, approval_id=approval_id, input_request_id=input_request_id,
        )


def test_typed_event_envelope_roundtrips_and_rejects_wrong_family_and_bool_version():
    event = AgentEventEnvelope(
        schema_version=1, event_id="e1", transition_id="tr1", session_id="s1",
        run_id="r1", session_seq=1, occurred_at=datetime.now(UTC),
        event_type=AgentEventType.TASK_STATE_CHANGED,
        content=TaskStateEvent(
            kind="task_state", task_id="t1", agent_id="a1", generation=2,
            previous=AgentTaskState.QUEUED, current=AgentTaskState.RUNNING,
        ),
    )
    assert AgentEventEnvelope.model_validate_json(event.model_dump_json()) == event
    assert AgentEventEnvelope.from_json_mapping(event.model_dump(mode="json")) == event
    payload = event.model_dump(mode="json")
    payload["content"] = {"kind": "operation", "operation_id": "o1", "agent_id": "a1", "task_id": None, "generation": 1, "state": "recorded"}
    with pytest.raises(ValidationError):
        AgentEventEnvelope.model_validate(payload)
    payload = event.model_dump(mode="json")
    payload["schema_version"] = True
    with pytest.raises(ValidationError):
        AgentEventEnvelope.model_validate(payload)


def test_outputs_reject_empty_identity_fields_and_non_boolean_ok_values():
    for invalid in ("", "   "):
        with pytest.raises(ValidationError):
            SendMessageReceipt(operation="send_message", message_id=invalid, delivery_status="accepted")
        with pytest.raises(ValidationError):
            FinishTaskReceipt(operation="finish_task", task_id="t1", status="succeeded", result_ref=invalid)
    valid = {"operation": "send_message", "message_id": "m1", "delivery_status": "accepted"}
    for ok in (1, 0):
        with pytest.raises(ValidationError):
            agent_tool_result_adapter.validate_python({"ok": ok, "data": valid, "error": None})


def test_wait_task_snapshot_enforces_state_specific_result_references():
    assert WaitTaskSnapshot(task_id="t1", status=AgentTaskState.SUCCEEDED, result_message="done")
    assert WaitTaskSnapshot(
        task_id="t1", status=AgentTaskState.WAITING_INPUT,
        input_request_id="req1", input_request_message="Which account?",
    )
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(task_id="t1", status=AgentTaskState.SUCCEEDED)
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(task_id="t1", status=AgentTaskState.FAILED)
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(task_id="t1", status=AgentTaskState.RUNNING, input_request_id="req1")
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(task_id="t1", status=AgentTaskState.WAITING_INPUT, input_request_id="req1")
    assert WaitTaskSnapshot(
        task_id="t1", status=AgentTaskState.WAITING_INPUT,
        input_request_id="req1", input_request_message="Need more info",
    )
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(
            task_id="t1", status=AgentTaskState.WAITING_INPUT,
            input_request_id="req1", input_request_message="   ",
        )
    with pytest.raises(ValidationError):
        WaitTaskSnapshot(
            task_id="t1", status=AgentTaskState.SUCCEEDED,
            result_message="done", input_request_message="stale prompt",
        )


def test_cancelled_task_snapshot_can_report_real_external_effect_or_unknown():
    refund = WaitTaskSnapshot(
        task_id="t1", status=AgentTaskState.CANCELLED,
        result_message="退款请求已受理，退款仍在处理中。", result_ref="refund-123",
    )
    unknown = WaitTaskSnapshot(
        task_id="t2", status=AgentTaskState.CANCELLED,
        result_message="取消前的外部调用结果无法确认。", error_code="external_result_unknown",
    )
    assert refund.status is AgentTaskState.CANCELLED and refund.result_ref == "refund-123"
    assert unknown.status is AgentTaskState.CANCELLED and unknown.error_code == "external_result_unknown"


def test_notification_is_only_a_reference_to_the_authoritative_typed_event():
    notification = AgentNotificationRecord(
        event_id="e1", recipient_agent_id="a1", sequence=3,
    )
    assert notification.event_id == "e1"
    with pytest.raises(AgentContractError):
        AgentNotificationRecord(event_id=" ", recipient_agent_id="a1", sequence=3)
    with pytest.raises(TypeError):
        AgentNotificationRecord(
            event_id="e1", recipient_agent_id="a1", sequence=3,
            run_id="another-run", event_type=AgentEventType.TASK_STATE_CHANGED,
            payload={},  # type: ignore[call-arg]
        )


def test_approval_timeout_is_overridable_but_bounded_and_strict():
    assert AgentRuntimeDefaults(approval_timeout_seconds=300).approval_timeout_seconds == 300
    for value in (0, 3601, True):
        with pytest.raises(ValidationError):
            AgentRuntimeDefaults(approval_timeout_seconds=value)


def test_default_values_are_checked_with_cross_field_constraints():
    assert AgentRuntimeDefaults().concurrent_subagents == 4
    assert AgentRuntimeDefaults().agent_lease_renew_interval_seconds == 15
    with pytest.raises(ValidationError):
        AgentRuntimeDefaults(subagents_per_run=1)
    assert AgentRuntimeDefaults(subagents_per_run=1, concurrent_subagents=1)
    with pytest.raises(ValidationError):
        AgentRuntimeDefaults(agent_lease_seconds=5)
    assert AgentRuntimeDefaults(agent_lease_seconds=5, agent_lease_renew_interval_seconds=1.5)


def test_json_mapping_boundary_roundtrips_union_datetime_tuple_and_enums_strictly():
    failure = AgentToolFailureEnvelope(
        ok=False,
        error=AgentToolFailure(
            code=AgentToolErrorCode.NOT_FOUND, message="missing", retryable=False
        ),
    )
    decoded_failure = agent_tool_result_from_json_mapping(
        failure.model_dump(mode="json")
    )
    assert decoded_failure == failure
    assert AgentToolFailureEnvelope.from_json_mapping(
        failure.model_dump(mode="json")
    ) == failure
    task_snapshot = WaitTaskSnapshot(
        task_id="t1", status=AgentTaskState.WAITING_INPUT,
        input_request_id="req1", input_request_message="Need a choice",
    )
    assert WaitTaskSnapshot.from_json_mapping(
        task_snapshot.model_dump(mode="json")
    ) == task_snapshot
    snapshot = RunCatalogSnapshot.from_json_mapping(
        RunCatalogSnapshot(
            run_id="r1", snapshot_id="s1", revisions=(
                CatalogVersionRef(
                    catalog="skill", name="lookup", revision="v1",
                    content_sha256="c" * 64,
                ),
            ),
        ).model_dump(mode="json")
    )
    assert isinstance(snapshot.revisions, tuple)
    assert snapshot.revisions[0].catalog == "skill"
    event = AgentEventEnvelope.from_json_mapping(
        AgentEventEnvelope(
            schema_version=1, event_id="e1", transition_id="tr1", session_id="s1",
            run_id="r1", session_seq=5, occurred_at=datetime.now(UTC),
            event_type=AgentEventType.WAIT_REGISTERED,
            content=WaitEvent(
                kind="wait", wait_id="w1", owner_id="a1", generation=2,
                wait_kind=WaitKind.AGENTS, task_ids=("t1", "t2"),
            ),
        ).model_dump(mode="json")
    )
    assert event.session_seq == 5
    assert event.content.task_ids == ("t1", "t2")
    assert isinstance(event.occurred_at, datetime)
    with pytest.raises(ValidationError):
        AgentRuntimeDefaults.from_json_mapping(
            {"root_model_calls": True}
        )
    with pytest.raises(ValidationError):
        AgentRuntimeDefaults.from_json_mapping(
            {"root_model_calls": 1.5}
        )


def test_json_mapping_boundary_rejects_nan_tokens_non_json_keys_and_nested_values():
    invalid_values = (
        {"arguments": {"nested": [float("nan")]}},
        {"arguments": {"nested": {"value": float("inf")}}},
        {"arguments": {"nested": [float("-inf")]}},
    )
    for invalid in invalid_values:
        with pytest.raises(ValueError):
            AgentToolInvocation.from_json_mapping(
                {"tool_call_id": "c1", "name": "tool", **invalid}
            )
    with pytest.raises(ValueError):
        AgentToolInvocation.from_json_mapping(
            {"tool_call_id": "c1", "name": "tool", "arguments": {1: "bad"}}
        )
    with pytest.raises(ValueError):
        AgentToolInvocation.from_json_mapping(
            {"tool_call_id": "c1", "name": "tool", "arguments": {"values": (1, 2)}}
        )
    decoded_nonstandard_json = json.loads(
        '{"tool_call_id":"c1","name":"tool","arguments":{"value":NaN}}'
    )
    with pytest.raises(ValueError):
        AgentToolInvocation.from_json_mapping(decoded_nonstandard_json)
    with pytest.raises(ValidationError):
        AgentToolInvocation.model_validate(
            {"tool_call_id": "c1", "name": "tool", "arguments": {"value": float("nan")}}
        )
    invocation = AgentToolInvocation(
        tool_call_id="c1", name="tool", arguments={"values": [1.25, {"ok": True}]}
    )
    assert AgentToolInvocation.from_json_mapping(
        invocation.model_dump(mode="json")
    ) == invocation


def test_message_delta_event_mapping_preserves_whitespace_exactly():
    fragments = ("hello", " ", "\n", "world")
    restored = []
    for index, fragment in enumerate(fragments, start=1):
        event = AgentEventEnvelope.from_json_mapping(
            AgentEventEnvelope(
                schema_version=1, event_id=f"e{index}", transition_id=f"tr{index}",
                session_id="s1", run_id="r1", session_seq=index,
                occurred_at=datetime.now(UTC), event_type=AgentEventType.MODEL_MESSAGE_DELTA,
                content=MessageEvent(
                    kind="message", message_id=f"m{index}", agent_id="root",
                    task_id=None, sequence=index, role="assistant", content=fragment,
                ),
            ).model_dump(mode="json")
        )
        assert isinstance(event.content, MessageEvent)
        restored.append(event.content.content)
    assert "".join(restored) == "hello \nworld"
    with pytest.raises(ValidationError):
        MessageEvent(
            kind="message", message_id=" ", agent_id="root", task_id=None,
            sequence=1, role="assistant", content="hello",
        )


def test_all_public_exports_and_agent_dataclass_type_hints_resolve():
    import domain.agents as domain_agents
    import application.agents as application_agents
    import domain.agents.entities as entities
    import inspect

    for module in (domain_agents, application_agents):
        for name in module.__all__:
            assert hasattr(module, name)
    exec("from application.agents.contracts import *", {})
    exec("from domain.agents import *", {})
    assert not hasattr(domain_agents, "AgentDefinitionRevision")
    assert hasattr(application_agents, "AgentDefinitionRevision")
    for _, member in inspect.getmembers(entities, inspect.isclass):
        if member.__module__ == entities.__name__:
            get_type_hints(member)
