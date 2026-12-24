"""把 enterprise_recruitment 的 8 个 Profile 注册为当前测试环境 Athena 的 MCP Server。"""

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


PROFILE_SPECS: tuple[ProfileSpec, ...] = (
    ProfileSpec("recruiter", "招聘专员", 9),
    ProfileSpec("hiring_manager", "用人主管", 7),
    ProfileSpec("interviewer", "面试官", 5),
    ProfileSpec("approver", "审批人", 6),
    ProfileSpec("vendor_ops", "供应商运营", 8),
    ProfileSpec("campus_ops", "校招运营", 6),
    ProfileSpec("analytics", "招聘数据分析", 7),
    ProfileSpec("sim_admin", "仿真控制", 7),
)

SERVER_PREFIX = "招聘系统-"
DEFAULT_ATHENA_URL = "http://127.0.0.1:8000"
DEFAULT_CONTAINER_STATE_FILE = "/app/recruitment-state/role_accounts.db"
DEFAULT_MCP_BASE_URL = "https://mcp-recruitment:8443/mcp"

ANALYTICS_SUBAGENT_SLUG = "recruitment-analytics-auditor"
ANALYTICS_SUBAGENT_NAME = "招聘效能与合规审计助手"
PROFILE_ALLOWED_USER_IDS: dict[str, tuple[str, ...]] = {
    "recruiter": (
        "mock_recruit_recruiter",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
        "mock_recruit_campus_ops",
        "mock_recruit_vendor_ops",
    ),
    "hiring_manager": (
        "mock_recruit_hm",
        "mock_recruit_dept_vp",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
    ),
    "interviewer": (
        "mock_recruit_interviewer",
        "mock_recruit_hm",
        "mock_recruit_dept_vp",
    ),
    "approver": (
        "mock_recruit_dept_vp",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
        "mock_recruit_cfo",
    ),
    "vendor_ops": (
        "mock_recruit_vendor_ops",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
    ),
    "campus_ops": (
        "mock_recruit_campus_ops",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
    ),
    "analytics": (
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
        "mock_recruit_cfo",
        "mock_recruit_analyst",
    ),
    "sim_admin": (
        "mock_super_admin",
        "mock_recruit_hr_lead",
        "mock_recruit_hrd",
    ),
}
ANALYTICS_ALLOWED_USER_IDS: tuple[str, ...] = PROFILE_ALLOWED_USER_IDS["analytics"]


def _allowed_users_for_profile(profile: str) -> tuple[str, ...]:
    return PROFILE_ALLOWED_USER_IDS[profile]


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


def _user_grants(user_ids: tuple[str, ...]) -> list[dict[str, Any]]:
    return [
        {
            "target_type": "user",
            "target_id": uid,
            "include_subdepartments": False,
        }
        for uid in user_ids
    ]
ANALYTICS_SUBAGENT_DESCRIPTION = (
    "基于招聘系统只读分析与审计工具，执行招聘漏斗、HC/TTF、渠道 ROI、面试官 SLA、流失归因及合规审计问答。"
)
ANALYTICS_SUBAGENT_SYSTEM_PROMPT = """你是企业招聘效能诊断与合规审计助手，仅使用已挂载的只读分析与审计工具回答问题。

工作流程：
1. 若用户提到部门名称、团队名称或岗位名称，先调用组织与需求目录工具解析精确的 department_id / req_id；若存在多个匹配或无匹配，直接列出候选项请用户确认。
2. 先查询宏观概览（HC/TTF 或漏斗），发现异常点后再并行下钻（漏斗分组、阶段停留时长与流失原因、渠道 ROI、面试官 SLA 或审计日志）。
3. 严格依据工具返回的真实数值作答，禁止估算、补全或改写未返回的指标；若 avg_time_to_fill_days 为 null 或分母为 0，直接声明当前口径下暂无对应样本。
4. 遇到权限拒绝错误时，明确说明无权限范围，不推测受限数据。
5. 面向业务人员使用自然语言输出，禁止披露内部工具名、数据库表名或原始报错堆栈。

输出结构：
1. 统计口径：说明部门/岗位范围、时间窗口与基线日期。
2. 核心指标：使用 Markdown 表格呈现关键数据，保持与返回值一致的精度。
3. 异常与归因：按“现象、证据数据、关联根因”列出发现。
4. 后续建议：给出面向对应角色的明确动作项。"""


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
        request = urllib.request.Request(
            f"{self._base_url}{path}",
            data=data,
            headers=headers,
            method=method,
        )
        try:
            with self._opener.open(request, timeout=120) as response:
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
            raise RuntimeError(
                "Athena 未启用测试账号登录；请在测试环境设置 "
                "ATHENA_AUTH_MOCK_ENABLED=true 并重启后端。"
            )
        accounts = self.request("GET", "/api/v1/auth/test/accounts")["items"]
        preferred = next(
            (item for item in accounts if item["id"] == "mock_super_admin"),
            None,
        )
        if preferred is None:
            preferred = next(
                (item for item in accounts if item["role"] == "super_admin"),
                None,
            )
        if preferred is None:
            raise RuntimeError("Athena 当前没有可登录的 super_admin 测试账号。")
        self.request(
            "POST",
            "/api/v1/auth/test/login",
            {"user_id": preferred["id"]},
        )
        return preferred

    def list_servers(self) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        page = 1
        while True:
            result = self.request(
                "GET",
                f"/api/v1/admin/mcp/servers?page={page}&page_size=100",
            )
            items.extend(result["items"])
            if len(items) >= int(result["total"]) or not result["items"]:
                return items
            page += 1

    def list_tools(self, server_id: str) -> list[dict[str, Any]]:
        result = self.request(
            "GET",
            f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server_id)}"
            "/tools?page=1&page_size=100",
        )
        return result["items"]

    def rediscover_server(self, server_id: str) -> dict[str, Any]:
        return self.request(
            "POST",
            f"/api/v1/admin/mcp/servers/{urllib.parse.quote(server_id)}/rediscover",
            {},
        )

    def list_subagents(self) -> list[dict[str, Any]]:
        items: list[dict[str, Any]] = []
        offset = 0
        limit = 100
        while True:
            result = self.request(
                "GET",
                f"/api/v1/admin/subagents?offset={offset}&limit={limit}",
            )
            page_items = result.get("items") or []
            items.extend(page_items)
            offset += len(page_items)
            if not page_items or offset >= int(result.get("total", len(items))):
                return items

    def create_subagent(self, payload: dict[str, Any]) -> dict[str, Any]:
        return self.request("POST", "/api/v1/admin/subagents", payload)

    def update_subagent(
        self, subagent_id: str, payload: dict[str, Any]
    ) -> dict[str, Any]:
        return self.request(
            "PATCH",
            f"/api/v1/admin/subagents/{urllib.parse.quote(subagent_id)}",
            payload,
        )


def _server_payload(
    spec: ProfileSpec,
    *,
    state_file: str,
    bind_operator: bool,
    transport: str = "streamable-http",
    mcp_base_url: str = DEFAULT_MCP_BASE_URL,
    auth_token: str | None = None,
    signing_secret: str | None = None,
) -> dict[str, Any]:
    allowed_users = _allowed_users_for_profile(spec.profile)
    base: dict[str, Any] = {
        "name": f"{SERVER_PREFIX}{spec.profile}",
        "visibility_scope": "restricted",
        "owner_department_id": None,
        "visibility_grants": _user_grants(allowed_users),
    }
    if transport == "streamable-http":
        url = f"{mcp_base_url.rstrip('/')}/{spec.profile}"
        return {
            **base,
            "transport": "streamable_http",
            "url": url,
            "secrets": _build_http_secrets(
                auth_token=auth_token,
                signing_secret=signing_secret,
            ),
        }
    args = [
        "-m",
        "mcp_servers.enterprise_recruitment.mcp_server",
        "--profile",
        spec.profile,
        "--state-file",
        state_file,
    ]
    if bind_operator:
        operator_id = _operator_for_profile(spec.profile)
        if operator_id:
            args.extend(["--bound-operator", operator_id])
    return {
        **base,
        "transport": "stdio",
        "command": "/usr/bin/python3",
        "args": args,
        "cwd": "/app",
        "secrets": {},
    }


def _operator_for_profile(profile: str) -> str | None:
    return {
        "recruiter": "U9001",
        "hiring_manager": "U9004",
        "interviewer": "U9005",
        "approver": "U9006",
        "vendor_ops": "U9010",
        "campus_ops": "U9011",
        "analytics": "U9012",
        "sim_admin": None,
    }[profile]


def _short_desc(description: str, fallback: str) -> str:
    first_line = (description or "").strip().splitlines()[0].strip() if description else ""
    if not first_line:
        return fallback
    for sep in ("。", "；"):
        if sep in first_line:
            first_line = first_line.split(sep, 1)[0].strip()
    return first_line[:60] if first_line else fallback


def _build_default_templates(tool: dict[str, Any]) -> tuple[str, str]:
    remote_name = tool.get("remote_name") or tool.get("function_name") or "tool"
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
        default_app, default_res = _build_default_templates(tool)
        payload = {
            "approval_summary_template": app_tpl or default_app,
            "result_summary_template": res_tpl or default_res,
        }
        client.request(
            "PATCH",
            f"/api/v1/admin/tools/{urllib.parse.quote(tool['tool_id'])}",
            payload,
        )
        updated += 1
    return updated


def register_profiles(
    client: AthenaClient,
    *,
    state_file: str,
    bind_operator: bool,
    rediscover: bool = False,
    transport: str = "streamable-http",
    mcp_base_url: str = DEFAULT_MCP_BASE_URL,
    auth_token: str | None = None,
    signing_secret: str | None = None,
) -> dict[str, Any]:
    existing = {item["name"]: item for item in client.list_servers()}
    created: list[str] = []
    skipped: list[str] = []
    rediscovered: list[str] = []
    profiles: list[dict[str, Any]] = []
    templates_updated = 0
    for spec in PROFILE_SPECS:
        name = f"{SERVER_PREFIX}{spec.profile}"
        desired = _server_payload(
            spec,
            state_file=state_file,
            bind_operator=bind_operator,
            transport=transport,
            mcp_base_url=mcp_base_url,
            auth_token=auth_token,
            signing_secret=signing_secret,
        )
        server = existing.get(name)
        if server is None:
            server = client.request(
                "POST",
                "/api/v1/admin/mcp/servers",
                desired,
            )
            created.append(name)
            tools = client.list_tools(server["id"])
        else:
            skipped.append(name)
            if "config_version" in server:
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
                    server = client.request(
                        "POST",
                        "/api/v1/admin/mcp/servers",
                        desired,
                    )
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
                            "visibility_grants": desired["visibility_grants"],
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
            tools = client.list_tools(server["id"])
            if rediscover or len(tools) != spec.tool_count:
                client.rediscover_server(server["id"])
                rediscovered.append(name)
                tools = client.list_tools(server["id"])
        templates_updated += ensure_tool_templates(client, tools)
        tool_names = sorted(
            tool["remote_name"] or tool["function_name"] for tool in tools
        )
        tool_ids = sorted(tool["tool_id"] for tool in tools)
        profiles.append(
            {
                "profile": spec.profile,
                "label": spec.label,
                "server_id": server["id"],
                "server_name": name,
                "tool_count": len(tools),
                "expected_tool_count": spec.tool_count,
                "tools": tool_names,
                "tool_ids": tool_ids,
            }
        )
    return {
        "ok": True,
        "created": created,
        "existing": skipped,
        "rediscovered": rediscovered,
        "profiles": profiles,
        "templates_updated": templates_updated,
        "total_tools": sum(item["tool_count"] for item in profiles),
        "expected_tools": sum(spec.tool_count for spec in PROFILE_SPECS),
    }


def ensure_analytics_subagent(
    client: AthenaClient,
    analytics_tool_ids: list[str],
    *,
    model_profile_id: str | None = None,
    max_llm_requests: int = 8,
    timeout_seconds: int = 120,
) -> dict[str, Any]:
    tool_ids = sorted(set(analytics_tool_ids))
    payload: dict[str, Any] = {
        "slug": ANALYTICS_SUBAGENT_SLUG,
        "name": ANALYTICS_SUBAGENT_NAME,
        "description": ANALYTICS_SUBAGENT_DESCRIPTION,
        "system_prompt": ANALYTICS_SUBAGENT_SYSTEM_PROMPT,
        "allowed_tool_ids": tool_ids,
        "max_llm_requests": max_llm_requests,
        "timeout_seconds": timeout_seconds,
        "visibility_scope": "restricted",
        "owner_department_id": None,
        "visibility_grants": _user_grants(ANALYTICS_ALLOWED_USER_IDS),
    }
    if model_profile_id:
        payload["model_profile_id"] = model_profile_id

    existing = next(
        (
            item
            for item in client.list_subagents()
            if item.get("slug") == ANALYTICS_SUBAGENT_SLUG
        ),
        None,
    )
    if existing is None:
        payload["enabled"] = True
        saved = client.create_subagent(payload)
        action = "created"
    else:
        patch_payload = {**payload, "version": int(existing["version"])}
        saved = client.update_subagent(existing["id"], patch_payload)
        action = "updated"
    return {
        "action": action,
        "id": saved["id"],
        "slug": saved["slug"],
        "version": int(saved["version"]),
        "allowed_tool_count": len(tool_ids),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--athena-url",
        default=os.environ.get("ATHENA_BASE_URL", DEFAULT_ATHENA_URL),
    )
    parser.add_argument(
        "--transport",
        choices=("streamable-http", "stdio"),
        default="streamable-http",
        help="注册传输模式，默认 streamable-http",
    )
    parser.add_argument(
        "--mcp-base-url",
        default=os.environ.get("MCP_RECRUITMENT_BASE_URL", DEFAULT_MCP_BASE_URL),
        help="streamable-http 模式的 MCP 根 URL（默认 https://mcp-recruitment:8443/mcp）",
    )
    parser.add_argument(
        "--auth-token",
        default=os.environ.get("MCP_AUTH_TOKEN"),
        help="可选：streamable-http 模式的 Bearer Token",
    )
    parser.add_argument(
        "--signing-secret",
        default=os.environ.get("MCP_IDENTITY_SIGNING_SECRET"),
        help="可选：streamable-http 模式写入 Server secrets 的 HMAC 签名密钥",
    )
    parser.add_argument(
        "--state-file",
        default=DEFAULT_CONTAINER_STATE_FILE,
        help="Athena 后端容器中招聘 MCP 使用的状态库绝对路径",
    )
    parser.add_argument(
        "--bind-operator",
        action="store_true",
        help="将每个业务 Profile 绑定到预设角色账号；默认由调用方传入 operator_id",
    )
    parser.add_argument(
        "--rediscover",
        action="store_true",
        help="强制对所有已存在的招聘 MCP Server 触发增量重发现",
    )
    parser.add_argument(
        "--skip-subagent",
        action="store_true",
        help="跳过场景 4 只读分析 Subagent（recruitment-analytics-auditor）的自动创建/更新",
    )
    parser.add_argument(
        "--model-profile-id",
        default=None,
        help="可选：为场景 4 只读分析 Subagent 指定模型配置 ID",
    )
    parser.add_argument(
        "--skip-verify",
        action="store_true",
        help="跳过与预期工具数量的核对",
    )
    args = parser.parse_args()

    client = AthenaClient(args.athena_url)
    account = client.login_test_super_admin()
    try:
        summary = register_profiles(
            client,
            state_file=args.state_file,
            bind_operator=args.bind_operator,
            rediscover=args.rediscover,
            transport=args.transport,
            mcp_base_url=args.mcp_base_url,
            auth_token=args.auth_token,
            signing_secret=args.signing_secret,
        )
        if not args.skip_subagent:
            analytics_profile = next(
                (item for item in summary["profiles"] if item["profile"] == "analytics"),
                None,
            )
            if analytics_profile is None:
                raise RuntimeError("未找到 analytics Profile，无法注册场景 4 只读 Subagent。")
            summary["analytics_subagent"] = ensure_analytics_subagent(
                client,
                analytics_profile["tool_ids"],
                model_profile_id=args.model_profile_id,
            )
    finally:
        client.request("POST", "/api/v1/auth/logout")

    summary["account_id"] = account["id"]
    mismatches = [
        item
        for item in summary["profiles"]
        if item["tool_count"] != item["expected_tool_count"]
    ]
    summary["mismatches"] = mismatches
    if mismatches and not args.skip_verify:
        print(json.dumps(summary, ensure_ascii=False, indent=2), file=sys.stderr)
        return 1
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
