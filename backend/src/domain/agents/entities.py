"""Root/Subagent L3 的稳定领域身份、状态和运行记录。"""

from __future__ import annotations

from dataclasses import dataclass, replace
from datetime import datetime
from enum import StrEnum
from typing import TypeAlias

from domain.leases import LeaseGrant

JsonValue: TypeAlias = (
    str | int | float | bool | None | list["JsonValue"] | dict[str, "JsonValue"]
)
JsonObject: TypeAlias = dict[str, JsonValue]


class AgentRole(StrEnum):
    """统一执行引擎中的可信 Agent 角色。"""

    ROOT = "root"
    SUBAGENT = "subagent"


class RunState(StrEnum):
    """一次用户目标的执行状态。"""

    QUEUED = "queued"
    RUNNING = "running"
    WAITING_AGENTS = "waiting_agents"
    WAITING_APPROVAL = "waiting_approval"
    WAITING_USER = "waiting_user"
    FINALIZING = "finalizing"
    CANCELLING = "cancelling"
    COMPLETED = "completed"
    FAILED = "failed"
    CANCELLED = "cancelled"


class AgentInstanceState(StrEnum):
    """Run 内 Agent 实例的生命周期状态。"""

    IDLE = "idle"
    BUSY = "busy"
    CLOSING = "closing"
    CLOSED = "closed"


class AgentTaskState(StrEnum):
    """Subagent 单次任务的生命周期状态。"""

    QUEUED = "queued"
    RUNNING = "running"
    WAITING_APPROVAL = "waiting_approval"
    WAITING_INPUT = "waiting_input"
    CANCELLING = "cancelling"
    SUCCEEDED = "succeeded"
    FAILED = "failed"
    CANCELLED = "cancelled"


class OperationState(StrEnum):
    """模型工具调用及其外部执行事实状态。"""

    RECORDED = "recorded"
    WAITING_APPROVAL = "waiting_approval"
    ADMITTED = "admitted"
    RUNNING = "running"
    COMPLETED = "completed"
    NOT_EXECUTED = "not_executed"
    UNKNOWN = "unknown"
    FAILED = "failed"


class WaitKind(StrEnum):
    """恢复 Agent 前必须解决的等待原因。"""

    AGENTS = "agents"
    APPROVAL = "approval"
    USER_INPUT = "user_input"


class InputRequestState(StrEnum):
    """明确请求用户补充信息的状态。"""

    PENDING = "pending"
    ANSWERED = "answered"
    CANCELLED = "cancelled"
    EXPIRED = "expired"


class AgentEventType(StrEnum):
    """L3 Runtime 持久事件的稳定名称。"""

    RUN_STATE_CHANGED = "agent.run.state_changed"
    AGENT_CREATED = "agent.instance.created"
    AGENT_STATE_CHANGED = "agent.instance.state_changed"
    TASK_QUEUED = "agent.task.queued"
    TASK_STATE_CHANGED = "agent.task.state_changed"
    MESSAGE_RECEIVED = "agent.message.received"
    MESSAGE_CONSUMED = "agent.message.consumed"
    OPERATION_RECORDED = "agent.operation.recorded"
    OPERATION_ADMITTED = "agent.operation.admitted"
    OPERATION_STATE_CHANGED = "agent.operation.state_changed"
    WAIT_REGISTERED = "agent.wait.registered"
    INPUT_REQUESTED = "agent.input.requested"
    INPUT_ANSWERED = "agent.input.answered"
    TOOL_RESULT = "agent.tool.result"
    MODEL_MESSAGE_DELTA = "agent.message.delta"
    MODEL_MESSAGE_COMPLETED = "agent.message.completed"
    MODEL_MESSAGE_INTERRUPTED = "agent.message.interrupted"


class AgentContractError(ValueError):
    """L3 领域身份或状态转换违反冻结契约。"""


class InvalidStateTransition(AgentContractError):
    """请求的状态转换不在允许边界内。"""


class InvalidExecutionIdentity(AgentContractError):
    """可信执行身份与角色、Run、任务或租约不匹配。"""


class OperationAdmissionError(AgentContractError):
    """外部操作在已取消、已入场或过期执行身份下被拒绝。"""


RUN_TRANSITIONS: dict[RunState, frozenset[RunState]] = {
    RunState.QUEUED: frozenset({RunState.RUNNING, RunState.CANCELLING}),
    RunState.RUNNING: frozenset(
        {
            RunState.WAITING_AGENTS,
            RunState.WAITING_APPROVAL,
            RunState.WAITING_USER,
            RunState.FINALIZING,
            RunState.CANCELLING,
        }
    ),
    RunState.WAITING_AGENTS: frozenset({RunState.RUNNING, RunState.CANCELLING}),
    RunState.WAITING_APPROVAL: frozenset({RunState.RUNNING, RunState.CANCELLING}),
    RunState.WAITING_USER: frozenset({RunState.RUNNING, RunState.CANCELLING}),
    RunState.FINALIZING: frozenset(
        {RunState.RUNNING, RunState.COMPLETED, RunState.CANCELLING}
    ),
    RunState.CANCELLING: frozenset({RunState.CANCELLED, RunState.FAILED}),
    RunState.COMPLETED: frozenset(),
    RunState.FAILED: frozenset(),
    RunState.CANCELLED: frozenset(),
}

AGENT_INSTANCE_TRANSITIONS: dict[
    AgentInstanceState, frozenset[AgentInstanceState]
] = {
    AgentInstanceState.IDLE: frozenset(
        {AgentInstanceState.BUSY, AgentInstanceState.CLOSING}
    ),
    AgentInstanceState.BUSY: frozenset(
        {AgentInstanceState.IDLE, AgentInstanceState.CLOSING}
    ),
    AgentInstanceState.CLOSING: frozenset({AgentInstanceState.CLOSED}),
    AgentInstanceState.CLOSED: frozenset(),
}

AGENT_TASK_TRANSITIONS: dict[AgentTaskState, frozenset[AgentTaskState]] = {
    AgentTaskState.QUEUED: frozenset({AgentTaskState.RUNNING, AgentTaskState.CANCELLED}),
    AgentTaskState.RUNNING: frozenset(
        {
            AgentTaskState.WAITING_APPROVAL,
            AgentTaskState.WAITING_INPUT,
            AgentTaskState.CANCELLING,
            AgentTaskState.SUCCEEDED,
            AgentTaskState.FAILED,
        }
    ),
    AgentTaskState.WAITING_APPROVAL: frozenset(
        {AgentTaskState.RUNNING, AgentTaskState.CANCELLING}
    ),
    AgentTaskState.WAITING_INPUT: frozenset(
        {AgentTaskState.RUNNING, AgentTaskState.CANCELLING}
    ),
    AgentTaskState.CANCELLING: frozenset(
        {AgentTaskState.CANCELLED, AgentTaskState.FAILED}
    ),
    AgentTaskState.SUCCEEDED: frozenset(),
    AgentTaskState.FAILED: frozenset(),
    AgentTaskState.CANCELLED: frozenset(),
}


def transition_run(current: RunState, target: RunState) -> RunState:
    """校验并返回 Run 的下一状态。

    参数：``current`` 是持久化当前状态；``target`` 是期望状态。
    返回：通过契约校验的 ``target``。
    异常：``InvalidStateTransition`` 表示终态重开或非法状态边。
    """
    _validate_transition("run", current, target, RUN_TRANSITIONS)
    return target


def admit_external_operation(
    operation: AgentOperationRecord,
    *,
    identity: AgentExecutionIdentity,
    run_state: RunState,
    agent: AgentInstanceRecord,
    task: AgentTaskRecord | None,
    current_generation: int,
    current_cancellation_epoch: int,
    admission_id: str,
) -> AgentOperationRecord:
    """在线性化边界冻结一次外部调用入场身份。

    参数：``operation``、``identity``、``agent`` 与可选 ``task`` 是锁定范围内的
    已持久化事实；Subagent 可在 Run 等待子任务/审批/用户输入及 finalizing 时继续
    已接收任务，不能在 Run queued、cancelling 或终态时入场。finalizing 不自动取消
    已接收任务，Root 收尾需等待这些任务收敛。当前代次和取消 epoch 来自共享锁；
    ``admission_id`` 是本次外部操作唯一入场身份。
    返回：带 ADMITTED 状态和入场 ID 的新不可变操作记录。
    异常：``OperationAdmissionError`` 表示取消先提交、执行代次过期、操作已入场或仍待审批。
    """
    if not isinstance(identity, AgentExecutionIdentity):
        raise OperationAdmissionError("external_operation_identity_invalid")
    if identity.role is AgentRole.ROOT:
        if run_state is not RunState.RUNNING:
            raise OperationAdmissionError("root_operation_run_not_running")
        if agent.role is not AgentRole.ROOT or agent.state is not AgentInstanceState.BUSY:
            raise OperationAdmissionError("root_operation_agent_not_busy")
        if task is not None or identity.task_id is not None:
            raise OperationAdmissionError("root_operation_task_forbidden")
    else:
        if run_state not in {
            RunState.RUNNING,
            RunState.WAITING_AGENTS,
            RunState.WAITING_APPROVAL,
            RunState.WAITING_USER,
            RunState.FINALIZING,
        }:
            raise OperationAdmissionError("subagent_operation_run_not_active")
        if agent.role is not AgentRole.SUBAGENT or agent.state is not AgentInstanceState.BUSY:
            raise OperationAdmissionError("subagent_operation_agent_not_busy")
        if task is None or task.state is not AgentTaskState.RUNNING:
            raise OperationAdmissionError("subagent_operation_task_not_running")
        if (
            task.task_id != identity.task_id
            or task.agent_id != agent.agent_id
            or task.run_id != agent.run_id
            or task.generation != identity.generation
        ):
            raise OperationAdmissionError("subagent_operation_task_scope_mismatch")
        if agent.current_task_id != task.task_id:
            raise OperationAdmissionError("subagent_operation_current_task_mismatch")
    if identity.run_id != operation.run_id or agent.run_id != operation.run_id:
        raise OperationAdmissionError("external_operation_run_scope_mismatch")
    if identity.agent_id != operation.agent_id or agent.agent_id != operation.agent_id:
        raise OperationAdmissionError("external_operation_agent_scope_mismatch")
    if (
        identity.operation_id != operation.operation_id
        or identity.model_invocation_id != operation.model_invocation_id
    ):
        raise OperationAdmissionError("external_operation_identity_mismatch")
    if operation.generation != current_generation or identity.generation != current_generation:
        raise OperationAdmissionError("external_operation_generation_stale")
    if (
        operation.cancellation_epoch != current_cancellation_epoch
        or identity.cancellation_epoch != current_cancellation_epoch
    ):
        raise OperationAdmissionError("external_operation_cancellation_stale")
    if operation.state is not OperationState.RECORDED or operation.admission_id is not None:
        raise OperationAdmissionError("external_operation_not_admittable")
    if not admission_id.strip():
        raise OperationAdmissionError("external_operation_admission_id_required")
    return replace(
        operation,
        state=OperationState.ADMITTED,
        admission_id=admission_id.strip(),
    )


def transition_agent_instance(
    current: AgentInstanceState, target: AgentInstanceState
) -> AgentInstanceState:
    """校验并返回 Agent 实例的下一状态。

    参数：``current`` 是持久化当前状态；``target`` 是期望状态。
    返回：通过契约校验的 ``target``。
    异常：``InvalidStateTransition`` 表示终态重开或非法状态边。
    """
    _validate_transition("agent_instance", current, target, AGENT_INSTANCE_TRANSITIONS)
    return target


def transition_agent_task(current: AgentTaskState, target: AgentTaskState) -> AgentTaskState:
    """校验并返回 Subagent 任务的下一状态。

    参数：``current`` 是持久化当前状态；``target`` 是期望状态。
    返回：通过契约校验的 ``target``。
    异常：``InvalidStateTransition`` 表示终态重开或非法状态边。
    """
    _validate_transition("agent_task", current, target, AGENT_TASK_TRANSITIONS)
    return target


def _validate_transition(
    subject: str,
    current: StrEnum,
    target: StrEnum,
    transitions: dict[StrEnum, frozenset[StrEnum]],
) -> None:
    """对冻结的状态图执行单边校验。"""
    if target not in transitions[current]:
        raise InvalidStateTransition(
            f"invalid_{subject}_transition:{current.value}->{target.value}"
        )


@dataclass(frozen=True, slots=True)
class AgentExecutionIdentity:
    """绑定调用者、Run、任务、调用和执行租约的可信身份。"""

    session_id: str
    run_id: str
    agent_id: str
    role: AgentRole
    task_id: str | None
    operation_id: str
    model_invocation_id: str
    generation: int
    cancellation_epoch: int
    lease: LeaseGrant

    def __post_init__(self) -> None:
        """拒绝缺失身份、错误角色关联和不匹配的资源租约。"""
        if not isinstance(self.role, AgentRole):
            raise InvalidExecutionIdentity("agent_execution_role_invalid")
        if any(
            not value.strip()
            for value in (
                self.session_id,
                self.run_id,
                self.agent_id,
                self.operation_id,
                self.model_invocation_id,
            )
        ):
            raise InvalidExecutionIdentity("agent_execution_identity_required")
        if self.role is AgentRole.ROOT:
            if self.task_id is not None:
                raise InvalidExecutionIdentity("root_execution_task_forbidden")
            expected = ("root_execution", self.run_id)
        else:
            if not self.task_id or not self.task_id.strip():
                raise InvalidExecutionIdentity("subagent_execution_task_required")
            expected = ("agent_execution", self.agent_id)
        actual = (self.lease.key.resource_type, self.lease.key.resource_id)
        if actual != expected:
            raise InvalidExecutionIdentity("agent_execution_lease_mismatch")
        if (
            type(self.generation) is not int
            or type(self.cancellation_epoch) is not int
            or self.generation < 1
            or self.cancellation_epoch < 0
        ):
            raise InvalidExecutionIdentity("agent_execution_generation_invalid")


@dataclass(frozen=True, slots=True)
class AgentInstanceRecord:
    """持久化 Root 身份或 Run 内 Subagent 实例的规范记录。"""

    agent_id: str
    run_id: str
    role: AgentRole
    state: AgentInstanceState
    definition_revision: str | None
    current_task_id: str | None
    next_queue_sequence: int
    context_cursor: int

    def __post_init__(self) -> None:
        """校验 Root/Subagent 字段约束和实例游标。"""
        if not isinstance(self.role, AgentRole) or not isinstance(
            self.state, AgentInstanceState
        ):
            raise AgentContractError("agent_instance_role_or_state_invalid")
        if not self.agent_id.strip() or not self.run_id.strip():
            raise AgentContractError("agent_instance_identity_required")
        if (
            type(self.next_queue_sequence) is not int
            or type(self.context_cursor) is not int
            or self.next_queue_sequence < 1
            or self.context_cursor < 0
        ):
            raise AgentContractError("agent_instance_cursor_invalid")
        if self.role is AgentRole.ROOT:
            if self.current_task_id is not None or self.definition_revision is not None:
                raise AgentContractError("root_instance_subagent_fields_forbidden")
        elif not self.definition_revision or not self.definition_revision.strip():
            raise AgentContractError("subagent_definition_revision_required")
        if self.state is AgentInstanceState.IDLE and self.current_task_id is not None:
            raise AgentContractError("idle_agent_current_task_forbidden")
        if (
            self.role is AgentRole.SUBAGENT
            and self.state is AgentInstanceState.BUSY
            and self.current_task_id is None
        ):
            raise AgentContractError("busy_agent_current_task_required")


@dataclass(frozen=True, slots=True)
class AgentTaskRecord:
    """持久化一项自然语言 Subagent 任务及其结果引用。"""

    task_id: str
    run_id: str
    agent_id: str
    sequence: int
    message: str
    state: AgentTaskState
    generation: int
    result_message: str | None = None
    result_ref: str | None = None
    error_code: str | None = None

    def __post_init__(self) -> None:
        """校验任务归属、队列位置和终态结果字段。"""
        if not isinstance(self.state, AgentTaskState):
            raise AgentContractError("agent_task_state_invalid")
        if any(not value.strip() for value in (self.task_id, self.run_id, self.agent_id)):
            raise AgentContractError("agent_task_identity_required")
        if not self.message.strip():
            raise AgentContractError("agent_task_message_required")
        if (
            type(self.sequence) is not int
            or type(self.generation) is not int
            or self.sequence < 1
            or self.generation < 1
        ):
            raise AgentContractError("agent_task_sequence_invalid")
        if self.state is AgentTaskState.SUCCEEDED and not (
            self.result_message and self.result_message.strip()
        ):
            raise AgentContractError("succeeded_agent_task_result_required")


@dataclass(frozen=True, slots=True)
class AgentMessageRecord:
    """运行时对话、补充信息或模型回复的持久记录。"""

    message_id: str
    agent_id: str
    sequence: int
    role: str
    content: str | JsonObject
    task_id: str | None = None
    model_invocation_id: str | None = None
    attempt: int | None = None
    result_ref: str | None = None

    def __post_init__(self) -> None:
        """校验消息身份、排序和可选模型尝试身份。"""
        if any(not value.strip() for value in (self.message_id, self.agent_id, self.role)):
            raise AgentContractError("agent_message_identity_required")
        if type(self.sequence) is not int or self.sequence < 1:
            raise AgentContractError("agent_message_sequence_invalid")
        if isinstance(self.content, str) and not self.content.strip():
            raise AgentContractError("agent_message_content_required")
        if self.attempt is not None and self.attempt < 1:
            raise AgentContractError("agent_message_attempt_invalid")
        if (self.model_invocation_id is None) != (self.attempt is None):
            raise AgentContractError("agent_message_attempt_identity_incomplete")


@dataclass(frozen=True, slots=True)
class AgentOperationRecord:
    """持久化一个模型工具调用、取消入场及其外部结果事实。"""

    operation_id: str
    run_id: str
    agent_id: str
    model_invocation_id: str
    call_index: int
    tool_call_id: str
    tool_name: str
    arguments_hash: str
    arguments: JsonObject
    state: OperationState
    generation: int
    cancellation_epoch: int
    admission_id: str | None = None
    result_ref: str | None = None

    def __post_init__(self) -> None:
        """校验稳定操作身份、调用序号及入场状态。"""
        if not isinstance(self.state, OperationState):
            raise AgentContractError("agent_operation_state_invalid")
        if any(
            not value.strip()
            for value in (
                self.operation_id,
                self.run_id,
                self.agent_id,
                self.model_invocation_id,
                self.tool_call_id,
                self.tool_name,
                self.arguments_hash,
            )
        ):
            raise AgentContractError("agent_operation_identity_required")
        if (
            any(
                type(value) is not int
                for value in (self.call_index, self.generation, self.cancellation_epoch)
            )
            or self.call_index < 0
            or self.generation < 1
            or self.cancellation_epoch < 0
        ):
            raise AgentContractError("agent_operation_generation_invalid")
        if self.state in {OperationState.ADMITTED, OperationState.RUNNING} and not (
            self.admission_id and self.admission_id.strip()
        ):
            raise AgentContractError("admitted_operation_identity_required")


@dataclass(frozen=True, slots=True)
class AgentWaitRecord:
    """持久化一个带代次和游标的任务、审批或用户信息等待。"""

    wait_id: str
    run_id: str
    owner_id: str
    kind: WaitKind
    generation: int
    target_task_ids: tuple[str, ...]
    match_any: bool
    deadline_at: datetime | None
    notification_cursor: int
    approval_id: str | None = None
    input_request_id: str | None = None

    def __post_init__(self) -> None:
        """校验等待目标和通知游标。"""
        if not isinstance(self.kind, WaitKind):
            raise AgentContractError("agent_wait_kind_invalid")
        if any(not value.strip() for value in (self.wait_id, self.run_id, self.owner_id)):
            raise AgentContractError("agent_wait_identity_required")
        if (
            type(self.generation) is not int
            or type(self.notification_cursor) is not int
            or self.generation < 1
            or self.notification_cursor < 0
        ):
            raise AgentContractError("agent_wait_cursor_invalid")
        if self.kind is WaitKind.AGENTS and not self.target_task_ids:
            raise AgentContractError("agent_wait_targets_required")
        if self.kind is WaitKind.APPROVAL and not self.approval_id:
            raise AgentContractError("agent_wait_approval_required")
        if self.kind is WaitKind.USER_INPUT and not self.input_request_id:
            raise AgentContractError("agent_wait_input_request_required")
        if self.kind is not WaitKind.APPROVAL and self.approval_id is not None:
            raise AgentContractError("agent_wait_approval_forbidden")
        if self.kind is not WaitKind.USER_INPUT and self.input_request_id is not None:
            raise AgentContractError("agent_wait_input_request_forbidden")
        if self.kind is not WaitKind.AGENTS and self.target_task_ids:
            raise AgentContractError("agent_wait_task_targets_forbidden")
        if self.approval_id is not None and not self.approval_id.strip():
            raise AgentContractError("agent_wait_approval_id_empty")
        if self.input_request_id is not None and not self.input_request_id.strip():
            raise AgentContractError("agent_wait_input_request_id_empty")
        if len(set(self.target_task_ids)) != len(self.target_task_ids):
            raise AgentContractError("agent_wait_duplicate_task")
        if any(not value.strip() for value in self.target_task_ids):
            raise AgentContractError("agent_wait_task_id_empty")


@dataclass(frozen=True, slots=True)
class AgentNotificationRecord:
    """只引用权威 typed event 的收件箱投递记录，不复制事件内容。"""

    event_id: str
    recipient_agent_id: str
    sequence: int

    def __post_init__(self) -> None:
        """拒绝无事件引用、无收件人或无效顺序的投递记录。"""
        if any(
            not value.strip()
            for value in (
                self.event_id,
                self.recipient_agent_id,
            )
        ):
            raise AgentContractError("agent_notification_identity_required")
        if type(self.sequence) is not int or self.sequence < 1:
            raise AgentContractError("agent_notification_sequence_invalid")


@dataclass(frozen=True, slots=True)
class UserInputRequest:
    """明确绑定到 Run 和任务的待补充用户信息请求。"""

    request_id: str
    run_id: str
    message: str
    state: InputRequestState
    agent_id: str
    task_id: str | None = None

    def __post_init__(self) -> None:
        """校验用户输入请求身份和可见问题。"""
        if not isinstance(self.state, InputRequestState):
            raise AgentContractError("user_input_request_state_invalid")
        if any(not value.strip() for value in (self.request_id, self.run_id, self.agent_id)):
            raise AgentContractError("user_input_request_identity_required")
        if not self.message.strip():
            raise AgentContractError("user_input_request_message_required")


__all__ = [
    "AGENT_INSTANCE_TRANSITIONS",
    "AGENT_TASK_TRANSITIONS",
    "RUN_TRANSITIONS",
    "AgentContractError",
    "AgentEventType",
    "AgentExecutionIdentity",
    "AgentInstanceRecord",
    "AgentInstanceState",
    "AgentMessageRecord",
    "AgentNotificationRecord",
    "AgentOperationRecord",
    "AgentRole",
    "AgentTaskRecord",
    "AgentTaskState",
    "InputRequestState",
    "InvalidExecutionIdentity",
    "InvalidStateTransition",
    "JsonObject",
    "OperationAdmissionError",
    "OperationState",
    "RunState",
    "UserInputRequest",
    "WaitKind",
    "AgentWaitRecord",
    "transition_agent_instance",
    "transition_agent_task",
    "transition_run",
]
