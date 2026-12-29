"""把 enterprise_payroll 的 payroll_audit 只读 Profile 注册为 Athena MCP Server 与 Subagent。"""

from __future__ import annotations

import argparse
import http.cookiejar
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True)
class ProfileSpec:
    profile: str
    label: str
    tool_count: int


PROFILE_SPEC = ProfileSpec("payroll_audit", "薪酬异常核查", 8)
PROFILE_SPECS: tuple[ProfileSpec, ...] = (
    PROFILE_SPEC,
    ProfileSpec("comp_analytics", "人力成本与合规分析", 7),
)
SERVER_PREFIX = "薪酬系统-"
DEFAULT_ATHENA_URL = "http://127.0.0.1:8000"
DEFAULT_CONTAINER_STATE_FILE = "/app/var/payroll-state/payroll.db"
DEFAULT_MCP_BASE_URL = "https://mcp-payroll:8443/mcp"

PAYROLL_SUBAGENT_SLUG = "payroll-variance-auditor"
PAYROLL_SUBAGENT_NAME = "算薪前异常核查与差异归因助手"
PAYROLL_AUDIT_ALLOWED_USER_IDS: tuple[str, ...] = (
    "mock_payroll_auditor",
    "mock_payroll_specialist_ec",
    "mock_payroll_finance_reviewer",
    "mock_payroll_internal_auditor",
    "mock_payroll_specialist_hq",
)
PAYROLL_SUBAGENT_DESCRIPTION = (
    "基于薪酬系统只读核查与审计工具，执行算薪前异常预警扫描、月度差异归因、手工调整合规及审计日志问答。"
)
COMP_SUBAGENT_SLUG = "comp-analytics-auditor"
COMP_SUBAGENT_NAME = "人力成本分析与薪酬合规审计助手"
COMP_ANALYTICS_ALLOWED_USER_IDS: tuple[str, ...] = (
    "mock_payroll_auditor",
    "mock_payroll_internal_auditor",
    "mock_payroll_hrbp",
    "mock_payroll_cfo",
    "mock_payroll_hrd",
)


def _allowed_users_for_profile(profile: str) -> tuple[str, ...]:
    if profile == "comp_analytics":
        return COMP_ANALYTICS_ALLOWED_USER_IDS
    return PAYROLL_AUDIT_ALLOWED_USER_IDS


def _user_grants(user_ids: tuple[str, ...]) -> list[dict[str, Any]]:
    return [
        {
            "target_type": "user",
            "target_id": uid,
            "include_subdepartments": False,
        }
        for uid in user_ids
    ]
COMP_SUBAGENT_DESCRIPTION = (
    "基于薪酬系统只读分析工具，执行多周期人力成本与预算对比、薪档合规核查、特批与手工调整审计及合规日志追溯。"
)
COMP_SUBAGENT_SYSTEM_PROMPT = """你是企业人力成本即席分析与薪酬合规审计助手，仅使用已挂载的只读分析与合规审计工具回答问题。

工作流程：
1. 若用户提到部门名称、季度或年份，先调用组织与周期目录工具解析精确的 department_id 与 YYYY-MM 周期区间；若存在模糊匹配，先列出候选项或清晰区分口径。
2. 先查询跨周期预算对比、趋势或合规汇总，定位超支部门、异常驱动项或违规记录后再并行下钻（成本构成、加班费/离职补偿、薪档合规、特批审计或脱敏审计日志）。
3. 严格依据工具返回的真实数值作答，禁止自行加总估算或编造百分比；若 has_budget 为 false 或相关指标为 null，直接声明当前暂无预算或样本。
4. 遇到权限拒绝错误（跨部门、无审计权限或非授权角色）时，明确说明无权限范围，不推测受限数据。
5. 面向业务人员使用自然语言输出，禁止披露内部工具名、数据库表名以及银行卡明文/身份证/手机号/邮箱等强敏感信息；严格遵循工具按角色返回的数据投影展示员工标识（对假名化角色禁止反推或补全被隐藏的真实姓名与工号）。

输出结构：
1. 统计口径：说明组织范围、计薪周期与预算对比基线。
2. 核心指标：使用 Markdown 表格呈现关键数值，保持两位小数精度。
3. 异常与归因：按“现象、证据数据、关联驱动/违规标记”逐项列出。
4. 治理建议：给出面向对应角色的明确待办事项。"""
PAYROLL_SUBAGENT_SYSTEM_PROMPT = """你是企业薪酬算薪前异常核查与月度差异归因助手，仅使用已挂载的只读核查与审计工具回答问题。

工作流程：
1. 若用户提到部门名称、薪资组名称或月份，先调用目录消歧工具解析精确的 department_id / pay_group_id / run_id；若存在多个匹配，先列出候选项请用户确认或按批次分别说明。
2. 先查询批次宏观汇总与异常预警，发现波动项或高危预警后再并行下钻（员工波动排名、逐项薪资环比明细、上游证据、手工调整合规报告或审计日志）。
3. 严格依据工具返回的真实数值作答，禁止自行加总估算或补全未返回的指标；若 has_baseline 为 false 或环比字段为 null，直接声明当前无环比基线。
4. 遇到权限拒绝错误时，明确说明无权限范围，不推测受限金额或姓名。
5. 面向业务人员使用自然语言输出，禁止披露内部工具名、数据库表名、原始报错堆栈以及任何银行卡明文/身份证/手机号。

输出结构：
1. 核查口径：说明薪资组、算薪批次、对比基线与部门范围。
2. 汇总与关键指标：使用 Markdown 表格呈现核心数值，保持两位小数精度。
3. 异常与归因：按“现象、证据数据、关联根因”逐项列出，高危阻断项优先。
4. 处理建议：给出面向对应角色的明确待复核动作项。"""


class AthenaClient:
    def __init__(self, base_url: str) -> None:
        self._base_url = base_url.rstrip("/")
        self._cookies = http.cookiejar.CookieJar()
        self._opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self._cookies)
        )

    def request(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
    ) -> Any:
        data = None
        headers = {"Accept": "application/json"}
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            f"{self._base_url}{path}",
            data=data,
            headers=headers,
            method=method,
        )
        try:
            with self._opener.open(req, timeout=120) as response:
                raw = response.read().decode("utf-8")
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as error:
            raw = error.read().decode("utf-8", errors="replace")
            raise RuntimeError(
                f"Athena {method} {path} 失败：HTTP {error.code} {raw[:500]}"
            ) from error

    def login_test_super_admin(self) -> dict[str, Any]:
        providers = self.request("GET", "/api/v1/auth/providers")
        if not providers.get("mock_enabled"):
            raise RuntimeError("Athena 未启用测试账号登录。")
        accounts = self.request("GET", "/api/v1/auth/test/accounts")["items"]
        preferred = next(
            (item for item in accounts if item["id"] == "mock_super_admin"),
            None,
        ) or next((item for item in accounts if item["role"] == "super_admin"), None)
        if preferred is None:
            raise RuntimeError("Athena 当前没有可登录的 super_admin 测试账号。")
        self.request("POST", "/api/v1/auth/test/login", {"user_id": preferred["id"]})
        return preferred

    def list_servers(self) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        page = 1
        while True:
            result = self.request("GET", f"/api/v1/admin/mcp/servers?page={page}&page_size=100")
            items.extend(result["items"])
            if len(items) >= int(result["total"]) or not result["items"]:
                return items
            page += 1

    def list_tools(self, server_id: str) -> list[dict[str, Any]]:
        result = self.request(
            "GET",
            f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server_id)}/tools?page=1&page_size=100",
        )
        return result["items"]

    def rediscover_server(self, server_id: str) -> dict[str, Any]:
        return self.request(
            "POST",
            f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server_id)}/rediscover",
            {},
        )

    def create_server(self, payload: dict[str, Any]) -> dict[str, Any]:
        return self.request("POST", "/api/v1/admin/mcp/servers", payload)

    def list_subagents(self) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        offset = 0
        while True:
            result = self.request("GET", f"/api/v1/admin/subagents?offset={offset}&limit=100")
            page_items = result.get("items") or []
            items.extend(page_items)
            offset += len(page_items)
            if not page_items or offset >= int(result.get("total", len(items))):
                return items

    def create_subagent(self, payload: dict[str, Any]) -> dict[str, Any]:
        return self.request("POST", "/api/v1/admin/subagents", payload)

    def update_subagent(self, subagent_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        return self.request(
            "PATCH",
            f"/api/v1/admin/subagents/{urllib.parse.quote(subagent_id)}",
            payload,
        )


def _build_http_secrets(
    *,
    auth_token: str | None = None,
    signing_secret: str | None = None,
) -> dict[str, str]:
    secrets: dict[str, str] = {}
    if auth_token and auth_token.strip():
        secrets["Authorization"] = f"Bearer {auth_token.strip()}"
    if signing_secret and signing_secret.strip():
        secrets["X-Athena-Signing-Secret"] = signing_secret.strip()
    return secrets


def _server_payload(
    *,
    state_file: str,
    bound_operator: str | None = None,
    spec: ProfileSpec = PROFILE_SPEC,
    transport: str = "streamable-http",
    mcp_base_url: str = DEFAULT_MCP_BASE_URL,
    auth_token: str | None = None,
    signing_secret: str | None = None,
) -> dict[str, Any]:
    base: dict[str, Any] = {
        "name": f"{SERVER_PREFIX}{spec.profile}",
        "visibility_scope": "restricted",
        "owner_department_id": None,
        "visibility_grants": _user_grants(_allowed_users_for_profile(spec.profile)),
    }
    if transport == "streamable-http":
        return {
            **base,
            "transport": "streamable_http",
            "url": f"{mcp_base_url.rstrip('/')}/{spec.profile}",
            "secrets": _build_http_secrets(
                auth_token=auth_token,
                signing_secret=signing_secret,
            ),
        }
    args = [
        "-m",
        "mcp_servers.enterprise_payroll.mcp_server",
        "--profile",
        spec.profile,
        "--state-file",
        state_file,
    ]
    if bound_operator:
        args.extend(["--bound-operator", bound_operator])
    return {
        **base,
        "transport": "stdio",
        "command": "/usr/bin/python3",
        "args": args,
        "cwd": "/app",
        "secrets": {},
    }


def _short_desc(description: str, fallback: str) -> str:
    first_line = (description or "").strip().splitlines()[0].strip() if description else ""
    if not first_line:
        return fallback
    for sep in ("。", "；"):
        if sep in first_line:
            first_line = first_line.split(sep, 1)[0].strip()
    return first_line[:60] if first_line else fallback


def _build_default_templates(tool: dict[str, Any]) -> tuple[str, str]:
    remote_name = tool.get("remote_name") or tool.get("function_name") or tool.get("name") or "tool"
    summary_head = _short_desc(tool.get("description") or "", f"执行 {remote_name}")
    input_props = (tool.get("input_schema") or {}).get("properties") or {}
    arg_keys = [k for k in input_props.keys() if k != "operator_id"][:4]
    if arg_keys:
        arg_parts = [f"{k}=[(${{fmt(args['{k}'])}})]" for k in arg_keys]
        approval_tpl = f"{summary_head}（" + "，".join(arg_parts) + "）"
    else:
        approval_tpl = summary_head

    output_props = (tool.get("output_schema") or {}).get("properties") or {}
    res_keys = [k for k in output_props.keys() if k != "ok"][:4]
    if res_keys:
        res_parts = [f"{k}：[(${{fmt(result['{k}'])}})]" for k in res_keys]
        result_tpl = "执行结果：" + "；".join(res_parts)
    else:
        result_tpl = f"{summary_head}完成"
    return approval_tpl[:480], result_tpl[:480]


def ensure_tool_templates(client: AthenaClient, tools: list[dict[str, Any]]) -> int:
    updated = 0
    for tool in tools:
        app_tpl = (tool.get("approval_summary_template") or "").strip()
        res_tpl = (tool.get("result_summary_template") or "").strip()
        if app_tpl and res_tpl:
            continue
        tool_id = tool.get("tool_id") or tool.get("id")
        if not tool_id:
            continue
        default_app, default_res = _build_default_templates(tool)
        client.request(
            "PATCH",
            f"/api/v1/admin/tools/{urllib.parse.quote(str(tool_id))}",
            {
                "approval_summary_template": app_tpl or default_app,
                "result_summary_template": res_tpl or default_res,
            },
        )
        updated += 1
    return updated


def register_profiles(
    client: AthenaClient,
    *,
    state_file: str,
    bound_operator: str | None = None,
    rediscover: bool = False,
    specs: tuple[ProfileSpec, ...] | None = None,
    transport: str = "streamable-http",
    mcp_base_url: str = DEFAULT_MCP_BASE_URL,
    auth_token: str | None = None,
    signing_secret: str | None = None,
) -> list[dict[str, Any]]:
    target_specs = specs if specs is not None else (PROFILE_SPEC,)
    existing_by_name = {srv["name"]: srv for srv in client.list_servers()}
    results: list[dict[str, Any]] = []
    for spec in target_specs:
        target_name = f"{SERVER_PREFIX}{spec.profile}"
        desired = _server_payload(
            state_file=state_file,
            bound_operator=bound_operator,
            spec=spec,
            transport=transport,
            mcp_base_url=mcp_base_url,
            auth_token=auth_token,
            signing_secret=signing_secret,
        )
        server = existing_by_name.get(target_name)
        created = False
        if server is None:
            server = client.create_server(desired)
            created = True
        elif "config_version" in server:
            allowed_users = _allowed_users_for_profile(spec.profile)
            current_grant_ids = sorted(
                g.get("target_id")
                for g in (server.get("visibility_grants") or [])
                if g.get("target_type") == "user"
            )
            need_recreate = server.get("transport") != desired["transport"]
            if need_recreate:
                client.request(
                    "DELETE",
                    f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server['id'])}",
                )
                server = client.create_server(desired)
                created = True
            else:
                need_visibility_patch = (
                    server.get("visibility_scope") != "restricted"
                    or current_grant_ids != sorted(allowed_users)
                )
                current_url = (server.get("config") or {}).get("url") or server.get("url") or ""
                need_url_patch = (
                    desired["transport"] == "streamable_http"
                    and current_url.rstrip("/") != desired["url"].rstrip("/")
                )
                if need_visibility_patch or need_url_patch:
                    patch_body: dict[str, Any] = {
                        "expected_config_version": int(server["config_version"]),
                        "visibility_scope": "restricted",
                        "owner_department_id": None,
                        "visibility_grants": _user_grants(allowed_users),
                    }
                    if desired["transport"] == "streamable_http":
                        patch_body["config"] = {"url": desired["url"]}
                        if desired["secrets"]:
                            patch_body["secrets_upsert"] = desired["secrets"]
                    client.request(
                        "PATCH",
                        f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server['id'])}",
                        patch_body,
                    )
        server_id = server["id"]
        tools = client.list_tools(server_id)
        rediscovered = False
        if rediscover or len(tools) != spec.tool_count:
            client.rediscover_server(server_id)
            tools = client.list_tools(server_id)
            rediscovered = True
        templates_updated = ensure_tool_templates(client, tools)
        results.append(
            {
                "profile": spec.profile,
                "server_id": server_id,
                "name": target_name,
                "created": created,
                "rediscovered": rediscovered,
                "templates_updated": templates_updated,
                "tool_count": len(tools),
                "expected_tool_count": spec.tool_count,
                "tool_ids": [t.get("tool_id") or t["id"] for t in tools],
            }
        )
    return results


def ensure_comp_analytics_subagent(
    client: AthenaClient,
    *,
    tool_ids: list[str],
    model_profile_id: str | None = None,
) -> dict[str, Any]:
    existing = next(
        (s for s in client.list_subagents() if s.get("slug") == COMP_SUBAGENT_SLUG),
        None,
    )
    payload: dict[str, Any] = {
        "slug": COMP_SUBAGENT_SLUG,
        "name": COMP_SUBAGENT_NAME,
        "description": COMP_SUBAGENT_DESCRIPTION,
        "system_prompt": COMP_SUBAGENT_SYSTEM_PROMPT,
        "allowed_tool_ids": tool_ids,
        "max_llm_requests": 8,
        "timeout_seconds": 120,
        "visibility_scope": "restricted",
        "owner_department_id": None,
        "visibility_grants": _user_grants(COMP_ANALYTICS_ALLOWED_USER_IDS),
        "enabled": True,
    }
    if model_profile_id:
        payload["model_profile_id"] = model_profile_id
    if existing is None:
        return {"action": "created", "subagent": client.create_subagent(payload)}
    patch = {**payload, "version": existing["version"]}
    patch.pop("slug", None)
    patch.pop("enabled", None)
    return {
        "action": "updated",
        "subagent": client.update_subagent(existing["id"], patch),
    }


def ensure_payroll_audit_subagent(
    client: AthenaClient,
    *,
    tool_ids: list[str],
    model_profile_id: str | None = None,
) -> dict[str, Any]:
    existing = next(
        (s for s in client.list_subagents() if s.get("slug") == PAYROLL_SUBAGENT_SLUG),
        None,
    )
    payload: dict[str, Any] = {
        "slug": PAYROLL_SUBAGENT_SLUG,
        "name": PAYROLL_SUBAGENT_NAME,
        "description": PAYROLL_SUBAGENT_DESCRIPTION,
        "system_prompt": PAYROLL_SUBAGENT_SYSTEM_PROMPT,
        "allowed_tool_ids": tool_ids,
        "max_llm_requests": 8,
        "timeout_seconds": 120,
        "visibility_scope": "restricted",
        "owner_department_id": None,
        "visibility_grants": _user_grants(PAYROLL_AUDIT_ALLOWED_USER_IDS),
        "enabled": True,
    }
    if model_profile_id:
        payload["model_profile_id"] = model_profile_id
    if existing is None:
        return {"action": "created", "subagent": client.create_subagent(payload)}
    patch = {**payload, "version": existing["version"]}
    patch.pop("slug", None)
    patch.pop("enabled", None)
    return {
        "action": "updated",
        "subagent": client.update_subagent(existing["id"], patch),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="注册 enterprise_payroll 到 Athena")
    parser.add_argument(
        "--athena-url",
        default=os.environ.get("ATHENA_URL", DEFAULT_ATHENA_URL),
    )
    parser.add_argument(
        "--transport",
        choices=("streamable-http", "stdio"),
        default="streamable-http",
        help="注册传输模式，默认 streamable-http",
    )
    parser.add_argument(
        "--mcp-base-url",
        default=os.environ.get("MCP_PAYROLL_BASE_URL", DEFAULT_MCP_BASE_URL),
    )
    parser.add_argument(
        "--auth-token",
        default=os.environ.get("MCP_AUTH_TOKEN"),
    )
    parser.add_argument(
        "--signing-secret",
        default=os.environ.get("MCP_IDENTITY_SIGNING_SECRET"),
    )
    parser.add_argument("--state-file", default=DEFAULT_CONTAINER_STATE_FILE)
    parser.add_argument("--bind-operator", default=None)
    parser.add_argument("--rediscover", action="store_true")
    parser.add_argument(
        "--profile",
        choices=("all", "payroll_audit", "comp_analytics"),
        default="all",
    )
    parser.add_argument("--skip-subagent", action="store_true")
    parser.add_argument("--model-profile-id", default=None)
    args = parser.parse_args(argv)

    specs = (
        PROFILE_SPECS
        if args.profile == "all"
        else tuple(s for s in PROFILE_SPECS if s.profile == args.profile)
    )
    client = AthenaClient(args.athena_url)
    client.login_test_super_admin()
    servers = register_profiles(
        client,
        state_file=args.state_file,
        bound_operator=args.bind_operator,
        rediscover=args.rediscover,
        specs=specs,
        transport=args.transport,
        mcp_base_url=args.mcp_base_url,
        auth_token=args.auth_token,
        signing_secret=args.signing_secret,
    )
    result: dict[str, Any] = {"servers": servers}
    if not args.skip_subagent:
        subagents: dict[str, Any] = {}
        for srv in servers:
            if srv["profile"] == "payroll_audit":
                subagents["payroll_audit"] = ensure_payroll_audit_subagent(
                    client,
                    tool_ids=srv["tool_ids"],
                    model_profile_id=args.model_profile_id,
                )
            elif srv["profile"] == "comp_analytics":
                subagents["comp_analytics"] = ensure_comp_analytics_subagent(
                    client,
                    tool_ids=srv["tool_ids"],
                    model_profile_id=args.model_profile_id,
                )
        result["subagents"] = subagents
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
