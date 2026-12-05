"""Phase 3 Batch 3A 底层运行时与桥接单元测试。"""

from __future__ import annotations

import asyncio
import io
import json
import stat
import zipfile
from dataclasses import dataclass, field
from typing import Any

import httpx2
import pytest
from config.athena_properties import AthenaProperties, SandboxProperties
from llm.client.open_ai_streaming_client import (
    ChatCompletionRequest,
    OpenAiStreamingClient,
    RunCancelledError,
)
from run.service.tool_call_projection_helper import ToolCallProjectionHelper
from sandbox.local_process_sandbox_client import LocalProcessSandboxClient
from sandbox.sandbox_models import SandboxExecutionRequest, SandboxModels
from tool.runtime.athena_tool_execution_bridge import AthenaToolExecutionBridge
from tool.runtime.tool_arguments_validator import ToolArgumentsValidator
from tool.service.tool_approval_formatter import ToolApprovalFormatter
from web.domain_exception import DomainException


def _make_zip(entries: dict[str, bytes], *, symlink_name: str | None = None) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
        if symlink_name is not None:
            info = zipfile.ZipInfo(symlink_name)
            info.external_attr = (stat.S_IFLNK | 0o777) << 16
            zf.writestr(info, b"/etc/passwd")
    return buf.getvalue()


def test_openai_client_complete_cancel_and_tool_call_fallback() -> None:
    # 1. 非流式 complete_chat 测试
    def complete_handler(request: httpx2.Request) -> httpx2.Response:
        body = json.loads(request.content.decode("utf-8"))
        assert body["stream"] is False
        return httpx2.Response(
            200,
            json={
                "id": "chatcmpl-1",
                "object": "chat.completion",
                "created": 1,
                "model": "gpt-test",
                "choices": [
                    {
                        "index": 0,
                        "finish_reason": "tool_calls",
                        "message": {
                            "role": "assistant",
                            "content": "标题结果",
                            "tool_calls": [
                                {
                                    "id": "",
                                    "type": "function",
                                    "function": {
                                        "name": "knowledge_search",
                                        "arguments": '{"query":"报销"}',
                                    },
                                }
                            ],
                        },
                    }
                ],
                "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
            },
        )

    client = OpenAiStreamingClient(transport=httpx2.MockTransport(complete_handler))
    req = ChatCompletionRequest(
        base_url="https://llm.local/v1",
        api_key="sk-test",
        model="gpt-test",
        messages=[{"role": "user", "content": "hi"}],
    )
    res = asyncio.run(client.complete_chat(req))
    assert res.content == "标题结果"
    assert res.total_tokens == 15
    assert len(res.tool_calls) == 1
    assert res.tool_calls[0].call_id == "call_0"
    assert res.tool_calls[0].name == "knowledge_search"

    # 2. 流式 tool_calls 缺失 call_id 兜底与 mid-stream 取消检测
    sse_payload = (
        b'data: {"id":"1","object":"chat.completion.chunk","created":1,"model":"gpt-test",'
        b'"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"echo","arguments":"{\\"a\\":"}}]}}]}\n\n'
        b'data: {"id":"1","object":"chat.completion.chunk","created":1,"model":"gpt-test",'
        b'"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]},"finish_reason":"tool_calls"}]}\n\n'
        b"data: [DONE]\n\n"
    )

    def stream_handler(request: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(
            200,
            headers={"content-type": "text/event-stream"},
            content=sse_payload,
        )

    stream_client = OpenAiStreamingClient(transport=httpx2.MockTransport(stream_handler))
    stream_res = asyncio.run(stream_client.stream_chat(req))
    assert len(stream_res.tool_calls) == 1
    assert stream_res.tool_calls[0].call_id == "call_0"
    assert stream_res.tool_calls[0].arguments_json == '{"a":1}'

    checks = 0

    async def cancel_on_second() -> bool:
        nonlocal checks
        checks += 1
        return checks >= 2

    with pytest.raises(RunCancelledError):
        asyncio.run(stream_client.stream_chat(req, should_cancel=cancel_on_second))


def test_tool_arguments_validator_blocks_external_refs() -> None:
    for bad_ref in (
        "https://evil.example/schema.json",
        "http://127.0.0.1/s.json",
        "file:///etc/passwd",
        "./other.json#/a",
    ):
        schema = {
            "type": "object",
            "properties": {"x": {"$ref": bad_ref}},
        }
        err = ToolArgumentsValidator.validate(schema, {"x": "ok"})
        assert err == ToolArgumentsValidator.EXTERNAL_REF_ERROR

    nested_bad = {
        "type": "object",
        "allOf": [{"$dynamicRef": "https://evil.example/dyn"}],
    }
    err = ToolArgumentsValidator.validate(nested_bad, {})
    assert err == ToolArgumentsValidator.EXTERNAL_REF_ERROR

    # 允许 #/ 内部引用，且不误伤名为 $ref 的普通属性字段
    good_schema = {
        "type": "object",
        "$defs": {"item": {"type": "string"}},
        "properties": {
            "name": {"$ref": "#/$defs/item"},
            "$ref": {"type": "string"},
        },
        "required": ["name"],
    }
    assert ToolArgumentsValidator.validate(good_schema, {"name": "ok", "$ref": "v"}) is None


def test_local_process_sandbox_zip_slip_env_and_artifacts(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("ATHENA_SECRET_TOKEN", "super-secret-do-not-leak")
    props = AthenaProperties(
        sandbox=SandboxProperties(
            max_artifacts=2, max_artifact_bytes=1024, max_artifacts_total_bytes=4096
        )
    )
    client = LocalProcessSandboxClient(props)

    # 1. Zip-Slip 拦截
    bad_zip = _make_zip({"../escape.py": b"print(1)"})
    with pytest.raises(DomainException) as exc_info:
        asyncio.run(
            client.execute(
                SandboxExecutionRequest(
                    entrypoint="scripts/run.py",
                    package_zip_bytes=bad_zip,
                )
            )
        )
    assert exc_info.value.code == "skill_zip_path_invalid"

    # 符号链接拦截
    sym_zip = _make_zip({"scripts/run.py": b"print(1)"}, symlink_name="scripts/link")
    with pytest.raises(DomainException) as sym_exc:
        asyncio.run(
            client.execute(
                SandboxExecutionRequest(
                    entrypoint="scripts/run.py",
                    package_zip_bytes=sym_zip,
                )
            )
        )
    assert sym_exc.value.code == "skill_zip_path_invalid"

    # 2. 正常执行：环境变量清洗 + ATHENA_PARAMS_JSON + outputs/ 收集与上限截断
    script = (
        b"import os, pathlib\n"
        b"assert 'ATHENA_SECRET_TOKEN' not in os.environ\n"
        b"print('PARAMS=' + os.environ['ATHENA_PARAMS_JSON'])\n"
        b"out = pathlib.Path(os.environ['ATHENA_SANDBOX_OUTPUT_DIR'])\n"
        b"(out / 'a.txt').write_text('A', encoding='utf-8')\n"
        b"(out / 'b.txt').write_text('B', encoding='utf-8')\n"
        b"(out / 'c.txt').write_text('C', encoding='utf-8')\n"
    )
    good_zip = _make_zip({"scripts/run.py": script})
    res = asyncio.run(
        client.execute(
            SandboxExecutionRequest(
                runtime="python",
                entrypoint="scripts/run.py",
                package_zip_bytes=good_zip,
                parameters_json='{"k": 1}',
            )
        )
    )
    assert res.exit_code == 0
    assert 'PARAMS={"k": 1}' in res.output
    assert len(res.artifacts) == 2
    assert res.artifacts_truncated is True

    # 3. output 字节上限截断
    over_bytes = SandboxModels.MAX_LOG_BYTES + 1024
    decoded, truncated = client._decode_and_truncate_output(b"x" * over_bytes)
    assert truncated is True
    assert len(decoded.encode("utf-8")) == SandboxModels.MAX_LOG_BYTES


def test_approval_formatter_and_projection_helper() -> None:
    # 纯正则替换防格式化注入
    summary = ToolApprovalFormatter.render_approval_summary(
        "查询 {user} 的 {dept} 订单 {missing} %s",
        {"user": "张三", "dept": "财务"},
    )
    assert summary == "查询 张三 的 财务 订单 {missing} %s"

    # 结果字段白名单脱敏
    projected_results = ToolApprovalFormatter.project_whitelisted_results(
        {"text": '{"order_id": "O-1", "secret_token": "xyz", "amount": 99}'},
        {"order_id": "订单号", "amount": "金额"},
    )
    assert [r.model_dump() for r in projected_results] == [
        {"key": "order_id", "label": "订单号", "value": "O-1"},
        {"key": "amount", "label": "金额", "value": "99"},
    ]

    # sandbox_execute 安全投影（剥离原始 script，生成 runtime/line_count/preview/payload_sha256）
    helper = ToolCallProjectionHelper()
    card = helper.build_tool_card_projection(
        tool_id="builtin_sandbox_execute",
        tool_kind="builtin",
        model_name="sandbox_execute",
        arguments={
            "runtime": "python",
            "purpose": "统计报表",
            "script": "print(1)\nprint(2)",
            "secret_extra": "should_hide",
        },
    )
    assert card.business_summary == "在隔离沙盒中运行 python 脚本：统计报表"
    assert [a.key for a in card.formatted_arguments] == ["runtime", "purpose"]
    assert card.hidden_argument_count == 1
    assert card.safe_sandbox_projection is not None
    assert card.safe_sandbox_projection["runtime"] == "python"
    assert card.safe_sandbox_projection["line_count"] == 2
    assert "print(1)" in card.safe_sandbox_projection["preview"]
    assert len(card.safe_sandbox_projection["payload_sha256"]) == 64


def test_athena_tool_execution_bridge_resolve_and_execute() -> None:
    @dataclass
    class _Server:
        id: str
        enabled: bool = True
        deleted_time: Any = None
        visibility_scope: str = "all"
        owner_id: str = "admin"
        owner_department_id: str | None = None
        transport: str = "http"
        endpoint_url: str = "http://mcp.local"
        command: str | None = None
        args: list[str] = field(default_factory=list)

    @dataclass
    class _McpTool:
        id: str
        server_id: str
        remote_name: str
        display_name: str | None = "ERP 查询"
        description: str | None = "查询订单"
        input_schema: dict[str, Any] = field(
            default_factory=lambda: {
                "type": "object",
                "properties": {"operator_no": {"type": "string"}, "order_id": {"type": "string"}},
                "required": ["operator_no", "order_id"],
            }
        )
        result_labels_json: dict[str, str] = field(default_factory=lambda: {"order_id": "订单号"})
        requires_approval: bool = True
        enabled: bool = True

    class _ServerRepository:
        async def list_active(self, *, enabled_only: bool = False):
            return [
                _Server(id="srv_all", visibility_scope="company", owner_id="u2"),
                _Server(id="srv_priv", visibility_scope="personal", owner_id="u2"),
            ]

        async def select_by_id(self, server_id: str):
            return _Server(id=server_id)

    class _ToolRepository:
        async def list_enabled_by_servers(self, server_ids):
            assert server_ids == ["srv_all"]
            return [_McpTool(id="tool_erp", server_id="srv_all", remote_name="erp_query")]

        async def select_by_id(self, tool_id: str):
            return _McpTool(id=tool_id, server_id="srv_all", remote_name="erp_query")

    class _IdentityBinder:
        def project_schema_for_model(self, schema):
            props = {k: v for k, v in schema.get("properties", {}).items() if k != "operator_no"}
            return {"type": "object", "properties": props}

    class _BuiltinExecutor:
        async def execute(self, **kwargs):
            return {
                "status": "ok",
                "code": "ok",
                "text": "A" * (AthenaToolExecutionBridge.MAX_OUTPUT_CHARS + 50),
                "artifacts": [{"file_id": "f1", "filename": "out.csv"}],
            }

    bridge = AthenaToolExecutionBridge(
        builtin_executor=_BuiltinExecutor(),  # type: ignore[arg-type]
        mcp_service=object(),  # type: ignore[arg-type]
        mcp_server_repository=_ServerRepository(),  # type: ignore[arg-type]
        mcp_tool_repository=_ToolRepository(),  # type: ignore[arg-type]
        mcp_transport_client=object(),  # type: ignore[arg-type]
        identity_binder=_IdentityBinder(),  # type: ignore[arg-type]
    )

    resolved = asyncio.run(bridge.resolve_run_tools(owner_id="u1", depth=0))
    names = {t["function"]["name"] for t in resolved.tools}
    assert {
        "knowledge_search",
        "save_user_memory",
        "list_session_files",
        "read_session_file",
        "sandbox_execute",
        "request_user_input",
        "dispatch_subagent",
        "erp_query",
    }.issubset(names)
    assert resolved.by_name["erp_query"].tool_kind == "mcp"
    assert resolved.by_name["erp_query"].result_labels_json == {"order_id": "订单号"}
    assert "operator_no" not in resolved.by_name["erp_query"].input_schema["properties"]

    # depth >= 1 时屏蔽 dispatch_subagent
    sub_resolved = asyncio.run(bridge.resolve_run_tools(owner_id="u1", depth=1))
    assert "dispatch_subagent" not in sub_resolved.by_name

    # execute_tool 校验 duration_ms、输出截断与产物透传
    outcome = asyncio.run(
        bridge.execute_tool(
            tool_kind="builtin",
            tool_id="builtin_sandbox_execute",
            tool_name="sandbox_execute",
            arguments={"runtime": "python", "script": "print(1)"},
            input_schema=resolved.by_name["sandbox_execute"].input_schema,
            run_id="run_1",
            session_id="sess_1",
            owner_id="u1",
            tool_call_id="tc_1",
        )
    )
    assert outcome["status"] == "ok"
    assert isinstance(outcome["duration_ms"], int) and outcome["duration_ms"] >= 0
    assert outcome["truncated"] is True
    assert len(outcome["text"]) == AthenaToolExecutionBridge.MAX_OUTPUT_CHARS
    assert outcome["artifacts"] == [{"file_id": "f1", "filename": "out.csv"}]
    assert outcome["safe_error_code"] is None
