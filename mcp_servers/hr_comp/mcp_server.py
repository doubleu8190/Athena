"""星辰智联薪酬、考勤与社保个税模拟 stdio MCP Server（5 工具）。"""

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
from mcp_servers.hr_comp.state import HrCompStateStore  # noqa: E402

logger = configure_stderr_logging("athena.mcp.hr_comp", "hr-comp-mcp")


def create_hr_comp_server(*, profile: str, state_path: Path) -> MCPServer:
    if profile != "ops":
        raise ValueError(f"hr_comp_profile_invalid: 仅支持 ops（收到 {profile!r}）。")

    store = HrCompStateStore(state_path)
    server = MCPServer("athena-hr-comp-ops")

    @server.tool()
    async def comp_get_monthly_attendance(
        month: str = "2026-12",
        department_id: str = "ALL",
        employee_no: str | None = None,
    ) -> dict[str, object]:
        """HR 专属：查询指定月份（2026-11/2026-12）部门或员工考勤出勤、带薪病假与无薪事假明细。"""
        return call_store(
            lambda: store.get_monthly_attendance(
                month=month, department_id=department_id, employee_no=employee_no
            )
        )

    @server.tool()
    async def comp_get_salary_structure(
        employee_no: str | None = None,
        department_id: str = "ALL",
        month: str = "2026-12",
    ) -> dict[str, object]:
        """HR 专属：查询薪酬结构、晋升分段计薪、三地社保公积金扣款及预估实发工资汇总。"""
        return call_store(
            lambda: store.get_salary_structure(
                employee_no=employee_no, department_id=department_id, month=month
            )
        )

    @server.tool()
    async def comp_calculate_severance_and_final_pay(
        employee_no: str,
        separation_type: str,
        last_working_day: str,
        include_unused_annual_leave: bool = True,
    ) -> dict[str, object]:
        """HR 专属：核算离职出勤工资、未休法定年假 300% 折算、经济补偿金 N/N+1/2N 与备用金风险警示。"""
        return call_store(
            lambda: store.calculate_severance_and_final_pay(
                employee_no=employee_no,
                separation_type=separation_type,
                last_working_day=last_working_day,
                include_unused_annual_leave=include_unused_annual_leave,
            )
        )

    @server.tool()
    async def comp_submit_payroll_batch(
        month: str,
        department_id: str,
        employee_count: int,
        total_gross_cny: float,
        total_net_cny: float,
        audit_summary: str,
        operator_no: str,
    ) -> dict[str, object]:
        """HR 专属：提交月度发薪批次审批落盘（高危操作，需人工审批；防同月同部门重复提交）。"""
        return call_store(
            lambda: store.submit_payroll_batch(
                month=month,
                department_id=department_id,
                employee_count=employee_count,
                total_gross_cny=total_gross_cny,
                total_net_cny=total_net_cny,
                audit_summary=audit_summary,
                operator_no=operator_no,
            )
        )

    @server.tool()
    async def comp_submit_social_security_change(
        employee_no: str,
        employee_name: str,
        action_type: str,
        effective_month: str,
        city: str,
        base_cny: float,
        operator_no: str,
    ) -> dict[str, object]:
        """HR 专属：提交三地社保公积金增员或停保减员申报（需人工审批；enroll/terminate）。"""
        return call_store(
            lambda: store.submit_social_security_change(
                employee_no=employee_no,
                employee_name=employee_name,
                action_type=action_type,
                effective_month=effective_month,
                city=city,
                base_cny=base_cny,
                operator_no=operator_no,
            )
        )

    return server


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="星辰智联薪酬、考勤与社保模拟 stdio MCP Server")
    parser.add_argument("--profile", choices=("ops",), default="ops", help="启动 Profile：ops")
    parser.add_argument("--state-file", default=None, help="共享状态叠加 JSON 路径")
    parser.add_argument("--reset-state", action="store_true", help="重置状态文件至基线并退出")
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> None:
    args = parse_args(argv)
    state_path = resolve_state_path(
        args.state_file, env_var="HR_COMP_STATE_PATH", default_dir="athena-hr-comp-test"
    )
    if args.reset_state:
        result = HrCompStateStore(state_path).reset()
        logger.info("state_reset path=%s baseline_date=%s", state_path, result["baseline_date"])
        return
    logger.info("starting_server profile=%s state_file=%s", args.profile, state_path)
    server = create_hr_comp_server(profile=args.profile, state_path=state_path)
    asyncio.run(server.run_stdio_async())


if __name__ == "__main__":
    main()
