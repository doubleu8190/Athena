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
    ProfileSpec("analytics", "招聘数据分析", 5),
    ProfileSpec("sim_admin", "仿真控制", 7),
)

SERVER_PREFIX = "招聘系统-"
DEFAULT_ATHENA_URL = "http://127.0.0.1:8000"
DEFAULT_CONTAINER_STATE_FILE = "/app/recruitment-state/role_accounts.db"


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


def _server_payload(
    spec: ProfileSpec,
    *,
    state_file: str,
    bind_operator: bool,
) -> dict[str, Any]:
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
    is_sim_admin = spec.profile == "sim_admin"
    return {
        "name": f"{SERVER_PREFIX}{spec.profile}",
        "transport": "stdio",
        "command": "/usr/bin/python3",
        "args": args,
        "cwd": "/app",
        "secrets": {},
        "visibility_scope": "department" if is_sim_admin else "company",
        "owner_department_id": "dept_mock_hr" if is_sim_admin else None,
        "visibility_grants": None,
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


def register_profiles(
    client: AthenaClient,
    *,
    state_file: str,
    bind_operator: bool,
) -> dict[str, Any]:
    existing = {item["name"]: item for item in client.list_servers()}
    created: list[str] = []
    skipped: list[str] = []
    profiles: list[dict[str, Any]] = []
    for spec in PROFILE_SPECS:
        name = f"{SERVER_PREFIX}{spec.profile}"
        server = existing.get(name)
        if server is None:
            server = client.request(
                "POST",
                "/api/v1/admin/mcp/servers",
                _server_payload(
                    spec,
                    state_file=state_file,
                    bind_operator=bind_operator,
                ),
            )
            created.append(name)
        else:
            skipped.append(name)
        tools = client.list_tools(server["id"])
        tool_names = sorted(
            tool["remote_name"] or tool["function_name"] for tool in tools
        )
        profiles.append(
            {
                "profile": spec.profile,
                "label": spec.label,
                "server_id": server["id"],
                "server_name": name,
                "tool_count": len(tools),
                "expected_tool_count": spec.tool_count,
                "tools": tool_names,
            }
        )
    return {
        "ok": True,
        "created": created,
        "existing": skipped,
        "profiles": profiles,
        "total_tools": sum(item["tool_count"] for item in profiles),
        "expected_tools": sum(spec.tool_count for spec in PROFILE_SPECS),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--athena-url",
        default=os.environ.get("ATHENA_BASE_URL", DEFAULT_ATHENA_URL),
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
