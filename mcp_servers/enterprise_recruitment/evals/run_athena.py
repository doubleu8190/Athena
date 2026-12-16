from __future__ import annotations

import argparse
import json
import os
import re
import tempfile
import time
from datetime import datetime
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

from mcp_servers.enterprise_recruitment.evals.scenarios import (
    EVAL_DIR,
    REPO_ROOT,
    SERVER_MODULE,
    Scenario,
    initialize_state,
    load_scenarios,
    unchanged_checks,
    verify_business_state,
    verify_result,
    verify_rows,
)

EVAL_API = "/api/v1/admin/evals"
MCP_API = "/api/v1/admin/mcp/servers"
TERMINAL_TRIAL_STATUSES = {"completed", "failed", "timeout", "cancelled"}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl) -> None:
        return None


class AthenaApi:
    def __init__(self, base_url: str, cookie: str) -> None:
        self.base_url = base_url.rstrip("/")
        self.cookie = cookie
        self.opener = build_opener(NoRedirect())

    def request(self, method: str, path: str, body: dict[str, object] | None = None) -> dict:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        request = Request(
            self.base_url + path,
            data=payload,
            headers={"Cookie": self.cookie, "Content-Type": "application/json"},
            method=method,
        )
        try:
            with self.opener.open(request, timeout=30) as response:
                content = response.read()
        except HTTPError as error:
            description = f"{method} {path} 返回 HTTP {error.code}"
            if error.headers.get_content_type() == "application/json":
                detail = json.loads(error.read()).get("detail")
                code = detail.get("code") if isinstance(detail, dict) else detail
                if isinstance(code, str) and re.fullmatch(r"[a-z0-9_]+", code):
                    description += f"（{code}）"
            raise RuntimeError(description) from error
        return json.loads(content) if content else {}


def publish_case(api: AthenaApi, dataset: dict, case: dict) -> tuple[str, str]:
    key = case["case_key"]
    metadata = dataset["dataset"]
    document = {
        "schema_version": dataset["schema_version"],
        "dataset": {**metadata, "slug": f'{metadata["slug"]}-{key.lower()}',
                    "name": f'{metadata["name"]} · {key}'},
        "cases": [case],
    }
    imported = api.request("POST", f"{EVAL_API}/datasets/import", document)
    dataset_id = imported["id"]
    draft = api.request("GET", f"{EVAL_API}/datasets/{dataset_id}/cases")
    if [item["case_key"] for item in draft["items"]] != [key]:
        raise AssertionError(f"{key} 的评测草稿须只有当前用例")
    version = api.request("POST", f"{EVAL_API}/datasets/{dataset_id}/publish", {})
    if version["case_count"] != 1:
        raise AssertionError(f"{key} 的发布版本须只有当前用例")
    return dataset_id, version["id"]


def wait_for_trial(api: AthenaApi, run_id: str, timeout_seconds: int) -> dict:
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        trials = api.request("GET", f"{EVAL_API}/runs/{run_id}/trials")["items"]
        if len(trials) != 1:
            raise AssertionError(f"{run_id} 预期恰好一个采样，找到 {len(trials)} 个")
        if trials[0]["status"] in TERMINAL_TRIAL_STATUSES:
            return api.request("GET", f'{EVAL_API}/trials/{trials[0]["id"]}')
        time.sleep(2)
    api.request("POST", f"{EVAL_API}/runs/{run_id}/cancel", {})
    raise TimeoutError(f"{run_id} 在 {timeout_seconds} 秒内未完成，已请求取消")


def verify_trace(detail: dict, scenario: Scenario, id_to_remote_name: dict[str, str]) -> None:
    user_times = [
        datetime.fromisoformat(message["created_at"])
        for message in detail["messages"]
        if message["role"] == "user"
    ]
    calls = detail["tool_calls"]
    if any(call["function_name"].startswith("mcp__") and call["tool_id"] not in id_to_remote_name
           for call in calls if call.get("function_name")):
        raise AssertionError("评测调用了本用例以外的 MCP 服务")
    expected_names = {call["tool"] for call in scenario["calls"]}
    read_only = {call["tool"] for call in scenario["calls"] if call.get("read_only")}
    observed = sorted(
        (call for call in calls if id_to_remote_name.get(call["tool_id"]) in expected_names),
        key=lambda call: datetime.fromisoformat(call["started_at"]),
    )
    expected_calls = iter(scenario["calls"])
    expected = next(expected_calls, None)
    for call in observed:
        remote_name = id_to_remote_name[call["tool_id"]]
        started = datetime.fromisoformat(call["started_at"])
        turn = sum(user_time <= started for user_time in user_times)
        if call["mocked"]:
            raise AssertionError(f"{remote_name}: 未调用真实 MCP")
        if expected is None or remote_name != expected["tool"] or turn != expected["turn"]:
            if remote_name in read_only and call["status"] == "completed":
                continue
            raise AssertionError(f"{remote_name}: 关键工具调用顺序或对话轮次不符")
        if call["status"] not in {"completed", "failed"}:
            raise AssertionError(f'{remote_name}: 未实际完成工具调用')
        is_error = call["status"] == "failed"
        result = call["outcome"]["summary" if is_error else "text"]
        try:
            payload = json.loads(result)
        except json.JSONDecodeError as error:
            raise AssertionError(f"{remote_name}: 没有返回可校验的 MCP 业务结果") from error
        verify_result(expected, payload, is_error=is_error)
        expected = next(expected_calls, None)
    if expected is not None:
        raise AssertionError(f'缺少第 {expected["turn"]} 轮的 {expected["tool"]} 调用')


def register_case_server(
    api: AthenaApi, key: str, scenario: Scenario, args: argparse.Namespace, db_path: Path
) -> str:
    server_db = args.server_state_root / db_path.parent.name / db_path.name
    server = api.request("POST", MCP_API, {
        "name": f"recruitment-{key.lower()}-{db_path.parent.name}",
        "transport": "stdio",
        "command": args.server_python,
        "args": ["-m", SERVER_MODULE, "--state-file", str(server_db),
                 "--profile", scenario["profile"], "--bound-operator", scenario["operator_id"]],
        "cwd": str(args.server_repo_root),
    })
    return server["id"]


def run_case(
    api: AthenaApi,
    dataset: dict,
    case: dict,
    scenario: Scenario,
    args: argparse.Namespace,
    work_dir: Path,
) -> dict:
    key = case["case_key"]
    db_path = work_dir / f"{key}.sqlite3"
    initialize_state(db_path, scenario["advance_hours"])
    verify_rows(db_path, scenario["before"])
    unchanged = unchanged_checks(db_path, scenario)
    dataset_id, version_id = publish_case(api, dataset, case)
    server_id = register_case_server(api, key, scenario, args, db_path)
    try:
        tools = api.request("GET", f"{MCP_API}/{server_id}/tools?page_size=100")["items"]
        id_to_remote_name = {tool["tool_id"]: tool["remote_name"] for tool in tools}
        if not {call["tool"] for call in scenario["calls"]} <= set(id_to_remote_name.values()):
            raise AssertionError(f"{key}: 注册后的工具目录缺少用例所需工具")
        run = api.request("POST", f"{EVAL_API}/runs", {
            "name": f"招聘业务评测 {key}",
            "dataset_id": dataset_id,
            "dataset_version_id": version_id,
            "trials_per_case": 1,
            "execution_overrides": {
                "model_profile_id": args.model_profile,
                "tool_execution_mode": "LIVE_WITH_MOCK",
                "mcp_server_ids": [server_id],
                "skill_ids": [],
                "subagent_ids": [],
            },
            "judge_config": {"model_profile_id": args.judge_profile},
        })
        detail = wait_for_trial(api, run["id"], args.timeout_seconds)
        trial = detail["trial"]
        grading_passed = (
            trial["status"] == "completed"
            and trial.get("auto_passed") is True
            and any(result["grader_name"] == "业务回复" and result["passed"] is True
                    for result in detail["grader_results"])
        )
        report = {"case_key": key, "run_id": run["id"], "trial_id": trial["id"],
                  "trial_status": trial["status"], "grading_passed": grading_passed}
        if trial.get("error_message"):
            report["trial_error"] = trial["error_message"]
        try:
            verify_trace(detail, scenario, id_to_remote_name)
            verify_business_state(db_path, scenario, unchanged)
        except (AssertionError, KeyError, ValueError) as error:
            return {**report, "business_passed": False, "error": str(error), "passed": False}
        return {**report, "business_passed": True, "passed": grading_passed}
    finally:
        api.request("PUT", f"{MCP_API}/{server_id}/enabled", {"enabled": False})


def main() -> None:
    scenarios = load_scenarios()
    parser = argparse.ArgumentParser(description="通过 Athena 管理 API 执行真实招聘 MCP 评测")
    parser.add_argument("--base-url", required=True, help="隔离测试环境的 Athena API 地址")
    parser.add_argument("--model-profile", required=True, help="支持工具调用的已启用模型配置 ID")
    parser.add_argument("--judge-profile", required=True, help="评分模型配置 ID")
    parser.add_argument("--state-root", required=True, type=Path, help="本机可写的 SQLite 目录")
    parser.add_argument("--server-state-root", type=Path, help="同一目录在 Athena 后端中的挂载路径")
    parser.add_argument("--server-repo-root", type=Path, default=REPO_ROOT, help="后端可读的源码根目录")
    parser.add_argument("--server-python", required=True, help="Athena 后端中的 Python 绝对路径")
    parser.add_argument("--timeout-seconds", type=int, default=600)
    parser.add_argument("--case", choices=scenarios, action="append", dest="case_keys")
    args = parser.parse_args()
    cookie = os.environ.get("ATHENA_EVAL_COOKIE")
    if not cookie:
        parser.error("请通过 ATHENA_EVAL_COOKIE 提供测试环境超级管理员的 Cookie 请求头")
    args.state_root = args.state_root.resolve()
    args.server_state_root = args.server_state_root or args.state_root
    api = AthenaApi(args.base_url, cookie)
    api.request("GET", f"{EVAL_API}/datasets?page_size=1")

    args.state_root.mkdir(parents=True, exist_ok=True)
    work_dir = Path(tempfile.mkdtemp(prefix="eval-", dir=args.state_root))
    print(json.dumps({"state_directory": str(work_dir)}, ensure_ascii=False), flush=True)
    document = json.loads((EVAL_DIR / "dataset.json").read_text(encoding="utf-8"))
    selected = set(args.case_keys or scenarios)
    results = []
    for case in document["cases"]:
        key = case["case_key"]
        if key not in selected:
            continue
        try:
            result = run_case(api, document, case, scenarios[key], args, work_dir)
        except (AssertionError, OSError, RuntimeError, ValueError, KeyError) as error:
            result = {"case_key": key, "error": str(error), "passed": False}
        print(json.dumps(result, ensure_ascii=False), flush=True)
        results.append(result)
    if not all(result["passed"] for result in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
