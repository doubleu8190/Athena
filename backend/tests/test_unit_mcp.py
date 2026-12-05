"""Unit tests for MCP module: McpService, McpTransportClient, McpServerEntity, McpToolRepository."""

from __future__ import annotations

import asyncio
import json
from datetime import datetime, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock, MagicMock, patch

import httpx
import pytest
from mcp.client.mcp_transport_client import (
    MAX_DISCOVERED_TOOLS,
    MAX_DISCOVERY_PAGES,
    MAX_RESPONSE_BYTES,
    McpDiscoveredTool,
    McpToolDiscoveryResult,
    McpTransportClient,
    _build_stdio_environment,
    _extract_http_json_rpc,
    _map_http_error_code,
    _parse_sse_first_json_rpc,
    _read_jsonrpc_response,
    _terminate_subprocess,
)
from mcp.entity.mcp_server_entity import McpServerEntity
from mcp.entity.mcp_tool_entity import McpToolEntity
from mcp.model.mcp_models import (
    CreateMcpServerRequest,
    PatchMcpServerRequest,
    UpdateMcpServerRequest,
)
from mcp.repository.mcp_tool_repository import McpToolRepository
from mcp.service.mcp_service import McpService
from security.crypto.secret_cipher import SecretCipher
from security.model.auth_context import AuthContext
from web.domain_exception import DomainException


def _make_ctx(user_id: str = "usr_admin") -> AuthContext:
    user = SimpleNamespace(id=user_id, email="a@b.com", role="super_admin", status="active")
    return SimpleNamespace(user=user, session_id="sid_1")  # type: ignore[return-value]


def _make_cipher() -> SecretCipher:
    return SecretCipher(b"0" * 32, 1)


def _now() -> datetime:
    return datetime.now(timezone.utc)


# ---------------------------------------------------------------------------
# McpServerEntity property tests
# ---------------------------------------------------------------------------


def test_mcp_server_entity_properties() -> None:
    ent = McpServerEntity(
        id="mcps_1",
        name="s1",
        transport="http",
        config_json=None,  # type: ignore[arg-type]
        config_version=1,
        enabled=True,
        visibility_scope="company",
        created_by="u1",
        created_at=_now(),
        updated_at=_now(),
    )
    assert ent.endpoint_url is None
    assert ent.command is None
    assert ent.args == []
    assert ent.description is None

    ent.endpoint_url = "https://mcp.example.com"
    assert ent.endpoint_url == "https://mcp.example.com"
    ent.endpoint_url = None
    assert ent.endpoint_url is None

    ent.command = "python3"
    assert ent.command == "python3"
    ent.command = None
    assert ent.command is None

    ent.args = ["-m", "srv"]
    assert ent.args == ["-m", "srv"]
    ent.args = None  # type: ignore[assignment]
    assert ent.args == []

    ent.description = "desc"
    assert ent.description == "desc"
    ent.description = None
    assert ent.description is None


# ---------------------------------------------------------------------------
# McpService tests
# ---------------------------------------------------------------------------


def test_mcp_service_crud_patch_rediscover_and_errors() -> None:
    servers: dict[str, McpServerEntity] = {}
    tools_by_server: dict[str, list[McpToolEntity]] = {}

    server_repo = MagicMock()

    async def _insert(ent: McpServerEntity) -> None:
        servers[ent.id] = ent

    async def _update(ent: McpServerEntity) -> None:
        servers[ent.id] = ent

    async def _select_by_id(sid: str) -> McpServerEntity | None:
        return servers.get(sid)

    async def _list_active() -> list[McpServerEntity]:
        return [s for s in servers.values() if s.deleted_time is None]

    async def _soft_delete(sid: str, ts: datetime) -> None:
        if sid in servers:
            servers[sid].deleted_time = ts

    server_repo.insert = AsyncMock(side_effect=_insert)
    server_repo.update_entity = AsyncMock(side_effect=_update)
    server_repo.select_by_id = AsyncMock(side_effect=_select_by_id)
    server_repo.list_active = AsyncMock(side_effect=_list_active)
    server_repo.soft_delete = AsyncMock(side_effect=_soft_delete)

    tool_repo = MagicMock()
    tool_repo.list_by_server = AsyncMock(side_effect=lambda sid: list(tools_by_server.get(sid, [])))

    async def _replace_tools(sid: str, items: list[McpToolEntity]) -> None:
        tools_by_server[sid] = list(items)

    tool_repo.replace_server_tools = AsyncMock(side_effect=_replace_tools)

    access_policy = MagicMock()
    access_policy.require_manage_scope = AsyncMock()
    access_policy.can_read = AsyncMock(return_value=True)
    access_policy.can_manage = AsyncMock(return_value=True)

    transport = MagicMock()
    transport.list_tools_http = AsyncMock(
        return_value=McpToolDiscoveryResult(
            ok=True,
            code="mcp_ok",
            message="ok",
            tools=[
                McpDiscoveredTool("search", "Search docs", {"type": "object"}),
                McpDiscoveredTool("ping", "Ping", {}),
            ],
        )
    )
    transport.list_tools_stdio = AsyncMock(
        return_value=McpToolDiscoveryResult(
            ok=True,
            code="mcp_ok",
            message="ok",
            tools=[McpDiscoveredTool("local_tool", "Local", {})],
        )
    )

    svc = McpService(server_repo, tool_repo, access_policy, _make_cipher(), transport)
    ctx = _make_ctx()

    # Create HTTP server with secrets
    created = asyncio.run(
        svc.create_server(
            ctx,
            CreateMcpServerRequest(
                name="  Docs MCP  ",
                description="  desc  ",
                transport="streamable_http",
                endpoint_url="https://mcp.example.com/rpc",
                secrets={"Authorization": "Bearer tok"},
                visibility_scope="company",
            ),
        )
    )
    assert created.name == "Docs MCP"
    assert created.transport == "streamable_http"
    assert created.secrets[0].name == "Authorization"
    assert created.secrets[0].has_value is True

    # Create invalid scope / invalid transport fields
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_server(
                ctx,
                CreateMcpServerRequest(
                    name="Bad",
                    transport="http",
                    endpoint_url="https://x",
                    visibility_scope="invalid_scope",
                ),
            )
        )
    assert exc.value.status_code == 422

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_server(
                ctx,
                CreateMcpServerRequest(name="Bad", transport="http", endpoint_url="  "),
            )
        )
    assert exc.value.code == "mcp_config_invalid"

    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.create_server(
                ctx,
                CreateMcpServerRequest(name="Bad", transport="stdio", command=""),
            )
        )
    assert exc.value.code == "mcp_config_invalid"

    # list_servers and get_server
    listed = asyncio.run(svc.list_servers(ctx, page=1, page_size=10))
    assert listed.total == 1
    got = asyncio.run(svc.get_server(ctx, created.id))
    assert got.id == created.id

    # get_server permission denied
    access_policy.can_read = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_server(ctx, created.id))
    assert exc.value.status_code == 403
    access_policy.can_read = AsyncMock(return_value=True)

    # get_server not found
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.get_server(ctx, "mcps_missing"))
    assert exc.value.status_code == 404

    # update_server version conflict
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.update_server(
                ctx,
                created.id,
                UpdateMcpServerRequest(
                    name="New",
                    transport="http",
                    endpoint_url="https://mcp2.example.com",
                    expected_config_version=99,
                ),
            )
        )
    assert exc.value.status_code == 409

    # update_server happy path
    updated = asyncio.run(
        svc.update_server(
            ctx,
            created.id,
            UpdateMcpServerRequest(
                name="Updated",
                description="new desc",
                transport="http",
                endpoint_url="https://mcp2.example.com",
                secrets={"X-Api-Key": "k1", "X-Drop": "k2"},
                expected_config_version=1,
            ),
        )
    )
    assert updated.config_version == 2

    # patch_server empty mutation -> 422
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.patch_server(ctx, created.id, PatchMcpServerRequest()))
    assert exc.value.status_code == 422

    # patch_server version conflict -> 409
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc.patch_server(
                ctx,
                created.id,
                PatchMcpServerRequest(name="X", expected_config_version=1),
            )
        )
    assert exc.value.status_code == 409

    # patch_server with secrets_upsert, secrets_remove, visibility_scope, and rediscover
    patched = asyncio.run(
        svc.patch_server(
            ctx,
            created.id,
            PatchMcpServerRequest(
                name="Patched",
                description="patched desc",
                endpoint_url="https://mcp3.example.com",
                enabled=True,
                visibility_scope="company",
                secrets_remove=["X-Drop"],
                secrets_upsert={"X-New": "k3"},
                rediscover=True,
                expected_config_version=2,
            ),
        )
    )
    assert patched.config_version == 3
    assert len(patched.tools) == 2
    secret_names = {s.name for s in patched.secrets}
    assert secret_names == {"X-Api-Key", "X-New"}

    # patch_server switching transport (http -> stdio) preserves and re-seals secrets
    patched_transport = asyncio.run(
        svc.patch_server(
            ctx,
            created.id,
            PatchMcpServerRequest(
                transport="stdio",
                command="python3",
                args=["-m", "mcp_srv"],
                secrets_upsert={"STDIO_TOKEN": "s4"},
                expected_config_version=3,
            ),
        )
    )
    assert patched_transport.transport == "stdio"
    assert {s.name for s in patched_transport.secrets} == {"X-Api-Key", "X-New", "STDIO_TOKEN"}

    # update_server switching transport back (stdio -> http) without passing secrets re-seals existing secrets
    updated_back = asyncio.run(
        svc.update_server(
            ctx,
            created.id,
            UpdateMcpServerRequest(
                name="Patched",
                transport="http",
                endpoint_url="https://mcp3.example.com",
                expected_config_version=4,
            ),
        )
    )
    assert updated_back.transport == "streamable_http"
    assert {s.name for s in updated_back.secrets} == {"X-Api-Key", "X-New", "STDIO_TOKEN"}

    # set_server_enabled conflict & success
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.set_server_enabled(ctx, created.id, False, expected_config_version=1))
    assert exc.value.status_code == 409

    disabled = asyncio.run(svc.set_server_enabled(ctx, created.id, False, expected_config_version=5))
    assert disabled.enabled is False
    assert disabled.config_version == 6

    # list_server_tools pagination
    tool_page = asyncio.run(svc.list_server_tools(ctx, created.id, page=1, page_size=1))
    assert tool_page.total == 2
    assert len(tool_page.items) == 1

    # rediscover preserves previous metadata and handles failure
    tools_by_server[created.id][0].display_name = "Custom Search"
    tools_by_server[created.id][0].requires_approval = False
    rediscovered = asyncio.run(svc.rediscover_server(ctx, created.id))
    assert any(t.display_name == "Custom Search" and t.requires_approval is False for t in rediscovered.tools)

    transport.list_tools_http = AsyncMock(
        return_value=McpToolDiscoveryResult(ok=False, code="mcp_timeout", message="timeout")
    )
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.rediscover_server(ctx, created.id))
    assert exc.value.status_code == 502

    # stdio server creation + rediscover
    stdio_srv = asyncio.run(
        svc.create_server(
            ctx,
            CreateMcpServerRequest(
                name="Stdio MCP",
                transport="stdio",
                command="python3",
                args=["-m", "server"],
            ),
        )
    )
    assert stdio_srv.transport == "stdio"
    stdio_re = asyncio.run(svc.rediscover_server(ctx, stdio_srv.id))
    assert len(stdio_re.tools) == 1

    # Missing cipher when sealing/opening secrets -> 503
    svc_no_cipher = McpService(server_repo, tool_repo, access_policy, None, transport)
    with pytest.raises(DomainException) as exc:
        asyncio.run(
            svc_no_cipher.create_server(
                ctx,
                CreateMcpServerRequest(
                    name="Sec",
                    transport="http",
                    endpoint_url="https://x",
                    secrets={"k": "v"},
                ),
            )
        )
    assert exc.value.status_code == 503

    # _to_response gracefully handles undecryptable secrets when cipher is missing
    resp_no_cipher = asyncio.run(svc_no_cipher.get_server(ctx, created.id))
    assert resp_no_cipher.secrets == []

    # can_manage denied -> 403
    access_policy.can_manage = AsyncMock(return_value=False)
    with pytest.raises(DomainException) as exc:
        asyncio.run(svc.delete_server(ctx, created.id))
    assert exc.value.status_code == 403
    access_policy.can_manage = AsyncMock(return_value=True)

    # delete_server
    asyncio.run(svc.delete_server(ctx, created.id))
    assert servers[created.id].deleted_time is not None


# ---------------------------------------------------------------------------
# McpTransportClient helper & protocol tests
# ---------------------------------------------------------------------------


def test_mcp_transport_helpers() -> None:
    # _build_stdio_environment
    env = _build_stdio_environment({"API_TOKEN": "abc"})
    assert env["API_TOKEN"] == "abc"
    for bad in [{"": "v"}, {"A=B": "v"}, {"A\x00": "v"}, {"A": "v\x00"}]:
        with pytest.raises(ValueError):
            _build_stdio_environment(bad)

    # _parse_sse_first_json_rpc
    sse = b": keepalive\n\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}\n\n"
    assert _parse_sse_first_json_rpc(sse)["id"] == 1

    sse_eof = b"data: {\"jsonrpc\":\"2.0\",\"id\":2}\n"
    assert _parse_sse_first_json_rpc(sse_eof)["id"] == 2

    with pytest.raises(ValueError, match="mcp_sse_empty"):
        _parse_sse_first_json_rpc(b": only comment\n\n")

    with pytest.raises(ValueError, match="mcp_response_too_large"):
        _parse_sse_first_json_rpc(b"x" * (MAX_RESPONSE_BYTES + 1))

    # _extract_http_json_rpc
    resp_json = httpx.Response(200, json={"jsonrpc": "2.0", "id": 1})
    assert _extract_http_json_rpc(resp_json)["id"] == 1

    resp_list = httpx.Response(200, json=[1, 2])
    with pytest.raises(ValueError, match="mcp_jsonrpc_invalid"):
        _extract_http_json_rpc(resp_list)

    resp_sse = httpx.Response(
        200,
        content=b"data: {\"jsonrpc\":\"2.0\",\"id\":3}\n\n",
        headers={"Content-Type": "text/event-stream"},
    )
    assert _extract_http_json_rpc(resp_sse)["id"] == 3

    resp_big = httpx.Response(200, content=b"a" * (MAX_RESPONSE_BYTES + 1))
    with pytest.raises(ValueError, match="mcp_response_too_large"):
        _extract_http_json_rpc(resp_big)

    # _map_http_error_code
    assert _map_http_error_code(302) == "mcp_redirect_rejected"
    assert _map_http_error_code(401) == "mcp_access_denied"
    assert _map_http_error_code(403) == "mcp_access_denied"
    assert _map_http_error_code(500) == "mcp_http_error"


def test_mcp_transport_http_call_and_discovery() -> None:
    client = McpTransportClient()

    class _FakeAsyncClient:
        def __init__(self, responses: list[httpx.Response | Exception]) -> None:
            self._responses = list(responses)

        async def __aenter__(self) -> _FakeAsyncClient:
            return self

        async def __aexit__(self, *args: Any) -> None:
            return None

        async def post(self, url: str, headers: Any = None, json: Any = None) -> httpx.Response:
            nxt = self._responses.pop(0)
            if isinstance(nxt, Exception):
                raise nxt
            return nxt

    # call_http happy path with Mcp-Session-Id & empty 202 notification
    fake_ok = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}, headers={"Mcp-Session-Id": "s1"}),
            httpx.Response(202, content=b""),
            httpx.Response(
                200,
                json={
                    "jsonrpc": "2.0",
                    "id": 2,
                    "result": {
                        "content": [{"type": "text", "text": "hello"}],
                        "structuredContent": {"k": 1},
                        "isError": False,
                    },
                },
            ),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_ok):
        res = asyncio.run(client.call_http("https://mcp.test/rpc", "echo", {"x": 1}, headers={"X-A": "1"}))
    assert res.ok is True
    assert res.text == "hello"
    assert res.structured == {"k": 1}

    # call_http init error & remote error & timeout & transport error
    fake_init_err = _FakeAsyncClient(
        [httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "error": {"message": "bad init"}})]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_init_err):
        res = asyncio.run(client.call_http("https://mcp.test/rpc", "echo", {}))
    assert res.ok is False and res.code == "mcp_remote_error"

    fake_notif_err = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}),
            httpx.Response(403, content=b""),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_notif_err):
        res = asyncio.run(client.call_http("https://mcp.test/rpc", "echo", {}))
    assert res.ok is False and res.code == "mcp_access_denied"

    fake_timeout = _FakeAsyncClient([httpx.ReadTimeout("timed out")])
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_timeout):
        res = asyncio.run(client.call_http("https://mcp.test/rpc", "echo", {}))
    assert res.ok is False and res.code == "mcp_timeout"

    fake_boom = _FakeAsyncClient([RuntimeError("boom")])
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_boom):
        res = asyncio.run(client.call_http("https://mcp.test/rpc", "echo", {}))
    assert res.ok is False and res.code == "mcp_transport_error"

    # list_tools_http pagination + cursor loop + tool limit
    fake_paged = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}),
            httpx.Response(202, content=b""),
            httpx.Response(
                200,
                json={
                    "jsonrpc": "2.0",
                    "id": 2,
                    "result": {
                        "tools": [
                            {"name": "t1", "description": "d1", "inputSchema": {"type": "object"}},
                            {"name": ""},
                            "not-a-dict",
                        ],
                        "nextCursor": "c2",
                    },
                },
            ),
            httpx.Response(
                200,
                json={"jsonrpc": "2.0", "id": 3, "result": {"tools": [{"name": "t2"}]}},
            ),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_paged):
        disc = asyncio.run(client.list_tools_http("https://mcp.test/rpc"))
    assert disc.ok is True
    assert [t.remote_name for t in disc.tools] == ["t1", "t2"]

    # cursor loop detection
    fake_loop = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}),
            httpx.Response(202, content=b""),
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 2, "result": {"tools": [], "nextCursor": "c1"}}),
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 3, "result": {"tools": [], "nextCursor": "c1"}}),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_loop):
        disc = asyncio.run(client.list_tools_http("https://mcp.test/rpc"))
    assert disc.ok is False and disc.code == "mcp_discovery_cursor_loop"

    # tool limit exceeded
    too_many = [{"name": f"t{i}"} for i in range(MAX_DISCOVERED_TOOLS + 1)]
    fake_limit = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}),
            httpx.Response(202, content=b""),
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 2, "result": {"tools": too_many}}),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_limit):
        disc = asyncio.run(client.list_tools_http("https://mcp.test/rpc"))
    assert disc.ok is False and disc.code == "mcp_discovery_tool_limit"

    # remote error & timeout on list_tools_http
    fake_rem_err = _FakeAsyncClient(
        [
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 1, "result": {}}),
            httpx.Response(202, content=b""),
            httpx.Response(200, json={"jsonrpc": "2.0", "id": 2, "error": {"message": "denied"}}),
        ]
    )
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_rem_err):
        disc = asyncio.run(client.list_tools_http("https://mcp.test/rpc"))
    assert disc.ok is False and disc.code == "mcp_remote_error"

    fake_disc_to = _FakeAsyncClient([httpx.ReadTimeout("to")])
    with patch("mcp.client.mcp_transport_client.HttpClientConfig.create_async_client", return_value=fake_disc_to):
        disc = asyncio.run(client.list_tools_http("https://mcp.test/rpc"))
    assert disc.ok is False and disc.code == "mcp_timeout"


def test_mcp_transport_stdio_and_subprocess_cleanup() -> None:
    client = McpTransportClient()

    # Invalid env -> immediate error
    res_bad_env = asyncio.run(client.call_stdio("echo", [], "t", {}, env={"BAD=KEY": "1"}))
    assert res_bad_env.ok is False and res_bad_env.code == "mcp_stdio_environment_invalid"

    disc_bad_env = asyncio.run(client.list_tools_stdio("echo", [], env={"BAD=KEY": "1"}))
    assert disc_bad_env.ok is False and disc_bad_env.code == "mcp_stdio_environment_invalid"

    class _FakeStdin:
        def __init__(self) -> None:
            self.buf: list[bytes] = []
            self._closing = False

        def write(self, data: bytes) -> None:
            self.buf.append(data)

        async def drain(self) -> None:
            return None

        def is_closing(self) -> bool:
            return self._closing

        def close(self) -> None:
            self._closing = True

    def _make_proc(lines: list[bytes], returncode: int | None = None) -> MagicMock:
        reader = asyncio.StreamReader()
        for ln in lines:
            reader.feed_data(ln)
        reader.feed_eof()
        proc = MagicMock()
        proc.stdin = _FakeStdin()
        proc.stdout = reader
        proc.returncode = returncode
        proc.terminate = MagicMock()
        proc.kill = MagicMock()
        proc.wait = AsyncMock(return_value=0)
        return proc

    async def _run_stdio_scenarios() -> None:
        # call_stdio success (skips debug log + notification)
        proc_ok = _make_proc(
            [
                b"debug noise\n",
                b"\n",
                b'{"jsonrpc":"2.0","method":"notifications/log"}\n',
                b'{"jsonrpc":"2.0","id":1,"result":{}}\n',
                b'{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"ok!"}],"isError":false}}\n',
            ]
        )
        with patch("asyncio.create_subprocess_exec", AsyncMock(return_value=proc_ok)):
            res = await client.call_stdio("fake", [], "ping", {})
        assert res.ok is True and res.text == "ok!"

        # call_stdio EOF
        proc_eof = _make_proc([])
        with patch("asyncio.create_subprocess_exec", AsyncMock(return_value=proc_eof)):
            res = await client.call_stdio("fake", [], "ping", {})
        assert res.ok is False and res.code == "mcp_protocol_error"

        # list_tools_stdio success & remote error & EOF
        proc_list = _make_proc(
            [
                b'{"jsonrpc":"2.0","id":1,"result":{}}\n',
                b'{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"a","description":"d"}]}}\n',
            ]
        )
        with patch("asyncio.create_subprocess_exec", AsyncMock(return_value=proc_list)):
            disc = await client.list_tools_stdio("fake", [])
        assert disc.ok is True and len(disc.tools) == 1

        proc_list_err = _make_proc(
            [
                b'{"jsonrpc":"2.0","id":1,"result":{}}\n',
                b'{"jsonrpc":"2.0","id":2,"error":{"message":"fail"}}\n',
            ]
        )
        with patch("asyncio.create_subprocess_exec", AsyncMock(return_value=proc_list_err)):
            disc = await client.list_tools_stdio("fake", [])
        assert disc.ok is False and disc.code == "mcp_remote_error"

        # _terminate_subprocess kill fallback on TimeoutError
        proc_stuck = _make_proc([], returncode=None)
        proc_stuck.wait = AsyncMock(side_effect=[TimeoutError(), 0])
        await _terminate_subprocess(proc_stuck)
        proc_stuck.kill.assert_called_once()

    asyncio.run(_run_stdio_scenarios())


# ---------------------------------------------------------------------------
# McpToolRepository tests (mocked AsyncSession)
# ---------------------------------------------------------------------------


def test_mcp_tool_repository_methods() -> None:
    session = MagicMock()
    session.__aenter__ = AsyncMock(return_value=session)
    session.__aexit__ = AsyncMock(return_value=None)

    tx = MagicMock()
    tx.__aenter__ = AsyncMock(return_value=tx)
    tx.__aexit__ = AsyncMock(return_value=None)
    session.begin.return_value = tx

    t1 = SimpleNamespace(id="t1", server_id="s1", requires_approval=True)
    t2 = SimpleNamespace(id="t2", server_id="s1", requires_approval=True)

    exec_res = MagicMock()
    exec_res.scalars.return_value.all.return_value = [t1, t2]
    session.execute = AsyncMock(return_value=exec_res)
    session.get = AsyncMock(return_value=t1)
    session.merge = AsyncMock()
    session.add = MagicMock()

    repo = McpToolRepository(lambda: session)  # type: ignore[arg-type]

    assert asyncio.run(repo.list_by_server("s1")) == [t1, t2]
    assert asyncio.run(repo.list_enabled_by_servers([])) == []
    assert asyncio.run(repo.list_enabled_by_servers(["s1"])) == [t1, t2]
    assert asyncio.run(repo.select_by_id("t1")) is t1
    assert asyncio.run(repo.list_all()) == [t1, t2]
    asyncio.run(repo.update_entity(t1))  # type: ignore[arg-type]
    session.merge.assert_awaited_once()

    # batch_update_approval: empty, missing ID, and full match
    assert asyncio.run(repo.batch_update_approval([], False, _now())) == []
    assert asyncio.run(repo.batch_update_approval(["t1", "t2", "t3"], False, _now())) == []
    updated = asyncio.run(repo.batch_update_approval(["t2", "t1", "t2"], False, _now()))
    assert [u.id for u in updated] == ["t2", "t1"]
    assert t1.requires_approval is False and t2.requires_approval is False

    # replace_server_tools
    asyncio.run(repo.replace_server_tools("s1", [t1]))  # type: ignore[list-item]
    session.add.assert_called_once_with(t1)
