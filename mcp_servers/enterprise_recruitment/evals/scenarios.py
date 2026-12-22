from __future__ import annotations

import json
import sqlite3
import subprocess
import sys
from contextlib import closing
from pathlib import Path
from typing import NotRequired, TypedDict

EVAL_DIR = Path(__file__).resolve().parent
REPO_ROOT = EVAL_DIR.parents[2]
SERVER_MODULE = "mcp_servers.enterprise_recruitment.mcp_server"


class QueryCheck(TypedDict):
    query: str
    rows: list[list[object]]


class CallCheck(TypedDict):
    turn: int
    tool: str
    arguments: dict[str, object]
    error_code: NotRequired[str]
    result: NotRequired[dict[str, object]]
    absent: NotRequired[list[str]]
    read_only: NotRequired[bool]


class Scenario(TypedDict):
    profile: str
    operator_id: str
    advance_hours: int
    calls: list[CallCheck]
    before: list[QueryCheck]
    after: list[QueryCheck]
    unchanged: list[str]
    audit: list[list[object]]


def load_scenarios() -> dict[str, Scenario]:
    return json.loads((EVAL_DIR / "fixtures.json").read_text(encoding="utf-8"))


def initialize_state(db_path: Path, advance_hours: int) -> None:
    subprocess.run(
        [sys.executable, "-m", SERVER_MODULE, "--state-file", str(db_path),
         "--reset-state", "--provision-role-accounts", "--advance-hours", str(advance_hours)],
        cwd=REPO_ROOT,
        check=True,
        capture_output=True,
        text=True,
        timeout=30,
    )


def read_rows(db_path: Path, query: str) -> list[list[object]]:
    with closing(sqlite3.connect(f"{db_path.resolve().as_uri()}?mode=ro", uri=True)) as connection:
        return [list(row) for row in connection.execute(query)]


def verify_rows(db_path: Path, checks: list[QueryCheck]) -> None:
    for check in checks:
        actual = read_rows(db_path, check["query"])
        if actual != check["rows"]:
            raise AssertionError(f'{check["query"]}: 预期 {check["rows"]!r}，实际 {actual!r}')


def unchanged_checks(db_path: Path, scenario: Scenario) -> list[QueryCheck]:
    return [{"query": query, "rows": read_rows(db_path, query)} for query in scenario["unchanged"]]


def verify_business_state(db_path: Path, scenario: Scenario, unchanged: list[QueryCheck]) -> None:
    verify_rows(db_path, scenario["after"] + unchanged)
    audit = (
        "SELECT profile, operator_id, tool_name, entity_id, action, result_status, error_code "
        "FROM audit_logs WHERE profile NOT IN ('sim_admin', 'admin') ORDER BY rowid"
    )
    expected = [[scenario["profile"], scenario["operator_id"], *row] for row in scenario["audit"]]
    verify_rows(db_path, [{"query": audit, "rows": expected}])


def result_value(payload: object, path: str) -> object:
    current = payload
    for key in path.split("."):
        if isinstance(current, dict):
            current = current[key]
        elif isinstance(current, list):
            current = current[int(key)]
        else:
            raise KeyError(path)
    return current


def verify_result(
    expected: CallCheck, payload: dict[str, object], *, is_error: bool
) -> None:
    error_code = expected.get("error_code")
    if is_error != (error_code is not None) or (not is_error and payload.get("ok") is not True):
        raise AssertionError(f'{expected["tool"]}: 操作结果与预期不符，实际错误码 {payload.get("error_code")!r}')
    if error_code != payload.get("error_code"):
        raise AssertionError(f'{expected["tool"]}: 预期错误码 {error_code!r}，实际 {payload.get("error_code")!r}')

    for path, value in expected.get("result", {}).items():
        actual = result_value(payload, path)
        if actual != value:
            raise AssertionError(f'{expected["tool"]}.{path}: 预期 {value!r}，实际 {actual!r}')
    for path in expected.get("absent", []):
        try:
            result_value(payload, path)
        except (KeyError, IndexError):
            continue
        raise AssertionError(f'{expected["tool"]}.{path}: 返回了应隐藏的字段')
