"""星辰智联招聘、背调与 Offer 审批模拟 stdio MCP Server（双 Profile 5 工具）。

- ``--profile hiring``：供 HR 与授权业务主管共享的招聘需求与候选人只读查询（3 工具）
- ``--profile ops``：HR 专属第三方背调触发与 Offer 签发写操作（2 工具）
"""

from __future__ import annotations

import argparse
import asyncio
import sys
from collections.abc import Sequence
from pathlib import Path

_REPO_ROOT = str(Path(__file__).resolve().parents[2])
if _REPO_ROOT not in sys.path:
    sys.path.insert(0, _REPO_ROOT)

from mcp_servers.common import (  # noqa: E402
    MCPServer,
    call_store,
    configure_stderr_logging,
    resolve_state_path,
)
from mcp_servers.hr_ats.state import HrAtsStateStore  # noqa: E402

HIRING_PROFILE = "hiring"
OPS_PROFILE = "ops"
VALID_PROFILES = (HIRING_PROFILE, OPS_PROFILE)

logger = configure_stderr_logging("athena.mcp.hr_ats", "hr-ats-mcp")


def create_hr_ats_server(*, profile: str, state_path: Path) -> MCPServer:
    if profile not in VALID_PROFILES:
        raise ValueError(f"hr_ats_profile_invalid: 仅支持 {VALID_PROFILES}（收到 {profile!r}）。")

    store = HrAtsStateStore(state_path)
    server_name = "athena-hr-ats-hiring" if profile == HIRING_PROFILE else "athena-hr-ats-ops"
    server = MCPServer(server_name)

    if profile == HIRING_PROFILE:

        @server.tool()
        async def ats_list_open_requisitions(
            department_id: str = "ALL",
            status: str = "open",
        ) -> dict[str, object]:
            """查询在招或全部招聘需求、职级薪资带宽与剩余编制 HC。"""
            return call_store(
                lambda: store.list_open_requisitions(department_id=department_id, status=status)
            )

        @server.tool()
        async def ats_list_candidates(
            req_id: str | None = None,
            department_id: str | None = None,
            stage: str | None = None,
        ) -> dict[str, object]:
            """查询招聘候选人清单（支持按岗位 req_id、部门 department_id 或 stage 筛选）。"""
            return call_store(
                lambda: store.list_candidates(
                    req_id=req_id, department_id=department_id, stage=stage
                )
            )

        @server.tool()
        async def ats_get_candidate_detail(candidate_id: str) -> dict[str, object]:
            """获取候选人面试评价、期望薪资、背调授权与背调/Offer 详情。"""
            return call_store(lambda: store.get_candidate_detail(candidate_id=candidate_id))

        return server

    @server.tool()
    async def ats_trigger_background_check(
        candidate_id: str,
        package_level: str,
        operator_no: str,
    ) -> dict[str, object]:
        """HR 专属：对已签背调授权书的候选人发起第三方背景调查并返回核验结论（standard/executive）。"""
        return call_store(
            lambda: store.trigger_background_check(
                candidate_id=candidate_id,
                package_level=package_level,
                operator_no=operator_no,
            )
        )

    @server.tool()
    async def ats_issue_offer(
        candidate_id: str,
        req_id: str,
        monthly_salary_cny: float,
        probation_months: int,
        start_date: str,
        operator_no: str,
        exception_approval_code: str = "",
    ) -> dict[str, object]:
        """HR 专属：核验编制 HC、背调通过状态与薪资带宽/特批码后签发 Offer（需人工审批）。"""
        return call_store(
            lambda: store.issue_offer(
                candidate_id=candidate_id,
                req_id=req_id,
                monthly_salary_cny=monthly_salary_cny,
                probation_months=probation_months,
                start_date=start_date,
                operator_no=operator_no,
                exception_approval_code=exception_approval_code,
            )
        )

    return server


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="星辰智联招聘、背调与 Offer 审批模拟 stdio MCP Server")
    parser.add_argument(
        "--profile",
        choices=VALID_PROFILES,
        default=HIRING_PROFILE,
        help="启动 Profile：hiring（3 个协同读工具）或 ops（HR 专属 2 个背调/Offer 工具）",
    )
    parser.add_argument("--state-file", default=None, help="共享状态叠加 JSON 路径")
    parser.add_argument("--reset-state", action="store_true", help="重置状态文件至基线并退出")
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> None:
    args = parse_args(argv)
    state_path = resolve_state_path(
        args.state_file, env_var="HR_ATS_STATE_PATH", default_dir="athena-hr-ats-test"
    )
    if args.reset_state:
        result = HrAtsStateStore(state_path).reset()
        logger.info("state_reset path=%s baseline_date=%s", state_path, result["baseline_date"])
        return
    logger.info("starting_server profile=%s state_file=%s", args.profile, state_path)
    server = create_hr_ats_server(profile=args.profile, state_path=state_path)
    asyncio.run(server.run_stdio_async())


if __name__ == "__main__":
    main()
