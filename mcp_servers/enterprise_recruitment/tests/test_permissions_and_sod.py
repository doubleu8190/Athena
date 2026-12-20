"""权限治理、部门 ABAC、职责分离（SoD）、盲评脱敏、幂等性与审计日志测试（E2E-12）。"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.analytics_service import AnalyticsService
from mcp_servers.enterprise_recruitment.services.candidate_service import CandidateService
from mcp_servers.enterprise_recruitment.services.interview_service import InterviewService
from mcp_servers.enterprise_recruitment.services.requisition_service import RequisitionService


class PermissionsAndSodTest(unittest.TestCase):
    """覆盖 RBAC / ABAC / SoD / 强绑定 / 盲评脱敏 / 幂等 / 审计闭环。"""

    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "test_perm.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()

        self.req = RequisitionService(self.db)
        self.cand = CandidateService(self.db)
        self.iv = InterviewService(self.db)
        self.ana = AnalyticsService(self.db)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def _assert_error(self, code: str, fn, *args, **kwargs) -> RecruitmentError:
        with self.assertRaises(RecruitmentError) as ctx:
            fn(*args, **kwargs)
        self.assertEqual(ctx.exception.error_code, code, f"期望错误码 {code}，实际 {ctx.exception}")
        return ctx.exception

    def test_rbac_and_inactive_operator_denied(self) -> None:
        # 1. 普通面试官 QL0106 调用审批工具应触发 PERMISSION_DENIED
        self._assert_error(
            ErrorCode.PERMISSION_DENIED,
            self.req.apr_list_my_approvals,
            operator_id="QL0106",
        )
        # 2. 离职员工 QL0112 调用任何工具应触发 OPERATOR_INACTIVE
        self._assert_error(
            ErrorCode.OPERATOR_INACTIVE,
            self.iv.iv_list_my_interviews,
            operator_id="QL0112",
        )
        # 3. 不存在的工号应触发 OPERATOR_NOT_FOUND
        self._assert_error(
            ErrorCode.OPERATOR_NOT_FOUND,
            self.req.rec_list_requisitions,
            operator_id="QL9999",
        )

    def test_department_abac_isolation(self) -> None:
        # QL0102 是研发中心基础平台主管（DEPT_RD_PLAT），无权查看硬件部 DEPT_HW_SYS 的 HC 预算
        self._assert_error(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            self.req.hm_get_department_hc_overview,
            operator_id="QL0102",
            department_id="DEPT_HW_SYS",
        )
        # 无权在硬件部创建需求
        self._assert_error(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            self.req.hm_create_or_update_requisition,
            operator_id="QL0102",
            action="CREATE",
            department_id="DEPT_HW_SYS",
            job_title="越权测试岗位",
            job_family="HW",
            level="P6",
            hc_total=1,
        )
        # 本部门 DEPT_RD_PLAT 则可正常查看
        ok_hc = self.req.hm_get_department_hc_overview(operator_id="QL0102", department_id="DEPT_RD_PLAT")
        self.assertTrue(ok_hc["ok"])

    def test_bound_operator_enforcement(self) -> None:
        bound_req = RequisitionService(self.db, bound_operator="QL0604")
        # 传入一致工号通过
        ok = bound_req.rec_list_requisitions(operator_id="QL0604")
        self.assertTrue(ok["ok"])
        # 传入不一致工号触发 OPERATOR_MISMATCH
        self._assert_error(
            ErrorCode.OPERATOR_MISMATCH,
            bound_req.rec_list_requisitions,
            operator_id="QL0605",
        )

    def test_sod_no_self_approval_and_no_repeat_approval(self) -> None:
        # 1. 研发 VP QL0101 亲自发起本部门需求（P8 需多级审批）-> 尝试自批应触发 SOD_VIOLATION
        created = self.req.hm_create_or_update_requisition(
            operator_id="QL0101",
            action="CREATE",
            department_id="DEPT_RD_PLAT",
            job_title="首席架构师",
            job_family="TECH",
            level="P8",
            hc_total=1,
        )
        apr_id = created["approval"]["approval_id"]
        self.assertIsNotNone(apr_id)

        detail = self.req.apr_get_approval_detail(operator_id="QL0601", approval_id=apr_id)
        step1_approver = detail["nodes"][0]["assignee_id"]
        if step1_approver == "QL0101":
            self._assert_error(
                ErrorCode.SOD_VIOLATION,
                self.req.apr_approve,
                operator_id="QL0101",
                approval_id=apr_id,
                comment="尝试自己批自己",
            )
            # 禁止转签给发起人自己（触发 SoD 拦截）
            self._assert_error(
                ErrorCode.SOD_VIOLATION,
                self.req.apr_delegate_approval,
                operator_id="QL0101",
                approval_id=apr_id,
                delegate_to_employee_id="QL0101",
                reason="无效自转",
            )
            # 转签给其他 VP（QL0201）后代审通过
            self.req.apr_delegate_approval(
                operator_id="QL0101",
                approval_id=apr_id,
                delegate_to_employee_id="QL0201",
                reason="利益回避转签",
            )
            self.req.apr_approve(operator_id="QL0201", approval_id=apr_id, comment="代审通过")

        # 2. 多级审批链禁止同一人重复审批多个节点：尝试将步骤 2 转签给已批过步骤 1 的 QL0201 直接触发 SOD_VIOLATION
        detail2 = self.req.apr_get_approval_detail(operator_id="QL0601", approval_id=apr_id)
        pending_nodes = [n for n in detail2["nodes"] if n["decision"] == "PENDING"]
        if pending_nodes:
            curr_approver = pending_nodes[0]["assignee_id"]
            self._assert_error(
                ErrorCode.SOD_VIOLATION,
                self.req.apr_delegate_approval,
                operator_id=curr_approver,
                approval_id=apr_id,
                delegate_to_employee_id="QL0201",
                reason="测试重复审批拦截",
            )

    def test_interviewer_blind_masking_and_salary_redaction(self) -> None:
        # IV-2026-001 中 QL0106 已提交 FB-2026-001，QL0107 尚未提交
        brief_before = self.iv.iv_get_interview_brief(operator_id="QL0107", interview_id="IV-2026-001")
        # 1. 敏感字段必须脱敏（不包含 expected_monthly_salary_cny）
        cand_info = brief_before["candidate"]
        self.assertNotIn("expected_monthly_salary_cny", cand_info)
        # 2. 盲评隔离：未提交前不可见 QL0106 的面评
        self.assertEqual(brief_before["peer_feedbacks"], [])
        self.assertTrue(brief_before["blind_masked"])

        # QL0107 提交面评后，即可见同场他人面评
        self.iv.iv_submit_feedback(
            operator_id="QL0107",
            interview_id="IV-2026-001",
            recommendation="HIRE",
            overall_score=4.0,
            dimension_scores={"coding": 4.0, "system_design": 4.0},
            strengths="基础扎实",
            concerns="大型分布式经验略少",
        )
        brief_after = self.iv.iv_get_interview_brief(operator_id="QL0107", interview_id="IV-2026-001")
        self.assertFalse(brief_after["blind_masked"])
        iv_ids_visible = {fb["interviewer_id"] for fb in brief_after["peer_feedbacks"]}
        self.assertIn("QL0106", iv_ids_visible)

        # 重复提交面评应被拦截
        self._assert_error(
            ErrorCode.FEEDBACK_ALREADY_SUBMITTED,
            self.iv.iv_submit_feedback,
            operator_id="QL0107",
            interview_id="IV-2026-001",
            recommendation="STRONG_HIRE",
            overall_score=5.0,
            dimension_scores={"coding": 5.0},
            strengths="重复提交",
            concerns="无",
        )

    def test_idempotency_hit_and_conflict(self) -> None:
        payload = {
            "name": "幂等测试候选人",
            "phone": "13711223344",
            "email": "idem@example.com",
        }
        r1 = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload=payload,
            idempotency_key="IDEM-KEY-001",
        )
        # 同 key + 同参数 -> 命中幂等缓存，返回完全相同的 application_id
        r2 = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload=payload,
            idempotency_key="IDEM-KEY-001",
        )
        self.assertEqual(r1["application"]["application_id"], r2["application"]["application_id"])

        # 同 key + 不同参数 -> 触发 IDEMPOTENCY_CONFLICT
        self._assert_error(
            ErrorCode.IDEMPOTENCY_CONFLICT,
            self.cand.rec_submit_application,
            operator_id="QL0604",
            req_id="REQ-2026-002",
            candidate_payload=payload,
            idempotency_key="IDEM-KEY-001",
        )

    def test_denied_operations_recorded_in_audit_logs(self) -> None:
        # 触发一次部门越权拒绝
        self._assert_error(
            ErrorCode.DEPARTMENT_SCOPE_DENIED,
            self.req.hm_get_department_hc_overview,
            operator_id="QL0102",
            department_id="DEPT_SALES_EAST",
        )
        logs = self.ana.ana_query_audit_logs(
            operator_id="QL0608",
            target_operator_id="QL0102",
            result_status="DENIED",
        )
        self.assertGreaterEqual(len(logs["items"]), 1)
        self.assertEqual(logs["items"][0]["error_code"], ErrorCode.DEPARTMENT_SCOPE_DENIED)

    def test_sim_admin_rbac_enforcement(self) -> None:
        from mcp_servers.enterprise_recruitment.accounts import provision_role_accounts
        from mcp_servers.enterprise_recruitment.services.simulation_service import SimulationService

        provision_role_accounts(self.db)
        sim = SimulationService(self.db)
        self._assert_error(
            ErrorCode.PERMISSION_DENIED,
            sim.sim_get_clock,
            operator_id="U9014",
        )
        self._assert_error(
            ErrorCode.PERMISSION_DENIED,
            sim.sim_advance_time,
            delta_days=1.0,
            operator_id="U9014",
        )
        res = sim.sim_get_clock(operator_id="U9010")
        self.assertTrue(res["ok"])
        adv = sim.sim_advance_time(delta_hours=1.0, operator_id="U9010")
        self.assertTrue(adv["ok"])


if __name__ == "__main__":
    unittest.main()
