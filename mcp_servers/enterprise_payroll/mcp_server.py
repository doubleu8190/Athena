"""企业薪酬算薪前异常核查与差异归因只读 MCP Server（stdio JSON-RPC 2.0 入口）。"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path
from typing import Any

_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from mcp_servers.common import MCPServer, call_store, configure_stderr_logging
from mcp_servers.enterprise_payroll.db import PayrollDB, resolve_db_path
from mcp_servers.enterprise_payroll.services.payroll_audit_service import (
    PayrollAuditService,
)
from mcp_servers.enterprise_payroll.tool_outputs import TOOL_OUTPUT_SCHEMAS
from mcp_servers.enterprise_payroll.tool_parameters import TOOL_PARAMETERS

VALID_PROFILES = ("payroll_audit",)


def _register_payroll_audit_tools(server: MCPServer, svc: PayrollAuditService) -> None:
    @server.tool(
        parameters=TOOL_PARAMETERS["pay_list_runs_and_scopes"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_list_runs_and_scopes"],
    )
    def pay_list_runs_and_scopes(
        operator_id: str,
        period: str | None = None,
        pay_group_keyword: str | None = None,
        department_keyword: str | None = None,
        run_type: str | None = None,
        status: str | None = None,
    ) -> dict[str, Any]:
        """消歧部门、薪资组与算薪批次目录（只读）。"""
        return call_store(
            lambda: svc.pay_list_runs_and_scopes(
                operator_id=operator_id,
                period=period,
                pay_group_keyword=pay_group_keyword,
                department_keyword=department_keyword,
                run_type=run_type,
                status=status,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_get_run_variance_summary"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_get_run_variance_summary"],
    )
    def pay_get_run_variance_summary(
        operator_id: str,
        run_id: str,
        compare_run_id: str | None = None,
        group_by: str = "NONE",
        department_id: str | None = None,
    ) -> dict[str, Any]:
        """获取算薪批次宏观汇总与环比差异，支持按部门/薪资项分类/薪资项代码分组（只读）。"""
        return call_store(
            lambda: svc.pay_get_run_variance_summary(
                operator_id=operator_id,
                run_id=run_id,
                compare_run_id=compare_run_id,
                group_by=group_by,
                department_id=department_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_list_variance_alerts"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_list_variance_alerts"],
    )
    def pay_list_variance_alerts(
        operator_id: str,
        run_id: str,
        severity: str | None = None,
        rule_code: str | None = None,
        scope_type: str | None = None,
        department_id: str | None = None,
        status: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询确定性规则引擎检出的算薪异常预警及严重级别计数（只读）。"""
        return call_store(
            lambda: svc.pay_list_variance_alerts(
                operator_id=operator_id,
                run_id=run_id,
                severity=severity,
                rule_code=rule_code,
                scope_type=scope_type,
                department_id=department_id,
                status=status,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_get_employee_variance_ranking"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_get_employee_variance_ranking"],
    )
    def pay_get_employee_variance_ranking(
        operator_id: str,
        run_id: str,
        department_id: str | None = None,
        metric: str = "NET_PAY",
        direction: str = "BOTH",
        min_abs_diff_yuan: float | None = None,
        min_pct_diff: float | None = None,
        limit: int = 20,
        offset: int = 0,
    ) -> dict[str, Any]:
        """获取环比波动幅度最大的员工清单及关联预警规则（只读，拒绝财务汇总角色）。"""
        return call_store(
            lambda: svc.pay_get_employee_variance_ranking(
                operator_id=operator_id,
                run_id=run_id,
                department_id=department_id,
                metric=metric,
                direction=direction,
                min_abs_diff_yuan=min_abs_diff_yuan,
                min_pct_diff=min_pct_diff,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_get_employee_pay_diff_detail"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_get_employee_pay_diff_detail"],
    )
    def pay_get_employee_pay_diff_detail(
        operator_id: str,
        run_id: str,
        employee_ids: list[str],
        only_changed: bool = False,
    ) -> dict[str, Any]:
        """批量查询 1..10 名员工逐项薪资环比明细及上游来源引用（只读）。"""
        return call_store(
            lambda: svc.pay_get_employee_pay_diff_detail(
                operator_id=operator_id,
                run_id=run_id,
                employee_ids=employee_ids,
                only_changed=only_changed,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_get_employee_change_evidence"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_get_employee_change_evidence"],
    )
    def pay_get_employee_change_evidence(
        operator_id: str,
        run_id: str,
        employee_ids: list[str],
        include_sections: list[str] | None = None,
    ) -> dict[str, Any]:
        """批量聚合查询员工人事异动、考勤加班、手工调整及个税社保台账证据（只读）。"""
        return call_store(
            lambda: svc.pay_get_employee_change_evidence(
                operator_id=operator_id,
                run_id=run_id,
                employee_ids=employee_ids,
                include_sections=include_sections,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_get_manual_adjustments_report"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_get_manual_adjustments_report"],
    )
    def pay_get_manual_adjustments_report(
        operator_id: str,
        run_id: str,
        department_id: str | None = None,
        approval_status: str | None = None,
        min_abs_amount_yuan: float | None = None,
        only_compliance_issues: bool = False,
    ) -> dict[str, Any]:
        """核查手工补扣款与审批合规性，返回确定性合规标记（只读）。"""
        return call_store(
            lambda: svc.pay_get_manual_adjustments_report(
                operator_id=operator_id,
                run_id=run_id,
                department_id=department_id,
                approval_status=approval_status,
                min_abs_amount_yuan=min_abs_amount_yuan,
                only_compliance_issues=only_compliance_issues,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["pay_query_audit_logs"],
        output_schema=TOOL_OUTPUT_SCHEMAS["pay_query_audit_logs"],
    )
    def pay_query_audit_logs(
        operator_id: str,
        start_at: str | None = None,
        end_at: str | None = None,
        entity_id: str | None = None,
        target_operator_id: str | None = None,
        outcome: str | None = None,
        error_code: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """追溯算薪与访问审计日志（服务端递归脱敏，只读）。"""
        return call_store(
            lambda: svc.pay_query_audit_logs(
                operator_id=operator_id,
                start_at=start_at,
                end_at=end_at,
                entity_id=entity_id,
                target_operator_id=target_operator_id,
                outcome=outcome,
                error_code=error_code,
                limit=limit,
                offset=offset,
            )
        )


def build_server(
    profile: str,
    db: PayrollDB,
    *,
    bound_operator: str | None = None,
) -> MCPServer:
    if profile not in VALID_PROFILES:
        raise ValueError(f"不支持的 profile：{profile}，可选值：{VALID_PROFILES}")
    server = MCPServer(f"enterprise-payroll-{profile}")
    svc = PayrollAuditService(db, bound_operator=bound_operator)
    _register_payroll_audit_tools(server, svc)
    return server


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="企业薪酬算薪前异常核查只读 MCP Server")
    parser.add_argument(
        "--profile",
        choices=VALID_PROFILES,
        default=None,
        help="启动指定的只读 MCP Profile（payroll_audit）",
    )
    parser.add_argument(
        "--state-file",
        default=None,
        help="SQLite 状态文件路径",
    )
    parser.add_argument(
        "--bound-operator",
        default=None,
        help="进程级硬绑定操作人工号",
    )
    parser.add_argument(
        "--reset-state",
        action="store_true",
        help="将 SQLite 数据库重置为基线种子快照",
    )
    parser.add_argument(
        "--dump-json",
        default=None,
        help="将当前数据库全量快照导出到指定 JSON 文件路径",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    logger = configure_stderr_logging(
        "athena.mcp.enterprise_payroll",
        f"enterprise_payroll:{args.profile or 'cli'}",
    )
    db_path = resolve_db_path(args.state_file)
    db = PayrollDB(db_path)

    has_cli_action = bool(args.reset_state or args.dump_json)
    cli_output: dict[str, Any] = {"ok": True, "state_file": str(db_path)}

    if args.reset_state:
        cli_output["reset"] = db.reset_to_baseline()
        logger.info("database_reset state_file=%s", db_path)

    if args.dump_json:
        out_path = Path(args.dump_json).expanduser().resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(
            json.dumps(db.dump_snapshot(), ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        cli_output["dump_json"] = str(out_path)
        logger.info("snapshot_dumped path=%s", out_path)

    if args.profile is None:
        if has_cli_action:
            sys.stdout.write(json.dumps(cli_output, ensure_ascii=False, indent=2) + "\n")
            sys.stdout.flush()
            return 0
        sys.stderr.write(
            "error: 必须指定 --profile 启动 MCP 服务，或使用 --reset-state / --dump-json。\n"
        )
        return 2

    server = build_server(args.profile, db, bound_operator=args.bound_operator)
    logger.info(
        "starting_stdio_server profile=%s state_file=%s bound_operator=%s",
        args.profile,
        db_path,
        args.bound_operator,
    )
    asyncio.run(server.run_stdio_async())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
