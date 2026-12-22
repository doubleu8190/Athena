"""场景 3（comp_analytics Profile）7 个只读分析与合规审计工具集成测试（零 Mock）。"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_payroll.db import PayrollDB
from mcp_servers.enterprise_payroll.errors import ErrorCode, PayrollError
from mcp_servers.enterprise_payroll.services.comp_analytics_service import (
    CompAnalyticsService,
)


class CompAnalyticsToolsTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmp.name) / "comp_analytics.db"
        self.db = PayrollDB(self.db_path)
        self.svc = CompAnalyticsService(self.db)

    def tearDown(self) -> None:
        self.db.close_all()
        self._tmp.cleanup()

    def test_comp01_q3_rd_over_budget_attribution(self) -> None:
        orgs = self.svc.comp_list_org_and_periods(
            operator_id="P9008", department_keyword="研发", fiscal_year=2026
        )
        self.assertTrue(orgs["ambiguity_hints"]["multiple_departments"])
        self.assertEqual(len(orgs["periods"]), 6)

        res = self.svc.comp_get_labor_cost_vs_budget(
            operator_id="P9008",
            start_period="2026-07",
            end_period="2026-09",
            department_id="DEPT_RD",
            group_by="COST_COMPONENT",
        )
        summary = res["summary"]
        self.assertTrue(summary["has_budget"])
        self.assertEqual(summary["actual_employer_cost_yuan"], 664500.0)
        self.assertEqual(summary["budget_employer_cost_yuan"], 604500.0)
        self.assertEqual(summary["variance_yuan"], 60000.0)
        self.assertEqual(summary["variance_pct"], 9.93)

        by_comp = {b["group_key"]: b for b in res["breakdown"]}
        self.assertEqual(by_comp["SEVERANCE"]["actual_yuan"], 45000.0)
        self.assertEqual(by_comp["OVERTIME"]["actual_yuan"], 15000.0)
        self.assertEqual(by_comp["OVERTIME"]["variance_yuan"], 4500.0)

    def test_comp02_pay_band_compliance_and_pseudonymization(self) -> None:
        # HRD（P9009）属于业务核心授权角色，可见真实工号与姓名
        hrd_res = self.svc.comp_get_pay_band_compliance(
            operator_id="P9009", period="2026-12", only_outliers=True
        )
        self.assertEqual(hrd_res["above_max_count"], 2)
        self.assertEqual(hrd_res["with_valid_override_count"], 1)
        self.assertEqual(hrd_res["missing_override_count"], 1)
        self.assertEqual(hrd_res["total_overage_yuan"], 4000.0)
        self.assertEqual(
            [(i["employee_id"], i["employee_name"]) for i in hrd_res["items"]],
            [("E1028", "张涛"), ("E1031", "刘洋")],
        )

        # INTERNAL_AUDITOR（P9004）保持假名化，不返回真实姓名与工号
        aud_res = self.svc.comp_get_pay_band_compliance(
            operator_id="P9004", period="2026-12", only_outliers=True
        )
        raw_text = json.dumps(aud_res, ensure_ascii=False)
        for name in ("张涛", "刘洋", "黄伟", "吴桐", "郑凯", "冯磊", "徐浩"):
            self.assertNotIn(name, raw_text)
        for item in aud_res["items"]:
            self.assertTrue(item["employee_id"].startswith("EMP-MASK-"))
            self.assertIsNone(item["employee_name"])

    def test_comp03_exception_and_manual_adj_audit(self) -> None:
        res = self.svc.comp_get_exception_and_manual_adj_audit(
            operator_id="P9004",
            start_period="2026-07",
            end_period="2026-12",
            min_abs_amount_yuan=10000.0,
            only_compliance_issues=True,
        )
        by_id = {i["record_id"]: set(i["compliance_flags"]) for i in res["items"]}
        self.assertNotIn("EXC-2026-12-001", by_id)
        self.assertEqual(by_id["EXC-2026-09-001"], {"MISSING_L2_APPROVAL"})
        self.assertEqual(
            by_id["EXC-2026-12-002"],
            {"SOD_VIOLATION", "MISSING_SUPPORTING_DOC"},
        )
        self.assertEqual(by_id["EXC-2026-11-001"], {"UNAPPROVED_IN_PAYROLL"})
        self.assertEqual(
            by_id["ADJ-2026-12-002"],
            {"SOD_VIOLATION", "MISSING_SUPPORTING_DOC"},
        )

    def test_comp04_overtime_and_severance_analysis(self) -> None:
        ot = self.svc.comp_get_overtime_and_severance_analysis(
            operator_id="P9008",
            start_period="2026-07",
            end_period="2026-09",
            department_id="DEPT_RD",
            group_by="PERIOD",
        )
        self.assertEqual(ot["summary"]["total_overtime_yuan"], 15000.0)
        self.assertEqual(ot["summary"]["total_severance_yuan"], 45000.0)
        self.assertEqual(ot["summary"]["total_severance_headcount"], 1)
        self.assertIsNone(ot["summary"]["avg_severance_yuan"])

        trend = self.svc.comp_get_cost_trend_and_drivers(
            operator_id="P9008",
            start_period="2026-07",
            end_period="2026-09",
            department_id="DEPT_RD",
            top_n_drivers=3,
        )
        self.assertEqual(len(trend["trend"]), 3)
        self.assertEqual(trend["top_drivers"][0]["item_code"], "ITEM_SEVERANCE")

    def test_comp05_hrbp_scope_and_sensitive_tool_denied(self) -> None:
        rd_cost = self.svc.comp_get_labor_cost_vs_budget(
            operator_id="P9005",
            start_period="2026-07",
            end_period="2026-09",
            department_id="DEPT_RD",
        )
        self.assertEqual(rd_cost["summary"]["actual_employer_cost_yuan"], 664500.0)

        with self.assertRaises(PayrollError) as ctx_dept:
            self.svc.comp_get_labor_cost_vs_budget(
                operator_id="P9005",
                start_period="2026-07",
                end_period="2026-09",
                department_id="DEPT_EC_SALES",
            )
        self.assertEqual(ctx_dept.exception.error_code, ErrorCode.DEPARTMENT_SCOPE_DENIED)

        for fn in (
            lambda: self.svc.comp_get_exception_and_manual_adj_audit(
                operator_id="P9005", start_period="2026-07", end_period="2026-12"
            ),
            lambda: self.svc.comp_query_compliance_audit_logs(operator_id="P9005"),
        ):
            with self.assertRaises(PayrollError) as ctx_perm:
                fn()
            self.assertEqual(ctx_perm.exception.error_code, ErrorCode.PERMISSION_DENIED)

        band_hrbp = self.svc.comp_get_pay_band_compliance(
            operator_id="P9005", period="2026-12", only_outliers=True
        )
        self.assertEqual(band_hrbp["items"], [])

    def test_comp06_and_comp07_small_sample_and_no_budget(self) -> None:
        by_dept = self.svc.comp_get_labor_cost_vs_budget(
            operator_id="P9008",
            start_period="2026-12",
            end_period="2026-12",
            group_by="DEPARTMENT",
        )
        keys = {b["group_key"]: b for b in by_dept["breakdown"]}
        self.assertIn("CONFIDENTIAL_POOL", keys)
        self.assertIsNone(keys["CONFIDENTIAL_POOL"]["avg_cost_per_person_month_yuan"])
        self.assertIn("SMALL_SAMPLE_MASKED", keys)
        self.assertIsNone(keys["SMALL_SAMPLE_MASKED"]["avg_cost_per_person_month_yuan"])

        ai = self.svc.comp_get_labor_cost_vs_budget(
            operator_id="P9008",
            start_period="2026-12",
            end_period="2026-12",
            department_id="DEPT_AI_LAB",
        )
        self.assertFalse(ai["summary"]["has_budget"])
        self.assertIsNone(ai["summary"]["variance_yuan"])
        self.assertIsNone(ai["summary"]["variance_pct"])
        self.assertIsNone(ai["summary"]["avg_cost_per_person_month_yuan"])

    def test_comp08_compliance_audit_logs_and_non_authorized_roles(self) -> None:
        for bad_op in ("P9002", "P9006"):
            with self.assertRaises(PayrollError) as ctx:
                self.svc.comp_list_org_and_periods(operator_id=bad_op)
            self.assertEqual(ctx.exception.error_code, ErrorCode.PERMISSION_DENIED)

        logs = self.svc.comp_query_compliance_audit_logs(
            operator_id="P9004", outcome="DENIED"
        )
        self.assertIn("CONFIDENTIAL_SCOPE_DENIED", logs["error_code_counts"])
        self.assertIn("DEPARTMENT_SCOPE_DENIED", logs["error_code_counts"])
        for row in logs["items"]:
            self.assertTrue(row["operator_id"].startswith("EMP-MASK-"))


if __name__ == "__main__":
    unittest.main()
