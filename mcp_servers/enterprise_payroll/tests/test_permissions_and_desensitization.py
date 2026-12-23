"""角色权限矩阵、ABAC 保密组隔离、假名化脱敏与小样本防反推集成测试。"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_payroll.db import PayrollDB
from mcp_servers.enterprise_payroll.errors import ErrorCode, PayrollError
from mcp_servers.enterprise_payroll.services.payroll_audit_service import (
    PayrollAuditService,
)


class PermissionsAndDesensitizationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmp.name) / "payroll_perm.db"
        self.db = PayrollDB(self.db_path)
        self.svc = PayrollAuditService(self.db)

    def tearDown(self) -> None:
        self.db.close_all()
        self._tmp.cleanup()

    def test_bound_operator_mismatch_denied(self) -> None:
        bound_svc = PayrollAuditService(self.db, bound_operator="P9001")
        with self.assertRaises(PayrollError) as ctx:
            bound_svc.pay_list_runs_and_scopes(operator_id="P9002")
        self.assertEqual(ctx.exception.error_code, ErrorCode.OPERATOR_MISMATCH)

    def test_pay05_specialist_confidential_and_cross_group_denied(self) -> None:
        scopes = self.svc.pay_list_runs_and_scopes(operator_id="P9002")
        pg_ids = {pg["pay_group_id"] for pg in scopes["pay_groups"]}
        self.assertEqual(pg_ids, {"PG_EC_REG"})

        with self.assertRaises(PayrollError) as ctx_conf:
            self.svc.pay_get_employee_variance_ranking(
                operator_id="P9002", run_id="RUN-2026-12-EXEC"
            )
        self.assertEqual(ctx_conf.exception.error_code, ErrorCode.CONFIDENTIAL_SCOPE_DENIED)

        with self.assertRaises(PayrollError) as ctx_cross:
            self.svc.pay_get_run_variance_summary(
                operator_id="P9002", run_id="RUN-2026-12-HQ"
            )
        self.assertEqual(ctx_cross.exception.error_code, ErrorCode.PAY_GROUP_SCOPE_DENIED)

        with self.db.connect() as conn:
            denied = conn.execute(
                "SELECT COUNT(*) FROM payroll_audit_logs WHERE operator_id = 'P9002' AND outcome = 'DENIED'"
            ).fetchone()[0]
        self.assertGreaterEqual(denied, 2)

    def test_finance_reviewer_aggregate_only(self) -> None:
        overview = self.svc.pay_get_run_variance_summary(
            operator_id="P9003", run_id="RUN-2026-12-EXEC", group_by="NONE"
        )
        self.assertIn("summary", overview)
        with self.assertRaises(PayrollError) as ctx_drill:
            self.svc.pay_get_run_variance_summary(
                operator_id="P9003", run_id="RUN-2026-12-EXEC", group_by="DEPARTMENT"
            )
        self.assertEqual(ctx_drill.exception.error_code, ErrorCode.CONFIDENTIAL_SCOPE_DENIED)

        for fn in (
            lambda: self.svc.pay_get_employee_variance_ranking(
                operator_id="P9003", run_id="RUN-2026-12-HQ"
            ),
            lambda: self.svc.pay_get_employee_pay_diff_detail(
                operator_id="P9003", run_id="RUN-2026-12-HQ", employee_ids=["E1028"]
            ),
            lambda: self.svc.pay_get_employee_change_evidence(
                operator_id="P9003", run_id="RUN-2026-12-HQ", employee_ids=["E1028"]
            ),
            lambda: self.svc.pay_query_audit_logs(operator_id="P9003"),
        ):
            with self.assertRaises(PayrollError) as ctx:
                fn()
            self.assertEqual(ctx.exception.error_code, ErrorCode.PERMISSION_DENIED)

    def test_pay06_internal_auditor_pseudonymization_and_hrbp_denied(self) -> None:
        with self.assertRaises(PayrollError) as ctx:
            self.svc.pay_list_runs_and_scopes(operator_id="P9005")
        self.assertEqual(ctx.exception.error_code, ErrorCode.PERMISSION_DENIED)

        ranking = self.svc.pay_get_employee_variance_ranking(
            operator_id="P9004", run_id="RUN-2026-12-HQ", limit=5
        )
        raw_text = json.dumps(ranking, ensure_ascii=False)
        for item in ranking["items"]:
            self.assertTrue(item["employee_id"].startswith("EMP-MASK-"))
            self.assertIsNone(item["employee_name"])
        for real_name in ("张涛", "刘洋", "黄伟", "吴桐", "郑凯", "冯磊", "徐浩"):
            self.assertNotIn(real_name, raw_text)

        logs = self.svc.pay_query_audit_logs(
            operator_id="P9004", entity_id="ADJ-2026-12-003"
        )
        self.assertGreaterEqual(logs["total"], 1)
        detail = logs["items"][0]["detail"]
        self.assertEqual(detail["phone"], "***REDACTED***")
        self.assertTrue(str(detail["employee_id"]).startswith("EMP-MASK-"))

    def test_specialist_audit_log_scope(self) -> None:
        logs = self.svc.pay_query_audit_logs(operator_id="P9002")
        for row in logs["items"]:
            self.assertTrue(
                row["operator_id"] == "P9002"
                or row["entity_id"] in ("RUN-2026-11-EC", "RUN-2026-12-EC")
            )


if __name__ == "__main__":
    unittest.main()
