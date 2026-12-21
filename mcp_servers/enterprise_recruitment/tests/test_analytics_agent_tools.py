"""场景 4（analytics Profile）扩展工具、分组/时间窗过滤与审计脱敏集成测试（零 Mock，真实 SQLite + stdio）。"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.analytics_service import AnalyticsService
from mcp_servers.enterprise_recruitment.tests.test_stdio_protocol import _run_stdio_session


class AnalyticsAgentToolsIntegrationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "analytics_state.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()
        self.ana = AnalyticsService(self.db)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_org_and_requisition_catalog_filters(self) -> None:
        res = self.ana.ana_list_org_and_requisitions(
            operator_id="QL0608",
            keyword="研发",
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["departments"][0]["department_id"], "DEPT_RD")
        self.assertEqual(res["total_requisitions"], 2)

        sub = self.ana.ana_list_org_and_requisitions(
            operator_id="QL0608",
            department_id="DEPT_RD",
            status="OPEN",
            limit=3,
            offset=0,
        )
        self.assertEqual(len(sub["requisitions"]), 3)
        self.assertEqual(sub["total_requisitions"], 5)

    def test_bottleneck_and_loss_reasons(self) -> None:
        res = self.ana.ana_get_bottleneck_and_loss_reasons(
            operator_id="QL0608",
            req_id="REQ-2026-001",
        )
        self.assertTrue(res["ok"])
        self.assertEqual(res["stage_dwell_days"]["INTERVIEWING"]["count"], 3)
        self.assertEqual(res["offer_loss_summary"]["total_offers"], 3)
        self.assertEqual(res["offer_loss_summary"]["over_band_count"], 3)
        self.assertEqual(res["bgc_risk_summary"]["total_checks"], 2)
        reasons = {item["reason"] for item in res["rejection_reasons"]}
        self.assertIn("RESUME_FRAUD", reasons)

    def test_funnel_hc_channel_sla_enhancements(self) -> None:
        funnel_dept = self.ana.ana_get_hiring_funnel(
            operator_id="QL0608",
            department_id="DEPT_RD",
            group_by="DEPARTMENT",
        )
        self.assertTrue(funnel_dept["breakdown"])
        self.assertEqual(
            sum(item["total_applications"] for item in funnel_dept["breakdown"]),
            funnel_dept["total_applications"],
        )

        funnel_none = self.ana.ana_get_hiring_funnel(
            operator_id="QL0608",
            req_id="REQ-2026-001",
        )
        self.assertEqual(funnel_none["breakdown"], [])

        funnel_window = self.ana.ana_get_hiring_funnel(
            operator_id="QL0608",
            req_id="REQ-2026-001",
            start_at="2026-11-20T00:00:00+08:00",
            end_at="2026-11-24T23:59:59+08:00",
        )
        self.assertLessEqual(funnel_window["total_applications"], funnel_none["total_applications"])

        hc = self.ana.ana_get_hc_and_ttf_metrics(
            operator_id="QL0608",
            department_id="DEPT_RD",
            group_by="DEPARTMENT",
        )
        self.assertEqual(len(hc["breakdown"]), 4)
        self.assertEqual(hc["summary"]["hc_total"], 21)

        roi = self.ana.ana_get_channel_roi_report(
            operator_id="QL0608",
            req_id="REQ-2026-001",
        )
        self.assertTrue(roi["channels"])

        sla_overdue = self.ana.ana_get_interviewer_sla_report(
            operator_id="QL0608",
            only_overdue=True,
        )
        for item in sla_overdue["interviewers"]:
            self.assertGreater(item["overdue_count"], 0)

    def test_invalid_time_range_raises_invalid_parameter(self) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            self.ana.ana_get_hiring_funnel(
                operator_id="QL0608",
                start_at="2026-12-01T00:00:00+08:00",
                end_at="2026-11-01T00:00:00+08:00",
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)

    def test_audit_log_redaction_and_new_filters(self) -> None:
        with self.db.write_transaction() as conn:
            self.db.append_audit_log(
                conn,
                profile="recruiter",
                operator_id="QL0604",
                tool_name="rec_submit_application",
                entity_type="application",
                entity_id="APP-TEST-PII",
                action="CREATE",
                before_state=None,
                after_state="APPLIED",
                result_status="DENIED",
                error_code="PERMISSION_DENIED",
                detail={
                    "phone": "13812345678",
                    "email": "zhangsan@example.com",
                    "id_card_last4": "1234",
                    "monthly_salary_cny": 45000,
                    "nested": {
                        "current_salary_monthly_cny": 35000,
                        "expected_salary_monthly_cny": 50000,
                        "note": "safe-text",
                    },
                },
            )

        res = self.ana.ana_query_audit_logs(
            operator_id="QL0608",
            entity_id="APP-TEST-PII",
            error_code="PERMISSION_DENIED",
            profile="recruiter",
            action="CREATE",
            start_at="2026-11-24T00:00:00+08:00",
            end_at="2026-11-25T00:00:00+08:00",
        )
        self.assertEqual(res["total"], 1)
        detail = res["items"][0]["detail"]
        self.assertEqual(detail["phone"], "138****5678")
        self.assertEqual(detail["email"], "z***@example.com")
        self.assertEqual(detail["id_card_last4"], "[REDACTED]")
        self.assertEqual(detail["monthly_salary_cny"], "[REDACTED]")
        self.assertEqual(detail["nested"]["current_salary_monthly_cny"], "[REDACTED]")
        self.assertEqual(detail["nested"]["expected_salary_monthly_cny"], "[REDACTED]")
        self.assertEqual(detail["nested"]["note"], "safe-text")

    def test_non_analytics_role_denied_and_audited(self) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            self.ana.ana_list_org_and_requisitions(operator_id="QL0102")
        self.assertEqual(ctx.exception.error_code, ErrorCode.PERMISSION_DENIED)

        logs = self.ana.ana_query_audit_logs(
            operator_id="QL0608",
            target_operator_id="QL0102",
            result_status="DENIED",
            tool_name="ana_list_org_and_requisitions",
        )
        self.assertGreaterEqual(logs["total"], 1)

    def test_stdio_exposes_seven_analytics_tools(self) -> None:
        responses, _ = _run_stdio_session(
            "analytics",
            self.db_path,
            [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                {
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {
                        "name": "ana_get_bottleneck_and_loss_reasons",
                        "arguments": {"operator_id": "QL0608", "req_id": "REQ-2026-001"},
                    },
                },
            ],
            bound_operator="QL0608",
        )
        tool_names = {t["name"] for t in responses[1]["result"]["tools"]}
        self.assertEqual(len(tool_names), 7)
        self.assertIn("ana_list_org_and_requisitions", tool_names)
        self.assertIn("ana_get_bottleneck_and_loss_reasons", tool_names)
        payload = json.loads(responses[2]["result"]["content"][0]["text"])
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["offer_loss_summary"]["total_offers"], 3)
