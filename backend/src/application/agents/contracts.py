"""Agent 模型工具、回执、目录快照及运行参数的严格应用契约。"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from enum import StrEnum
import math
from typing import Annotated, Literal, TypeAlias

from pydantic import BaseModel, ConfigDict, Field, JsonValue, StrictBool, StrictInt, StrictStr, TypeAdapter, field_validator, model_validator

from domain.agents import AgentRole, AgentTaskState, RunState, UserInputRequest
from domain.agents.json_mapping import StrictJsonModel, validate_json_mapping

MAX_MESSAGE_CHARS = 20_000
MAX_ID_CHARS = 200


class StrictAgentModel(StrictJsonModel):
    """拒绝额外字段并禁止隐式类型转换的 Agent DTO 基类。"""

    model_config = StrictJsonModel.model_config | ConfigDict(str_strip_whitespace=True)

    @model_validator(mode="after")
    def reject_blank_strings(self) -> StrictAgentModel:
        """统一规范所有输入与回执字符串，拒绝空白身份和结果引用。"""
        for value in self.__dict__.values():
            if type(value) is str and not value:
                raise ValueError("agent_string_required")
        return self


class AgentToolName(StrEnum):
    """供 Root 调度或 Agent 控制使用的工具名。"""

    SPAWN_AGENT = "spawn_agent"
    SUBMIT_TASK = "submit_task"
    SEND_MESSAGE = "send_message"
    WAIT_TASKS = "wait_tasks"
    CANCEL_TASK = "cancel_task"
    CLOSE_AGENT = "close_agent"
    REQUEST_INPUT = "request_input"
    FINISH_TASK = "finish_task"


COORDINATION_TOOL_NAMES = frozenset(
    {
        AgentToolName.SPAWN_AGENT.value,
        AgentToolName.SUBMIT_TASK.value,
        AgentToolName.SEND_MESSAGE.value,
        AgentToolName.WAIT_TASKS.value,
        AgentToolName.CANCEL_TASK.value,
        AgentToolName.CLOSE_AGENT.value,
    }
)
EXCLUSIVE_CONTROL_TOOL_NAMES = frozenset(
    {
        AgentToolName.WAIT_TASKS.value,
        AgentToolName.REQUEST_INPUT.value,
        AgentToolName.FINISH_TASK.value,
    }
)


class AgentToolContractError(ValueError):
    """工具参数、角色或模型调用集合违反冻结协议。"""


class AgentToolProtocolError(AgentToolContractError):
    """工具调用混用或运行时协议无效。"""


class AgentToolErrorCode(StrEnum):
    """应用边界统一返回的 Agent 工具错误码。"""

    INVALID_ARGUMENT = "invalid_argument"
    ROLE_FORBIDDEN = "role_forbidden"
    NOT_FOUND = "not_found"
    SCOPE_FORBIDDEN = "scope_forbidden"
    AGENT_CLOSING = "agent_closing"
    AGENT_CLOSED = "agent_closed"
    TASK_TERMINAL = "task_terminal"
    WAIT_EXPIRED = "wait_expired"
    IDEMPOTENCY_CONFLICT = "idempotency_conflict"
    LEASE_LOST = "lease_lost"
    CANCELLED = "cancelled"
    BUDGET_EXCEEDED = "budget_exceeded"
    CAPABILITY_UNAVAILABLE = "capability_unavailable"
    PROTOCOL_MIXED = "protocol_mixed"
    DEFINITION_INCOMPATIBLE = "definition_incompatible"
    EXTERNAL_RESULT_UNKNOWN = "external_result_unknown"


def _normalize_required_text(value: str, *, field_name: str) -> str:
    """规范化非空自然语言或不透明 ID 字段。"""
    normalized = value.strip()
    if not normalized:
        raise ValueError(f"{field_name}_required")
    return normalized


class MessageInput(StrictAgentModel):
    """唯一承载任务目标与背景的自然语言 message。"""

    message: Annotated[StrictStr, Field(min_length=1, max_length=MAX_MESSAGE_CHARS)]

    @field_validator("message")
    @classmethod
    def normalize_message(cls, value: str) -> str:
        """去除自然语言 message 两端空白并拒绝空内容。"""
        return _normalize_required_text(value, field_name="message")


class SpawnAgentInput(MessageInput):
    """创建专业 Subagent 并提交首个任务的参数。"""

    agent_type: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]

    @field_validator("agent_type")
    @classmethod
    def normalize_agent_type(cls, value: str) -> str:
        """规范化 Agent 类型标识。"""
        return _normalize_required_text(value, field_name="agent_type")


class SubmitTaskInput(MessageInput):
    """向 Run 内现有子实例追加独立任务的参数。"""

    agent_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]

    @field_validator("agent_id")
    @classmethod
    def normalize_agent_id(cls, value: str) -> str:
        """规范化 Subagent 实例身份。"""
        return _normalize_required_text(value, field_name="agent_id")


class SendMessageInput(MessageInput):
    """向指定任务追加自然语言信息的参数。"""

    task_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]

    @field_validator("task_id")
    @classmethod
    def normalize_task_id(cls, value: str) -> str:
        """规范化 Subagent 任务身份。"""
        return _normalize_required_text(value, field_name="task_id")


class WaitTasksInput(StrictAgentModel):
    """按任一或全部任务状态等待的参数。"""

    task_ids: Annotated[tuple[StrictStr, ...], Field(min_length=1, max_length=256)]
    mode: Literal["any", "all"]
    timeout_seconds: Annotated[StrictInt, Field(ge=1, le=300)]

    @field_validator("task_ids", mode="before")
    @classmethod
    def validate_task_ids(cls, values: object) -> tuple[str, ...]:
        """规范化任务 ID 并拒绝空项、重复项或纯空白项。"""
        if not isinstance(values, (list, tuple)) or any(
            not isinstance(value, str) for value in values
        ):
            raise ValueError("wait_tasks_ids_invalid")
        task_ids = tuple(
            _normalize_required_text(value, field_name="task_id") for value in values
        )
        if len(set(task_ids)) != len(task_ids):
            raise ValueError("wait_tasks_duplicate_task_id")
        return task_ids


class CancelTaskInput(StrictAgentModel):
    """请求取消一个具体子任务的参数。"""

    task_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]

    @field_validator("task_id")
    @classmethod
    def normalize_task_id(cls, value: str) -> str:
        """规范化 Subagent 任务身份。"""
        return _normalize_required_text(value, field_name="task_id")


class CloseAgentInput(StrictAgentModel):
    """请求关闭当前 Run 内 Subagent 实例的参数。"""

    agent_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]

    @field_validator("agent_id")
    @classmethod
    def normalize_agent_id(cls, value: str) -> str:
        """规范化 Subagent 实例身份。"""
        return _normalize_required_text(value, field_name="agent_id")


class ToolMessageInput(MessageInput):
    """request_input/finish_task 共用自然语言正文参数。"""


class AgentInputRequest(StrictAgentModel):
    """将 Root 或 Subagent 的信息请求绑定到当前执行。"""

    message: Annotated[StrictStr, Field(min_length=1, max_length=MAX_MESSAGE_CHARS)]

    @field_validator("message")
    @classmethod
    def normalize_message(cls, value: str) -> str:
        """去除信息请求文字两端空白。"""
        return _normalize_required_text(value, field_name="message")


class FinishTaskInput(AgentInputRequest):
    """由 Subagent 明确提交当前任务结果的参数。"""


class AgentToolFailure(StrictAgentModel):
    """失败的协作/控制工具回执。"""

    code: AgentToolErrorCode
    message: Annotated[StrictStr, Field(min_length=1, max_length=1000)]
    retryable: bool

    @field_validator("message")
    @classmethod
    def normalize_error_message(cls, value: str) -> str:
        """规范化用户可见错误摘要。"""
        return _normalize_required_text(value, field_name="error_message")


class SpawnAgentReceipt(StrictAgentModel):
    """spawn_agent 的具体成功数据。"""

    operation: Literal["spawn_agent"]
    agent_id: StrictStr
    task_id: StrictStr
    task_status: AgentTaskState


class SubmitTaskReceipt(StrictAgentModel):
    """submit_task 的具体成功数据。"""

    operation: Literal["submit_task"]
    agent_id: StrictStr
    task_id: StrictStr
    task_status: AgentTaskState


class SendMessageReceipt(StrictAgentModel):
    """send_message 的稳定接收回执。"""

    operation: Literal["send_message"]
    message_id: StrictStr
    delivery_status: Literal["accepted"]


class WaitTaskSnapshot(StrictAgentModel):
    """一次任务等待返回的持久任务快照。"""

    task_id: StrictStr
    status: AgentTaskState
    result_message: StrictStr | None = None
    result_ref: StrictStr | None = None
    approval_id: StrictStr | None = None
    input_request_id: StrictStr | None = None
    input_request_message: StrictStr | None = None
    error_code: StrictStr | None = None

    @model_validator(mode="after")
    def validate_status_payload(self) -> WaitTaskSnapshot:
        """校验任务状态与结果、审批和用户输入引用。

        参数：``self`` 是已解析的等待任务快照。
        返回：状态与附带事实一致的快照。
        异常：``ValueError`` 表示状态和结果或等待引用不匹配。
        """
        if self.status is AgentTaskState.SUCCEEDED and not (
            self.result_message or self.result_ref
        ):
            raise ValueError("wait_succeeded_task_result_required")
        if self.status is AgentTaskState.FAILED and not self.error_code:
            raise ValueError("wait_failed_task_error_required")
        if self.status is AgentTaskState.WAITING_INPUT and not (
            self.input_request_id and self.input_request_message
        ):
            raise ValueError("wait_input_task_request_and_message_required")
        if self.status is AgentTaskState.WAITING_APPROVAL and not self.approval_id:
            raise ValueError("wait_approval_task_reference_required")
        if self.status is not AgentTaskState.WAITING_INPUT and self.input_request_id:
            raise ValueError("wait_input_request_status_mismatch")
        if self.status is not AgentTaskState.WAITING_INPUT and self.input_request_message:
            raise ValueError("wait_input_message_status_mismatch")
        if self.status is not AgentTaskState.WAITING_APPROVAL and self.approval_id:
            raise ValueError("wait_approval_reference_status_mismatch")
        if self.status not in {
            AgentTaskState.SUCCEEDED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED,
        } and (
            self.result_message or self.result_ref or self.error_code
        ):
            raise ValueError("wait_task_terminal_payload_status_mismatch")
        return self


class WaitTasksReceipt(StrictAgentModel):
    """wait_tasks 的终态、介入或超时快照。"""

    operation: Literal["wait_tasks"]
    reason: Literal["condition_met", "attention_required", "timeout"]
    tasks: tuple[WaitTaskSnapshot, ...]


class CancelTaskReceipt(StrictAgentModel):
    """cancel_task 表示取消请求已接收或读取当前任务状态。"""

    operation: Literal["cancel_task"]
    task_id: StrictStr
    status: Literal["queued", "running", "cancelling", "cancelled", "succeeded", "failed"]


class CloseAgentReceipt(StrictAgentModel):
    """close_agent 表示关闭请求已接收及受影响任务。"""

    operation: Literal["close_agent"]
    agent_id: StrictStr
    status: Literal["closing", "closed"]
    affected_task_ids: tuple[StrictStr, ...]


class RequestInputReceipt(StrictAgentModel):
    """request_input 创建的持久等待身份。"""

    operation: Literal["request_input"]
    request_id: StrictStr


class FinishTaskReceipt(StrictAgentModel):
    """finish_task 返回的逻辑任务终态和结果引用。"""

    operation: Literal["finish_task"]
    task_id: StrictStr
    status: Literal["succeeded"]
    result_ref: StrictStr


AgentToolSuccessData: TypeAlias = Annotated[
    SpawnAgentReceipt
    | SubmitTaskReceipt
    | SendMessageReceipt
    | WaitTasksReceipt
    | CancelTaskReceipt
    | CloseAgentReceipt
    | RequestInputReceipt
    | FinishTaskReceipt,
    Field(discriminator="operation"),
]


class AgentToolSuccess(StrictAgentModel):
    """类型化 Agent 工具成功回执。"""

    ok: StrictBool
    data: AgentToolSuccessData
    error: None = None

    @model_validator(mode="after")
    def require_true_boolean(self) -> AgentToolSuccess:
        """要求成功回执的 ``ok`` 严格为真。

        参数：``self`` 是已解析的成功回执。
        返回：符合成功分支约束的回执。
        异常：``ValueError`` 表示成功分支标志为假。
        """
        if self.ok is not True:
            raise ValueError("agent_success_ok_must_be_true")
        return self


class AgentToolFailureEnvelope(StrictAgentModel):
    """不携带伪造数据的 Agent 工具失败回执。"""

    ok: StrictBool
    data: None = None
    error: AgentToolFailure

    @model_validator(mode="after")
    def require_false_boolean(self) -> AgentToolFailureEnvelope:
        """要求失败回执的 ``ok`` 严格为假。

        参数：``self`` 是已解析的失败回执。
        返回：符合失败分支约束的回执。
        异常：``ValueError`` 表示失败分支标志为真。
        """
        if self.ok is not False:
            raise ValueError("agent_failure_ok_must_be_false")
        return self


AgentToolResult: TypeAlias = AgentToolSuccess | AgentToolFailureEnvelope
agent_tool_result_adapter: TypeAdapter[AgentToolResult] = TypeAdapter(AgentToolResult)


def agent_tool_result_from_json_mapping(value: Mapping[str, object]) -> AgentToolResult:
    """从 JSONB 映射严格读取成功或失败工具回执。"""
    return validate_json_mapping(agent_tool_result_adapter, value)


class AgentToolInvocation(StrictAgentModel):
    """一个完整模型调用及其已解析 JSON 参数。"""

    tool_call_id: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    name: Annotated[StrictStr, Field(min_length=1, max_length=MAX_ID_CHARS)]
    arguments: dict[str, JsonValue]

    @field_validator("name")
    @classmethod
    def normalize_name(cls, value: str) -> str:
        """规范化工具名，同时允许普通内置工具与 MCP 工具名称。"""
        return _normalize_required_text(value, field_name="tool_name")

    @model_validator(mode="after")
    def require_finite_arguments(self) -> AgentToolInvocation:
        """递归拒绝不能稳定编码和参与指纹计算的非有限参数数字。"""
        def validate_value(value: JsonValue) -> None:
            if type(value) is float and not math.isfinite(value):
                raise ValueError("agent_tool_argument_non_finite_number")
            if isinstance(value, dict):
                for nested in value.values():
                    validate_value(nested)
            elif isinstance(value, list):
                for nested in value:
                    validate_value(nested)

        validate_value(self.arguments)
        return self


def validate_control_tool_batch(invocations: Sequence[AgentToolInvocation]) -> None:
    """在副作用前整体检查控制工具是否独占模型调用轮次。

    参数：``invocations`` 是一轮完整且尚未执行的模型工具调用。
    返回：整轮不含控制工具或恰含一个独占控制工具时正常返回。
    异常：``AgentToolProtocolError`` 表示控制调用与其他调用混用或出现多个控制调用。
    """
    control_count = sum(item.name in EXCLUSIVE_CONTROL_TOOL_NAMES for item in invocations)
    if control_count and (control_count != 1 or len(invocations) != 1):
        raise AgentToolProtocolError("agent_control_tool_must_be_exclusive")


def validate_tool_access(role: AgentRole, name: AgentToolName | str) -> None:
    """强制校验 Root/Subagent 的协作和任务控制工具边界。

    参数：``role`` 是服务端可信角色；``name`` 是完整模型调用的工具名。
    返回：角色允许该工具时正常返回。
    异常：``AgentToolProtocolError`` 表示角色不能执行该工具。
    """
    if not isinstance(role, AgentRole):
        raise AgentToolProtocolError("agent_role_invalid")
    tool_name = name.value if isinstance(name, AgentToolName) else name
    if role is AgentRole.ROOT and tool_name == AgentToolName.FINISH_TASK.value:
        raise AgentToolProtocolError("finish_task_root_forbidden")
    if role is AgentRole.SUBAGENT and tool_name in COORDINATION_TOOL_NAMES:
        raise AgentToolProtocolError("subagent_delegation_forbidden")


ROOT_COORDINATION_SCHEMAS: Mapping[AgentToolName, type[BaseModel]] = {
    AgentToolName.SPAWN_AGENT: SpawnAgentInput,
    AgentToolName.SUBMIT_TASK: SubmitTaskInput,
    AgentToolName.SEND_MESSAGE: SendMessageInput,
    AgentToolName.WAIT_TASKS: WaitTasksInput,
    AgentToolName.CANCEL_TASK: CancelTaskInput,
    AgentToolName.CLOSE_AGENT: CloseAgentInput,
}
CONTROL_SCHEMAS: Mapping[AgentToolName, type[BaseModel]] = {
    AgentToolName.REQUEST_INPUT: AgentInputRequest,
    AgentToolName.FINISH_TASK: FinishTaskInput,
}


def schemas_for_role(role: AgentRole) -> tuple[dict[str, JsonValue], ...]:
    """返回应暴露给指定可信角色的协作/控制工具 JSON Schema。

    参数：``role`` 是 Root 或 Subagent。
    返回：按模型工具协议排列的 Schema；Subagent 不会看到六个协作工具。
    异常：无预期业务异常。
    """
    if not isinstance(role, AgentRole):
        raise AgentToolProtocolError("agent_role_invalid")
    schema_models: list[tuple[AgentToolName, type[BaseModel]]] = []
    if role is AgentRole.ROOT:
        schema_models.extend(ROOT_COORDINATION_SCHEMAS.items())
        schema_models.append((AgentToolName.REQUEST_INPUT, AgentInputRequest))
    else:
        schema_models.append((AgentToolName.REQUEST_INPUT, AgentInputRequest))
        schema_models.append((AgentToolName.FINISH_TASK, FinishTaskInput))
    return tuple(
        {
            "type": "function",
            "function": {
                "name": name.value,
                "parameters": model.model_json_schema(),
            },
        }
        for name, model in schema_models
    )  # type: ignore[return-value]  # JSON Schema 是外部动态协议边界。


class AgentRuntimeDefaults(StrictAgentModel):
    """后续运行时阶段接入的有界默认预算和等待参数。"""

    root_model_calls: Annotated[StrictInt, Field(default=40, ge=1, le=200)] = 40
    subagent_model_calls: Annotated[StrictInt, Field(default=30, ge=1, le=200)] = 30
    tool_calls_per_model_turn: Annotated[StrictInt, Field(default=8, ge=1, le=32)] = 8
    subagents_per_run: Annotated[StrictInt, Field(default=8, ge=1, le=32)] = 8
    tasks_per_run: Annotated[StrictInt, Field(default=32, ge=1, le=256)] = 32
    concurrent_subagents: Annotated[StrictInt, Field(default=4, ge=1, le=32)] = 4
    message_max_chars: Annotated[StrictInt, Field(default=20_000, ge=1, le=100_000)] = 20_000
    wait_default_seconds: Annotated[StrictInt, Field(default=30, ge=1, le=300)] = 30
    wait_max_seconds: Annotated[StrictInt, Field(default=300, ge=1, le=300)] = 300
    tool_default_timeout_seconds: Annotated[StrictInt, Field(default=60, ge=1, le=3600)] = 60
    approval_timeout_seconds: Annotated[StrictInt, Field(default=120, ge=1, le=3600)] = 120
    run_active_budget_seconds: Annotated[StrictInt, Field(default=1800, ge=60, le=86_400)] = 1800
    task_active_budget_seconds: Annotated[StrictInt, Field(default=600, ge=30, le=86_400)] = 600
    run_lifetime_seconds: Annotated[StrictInt, Field(default=86_400, ge=300, le=604_800)] = 86_400
    state_scan_interval_seconds: Annotated[float, Field(default=1.0, ge=0.1, le=60)] = 1.0
    agent_lease_seconds: Annotated[StrictInt, Field(default=60, ge=5, le=600)] = 60
    agent_lease_renew_interval_seconds: Annotated[float, Field(default=15.0, gt=0, le=200)] = 15.0

    @field_validator("wait_max_seconds")
    @classmethod
    def maximum_wait_covers_default(cls, value: int, info) -> int:
        """拒绝最大等待时间短于默认等待时间的配置。"""
        default = info.data.get("wait_default_seconds", 30)
        if value < default:
            raise ValueError("wait_max_below_default")
        return value

    @field_validator("concurrent_subagents")
    @classmethod
    def concurrency_within_instance_limit(cls, value: int, info) -> int:
        """确保并发 Subagent 数不超过每 Run 实例总数。"""
        limit = info.data.get("subagents_per_run", 8)
        if value > limit:
            raise ValueError("concurrent_subagents_exceeds_run_limit")
        return value

    @field_validator("agent_lease_renew_interval_seconds")
    @classmethod
    def renewal_precedes_lease_expiry(cls, value: float, info) -> float:
        """让 Agent 租约续期间隔短于租约时长的三分之一。"""
        lease_seconds = info.data.get("agent_lease_seconds", 60)
        if value >= lease_seconds / 3:
            raise ValueError("agent_lease_renewal_interval_too_long")
        return value

    @model_validator(mode="after")
    def validate_default_relationships(self) -> AgentRuntimeDefaults:
        """连同省略字段的默认值一起校验关联预算边界。"""
        if self.wait_max_seconds < self.wait_default_seconds:
            raise ValueError("wait_max_below_default")
        if self.concurrent_subagents > self.subagents_per_run:
            raise ValueError("concurrent_subagents_exceeds_run_limit")
        if self.agent_lease_renew_interval_seconds >= self.agent_lease_seconds / 3:
            raise ValueError("agent_lease_renewal_interval_too_long")
        return self


def is_run_terminal(state: RunState) -> bool:
    """判断 Run 状态是否为不可重开的终态。"""
    return state in {RunState.COMPLETED, RunState.FAILED, RunState.CANCELLED}


__all__ = [
    "AgentInputRequest",
    "AgentRuntimeDefaults",
    "AgentToolErrorCode",
    "AgentToolFailure",
    "AgentToolFailureEnvelope",
    "AgentToolInvocation",
    "AgentToolName",
    "AgentToolProtocolError",
    "AgentToolResult",
    "AgentToolSuccess",
    "AgentToolSuccessData",
    "CancelTaskInput",
    "CancelTaskReceipt",
    "CloseAgentInput",
    "CloseAgentReceipt",
    "COORDINATION_TOOL_NAMES",
    "EXCLUSIVE_CONTROL_TOOL_NAMES",
    "FinishTaskInput",
    "FinishTaskReceipt",
    "MAX_ID_CHARS",
    "MAX_MESSAGE_CHARS",
    "MessageInput",
    "ROOT_COORDINATION_SCHEMAS",
    "RequestInputReceipt",
    "SendMessageInput",
    "SendMessageReceipt",
    "SpawnAgentInput",
    "SpawnAgentReceipt",
    "SubmitTaskInput",
    "SubmitTaskReceipt",
    "ToolMessageInput",
    "UserInputRequest",
    "WaitTaskSnapshot",
    "WaitTasksInput",
    "WaitTasksReceipt",
    "agent_tool_result_adapter",
    "agent_tool_result_from_json_mapping",
    "is_run_terminal",
    "schemas_for_role",
    "validate_control_tool_batch",
    "validate_tool_access",
]
