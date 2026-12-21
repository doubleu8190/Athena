"""8 个只读薪酬核查工具业务逻辑集成测试（真实 SQLite 文件，零 Mock）。"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_payroll.db import PayrollDB
from mcp_servers.enterprise_payroll.services.payroll_audit_service import (
    PayrollAuditService,
)


class PayrollAuditToolsTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmp.name) / "payroll_tools.db"
        self.db = PayrollDB(self.db_path)
        self.svc = PayrollAuditService(self.db)

    def tearDown(self) -> None:
        self.db.close_all()
        self._tmp.cleanup()

    def test_seed_accounting_consistency(self) -> None:
        with self.db.connect() as conn:
            mismatches = conn.execute(
                """
                SELECT r.run_id, r.employee_id, r.gross_pay_cents, r.net_pay_cents,
                       COALESCE(SUM(CASE WHEN li.category = 'EARNING' THEN li.amount_cents ELSE 0 END), 0) AS calc_gross,
                       COALESCE(SUM(CASE WHEN li.category IN ('DEDUCTION','TAX','BENEFIT') THEN li.amount_cents ELSE 0 END), 0) AS calc_ded
                FROM payroll_employee_results r
                LEFT JOIN payroll_line_items li ON li.result_id = r.result_id
                GROUP BY r.result_id
                HAVING r.gross_pay_cents != calc_gross OR r.net_pay_cents != (calc_gross - calc_ded)
                """
            ).fetchall()
            self.assertEqual(mismatches, [])

    def test_pay01_rd_gross_variance_attribution(self) -> None:
        scopes = self.svc.pay_list_runs_and_scopes(
            operator_id="P9001", period="2026-12", department_keyword="研发"
        )
        dept_ids = {d["department_id"] for d in scopes["departments"]}
        self.assertEqual(dept_ids, {"DEPT_RD", "DEPT_RD_1", "DEPT_RD_2"})
        self.assertTrue(scopes["ambiguity_hints"]["multiple_departments"])

        summary = self.svc.pay_get_run_variance_summary(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            group_by="ITEM_CODE",
            department_id="DEPT_RD",
        )
        self.assertTrue(summary["has_baseline"])
        self.assertEqual(summary["summary"]["prev_total_gross_yuan"], 163000.0)
        self.assertEqual(summary["summary"]["total_gross_yuan"], 203700.0)
        self.assertEqual(summary["summary"]["gross_diff_yuan"], 40700.0)
        self.assertEqual(summary["summary"]["gross_pct_change"], 24.97)

        by_code = {b["group_key"]: b for b in summary["breakdown"]}
        self.assertEqual(by_code["ITEM_PROJ_BONUS"]["diff_yuan"], 33000.0)
        self.assertEqual(by_code["ITEM_OT_WEEKEND"]["diff_yuan"], 7700.0)

        ranking = self.svc.pay_get_employee_variance_ranking(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            department_id="DEPT_RD",
            metric="GROSS_PAY",
            direction="INCREASE",
            limit=5,
        )
        top_ids = [item["employee_id"] for item in ranking["items"][:2]]
        self.assertEqual(top_ids, ["E1031", "E1032"])

    def test_pay02_e1028_net_pay_drop_evidence(self) -> None:
        diff = self.svc.pay_get_employee_pay_diff_detail(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            employee_ids=["E1028"],
            only_changed=True,
        )
        emp = diff["employees"][0]
        self.assertEqual(emp["prev_net_yuan"], 25800.0)
        self.assertEqual(emp["curr_net_yuan"], 22380.0)
        self.assertEqual(emp["net_diff_yuan"], -3420.0)
        items = {i["item_code"]: i["diff_yuan"] for i in emp["line_items"]}
        self.assertEqual(items["ITEM_IIT"], 2200.0)
        self.assertEqual(items["ITEM_SS_RETRO"], 1220.0)

        evidence = self.svc.pay_get_employee_change_evidence(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            employee_ids=["E1028"],
            include_sections=["TAX_SOCIAL", "HR_EVENTS"],
        )
        tax_row = evidence["employees"][0]["tax_social"][0]
        self.assertTrue(tax_row["bracket_jumped"])
        self.assertEqual(tax_row["prev_tax_bracket_rate"], 0.20)
        self.assertEqual(tax_row["curr_tax_bracket_rate"], 0.25)
        self.assertEqual(tax_row["ss_retro_adjustment_yuan"], 1220.0)

    def test_pay03_high_severity_alerts(self) -> None:
        alerts = self.svc.pay_list_variance_alerts(
            operator_id="P9001", run_id="RUN-2026-12-HQ", severity="HIGH"
        )
        self.assertEqual(alerts["total"], 6)
        rule_codes = {a["rule_code"] for a in alerts["items"]}
        self.assertEqual(
            rule_codes,
            {
                "NEGATIVE_NET_PAY",
                "TERMINATED_STILL_PAID",
                "BANK_CHANGE_BEFORE_PAY",
                "DUPLICATE_PAYEE_BANK",
                "UNAPPROVED_MANUAL_ADJ",
                "SOD_VIOLATION",
            },
        )

    def test_pay04_manual_adjustments_compliance_and_audit(self) -> None:
        rep = self.svc.pay_get_manual_adjustments_report(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            only_compliance_issues=True,
        )
        self.assertEqual(rep["total_count"], 2)
        by_id = {i["adjustment_id"]: set(i["compliance_flags"]) for i in rep["items"]}
        self.assertEqual(
            by_id["ADJ-2026-12-002"],
            {"SOD_VIOLATION", "MISSING_SUPPORTING_DOC"},
        )
        self.assertEqual(by_id["ADJ-2026-12-003"], {"UNAPPROVED"})

        logs = self.svc.pay_query_audit_logs(
            operator_id="P9001", entity_id="ADJ-2026-12-002"
        )
        self.assertGreaterEqual(logs["total"], 1)
        detail = logs["items"][0]["detail"]
        self.assertEqual(detail["bank_account_number"], "***REDACTED***")
        self.assertEqual(detail["bank_account_last4"], "0999")

    def test_pay07_no_baseline_and_new_department(self) -> None:
        bonus_summary = self.svc.pay_get_run_variance_summary(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ-BONUS",
            group_by="NONE",
        )
        self.assertFalse(bonus_summary["has_baseline"])
        self.assertIsNone(bonus_summary["summary"]["gross_diff_yuan"])
        self.assertIsNone(bonus_summary["summary"]["gross_pct_change"])

        ai_summary = self.svc.pay_get_run_variance_summary(
            operator_id="P9001",
            run_id="RUN-2026-12-HQ",
            group_by="DEPARTMENT",
            department_id="DEPT_AI_LAB",
        )
        self.assertFalse(ai_summary["has_baseline"])
        self.assertEqual(ai_summary["summary"]["total_gross_yuan"], 40000.0)
        self.assertIsNone(ai_summary["summary"]["gross_pct_change"])


if __name__ == "__main__":
    unittest.main()
