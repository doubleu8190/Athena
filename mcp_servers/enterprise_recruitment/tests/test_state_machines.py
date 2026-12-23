"""11 个有状态实体集中式状态机与 SQLite CHECK 约束集成测试。"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from typing import Any

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.candidate_service import CandidateService
from mcp_servers.enterprise_recruitment.services.interview_service import InterviewService
from mcp_servers.enterprise_recruitment.services.offer_bgc_service import OfferBgcService
from mcp_servers.enterprise_recruitment.services.requisition_service import (
    RequisitionService,
)
from mcp_servers.enterprise_recruitment.services.simulation_service import (
    SimulationService,
)
from mcp_servers.enterprise_recruitment.services.vendor_campus_service import (
    VendorCampusService,
)


class StateMachinesIntegrationTest(unittest.TestCase):
    """基于真实 SQLite WAL 库校验全部 11 个实体的状态机守卫、跨实体联动与 CHECK 约束。"""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmp.name) / "state.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()
        self.req = RequisitionService(self.db)
        self.cand = CandidateService(self.db)
        self.iv = InterviewService(self.db)
        self.offer = OfferBgcService(self.db)
        self.vc = VendorCampusService(self.db)
        self.sim = SimulationService(self.db)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _assert_state_error(
        self,
        fn: Any,
        *,
        expected_entity_type: str,
        expected_action: str | None = None,
        expected_target: str | None = ...,
        **kwargs: Any,
    ) -> dict[str, Any]:
        with self.assertRaises(RecruitmentError) as ctx:
            fn(**kwargs)
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_STATE_TRANSITION)
        details = ctx.exception.details
        for key in (
            "entity_type",
            "entity_id",
            "current_state",
            "target_state",
            "allowed_states",
            "action",
        ):
            self.assertIn(key, details, f"缺少诊断字段 {key}: {details}")
        self.assertEqual(details["entity_type"], expected_entity_type)
        self.assertIsInstance(details["allowed_states"], list)
        if expected_action is not None:
            self.assertEqual(details["action"], expected_action)
        if expected_target is not ...:
            self.assertEqual(details["target_state"], expected_target)
        return details

    def _assert_error_code(self, expected_code: str, fn: Any, **kwargs: Any) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            fn(**kwargs)
        self.assertEqual(ctx.exception.error_code, expected_code)

    # ---------------- Application ----------------

    def test_application_invalid_transitions_and_guards(self) -> None:
        # 1. 显式 target_stage 跨阶段跳变
        sub = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={
                "name": "测试跳变",
                "phone": "13900001111",
                "email": "jump@example.com",
            },
        )
        app_id = sub["application"]["application_id"]
        self._assert_state_error(
            self.cand.rec_advance_or_reject_application,
            expected_entity_type="application",
            expected_action="ADVANCE",
            expected_target="OFFER_DRAFT",
            operator_id="QL0604",
            application_id=app_id,
            action="ADVANCE",
            target_stage="OFFER_DRAFT",
        )

        # 2. 终态复活拦截（REJECTED -> SCREENING）
        self._assert_state_error(
            self.cand.rec_advance_or_reject_application,
            expected_entity_type="application",
            expected_action="ADVANCE",
            expected_target="SCREENING",
            operator_id="QL0604",
            application_id="APP-2026-035",
            action="ADVANCE",
            target_stage="SCREENING",
        )

        # 3. 未完面直接推进 OFFER_DRAFT 应报 INTERVIEW_ROUNDS_INCOMPLETE
        self._assert_error_code(
            ErrorCode.INTERVIEW_ROUNDS_INCOMPLETE,
            self.cand.rec_advance_or_reject_application,
            operator_id="QL0604",
            application_id="APP-2026-012",
            action="ADVANCE",
            target_stage="OFFER_DRAFT",
        )

        # 4. Offer / 待入职阶段禁止直接 REJECT
        for stage_app in ("APP-2026-022", "APP-2026-026", "APP-2026-029"):
            self._assert_state_error(
                self.cand.rec_advance_or_reject_application,
                expected_entity_type="application",
                expected_action="REJECT",
                expected_target="REJECTED",
                operator_id="QL0604",
                application_id=stage_app,
                action="REJECT",
                reason="非法淘汰",
            )

        # 5. 终态排面试被拦截
        self._assert_state_error(
            self.iv.rec_schedule_interview,
            expected_entity_type="application",
            expected_action="SCHEDULE",
            expected_target=None,
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-035",
            round_type="TECH_1",
            interviewer_ids=["QL0106"],
            start_at="2026-11-28T10:00:00+08:00",
            end_at="2026-11-28T11:00:00+08:00",
            mode="VIDEO",
        )

        # 6. 非 OFFER_ACCEPTED 发起背调被拦截
        self._assert_state_error(
            self.offer.vop_initiate_background_check,
            expected_entity_type="application",
            expected_action="INITIATE_BGC",
            expected_target=None,
            operator_id="QL0606",
            application_id="APP-2026-012",
        )

    # ---------------- Requisition & Cascade Cancel ----------------

    def test_requisition_guards_and_close_cascades_approval(self) -> None:
        # 1. 创建一个需要审批的高职级增编需求
        created = self.req.hm_create_or_update_requisition(
            operator_id="QL0102",
            action="CREATE",
            department_id="DEPT_RD_PLAT",
            job_title="首席架构师",
            job_family="TECH",
            level="P8",
            hc_type="INCREMENTAL",
            hc_total=1,
            city="上海",
        )
        req_id = created["requisition"]["req_id"]
        apr_id = created["approval"]["approval_id"]
        self.assertEqual(created["requisition"]["status"], "PENDING_APPROVAL")

        # 2. PENDING_APPROVAL 不可冻结 / 不可解冻
        self._assert_state_error(
            self.req.hm_create_or_update_requisition,
            expected_entity_type="requisition",
            expected_action="FREEZE",
            expected_target="FROZEN",
            operator_id="QL0102",
            action="FREEZE",
            req_id=req_id,
        )
        self._assert_state_error(
            self.req.hm_create_or_update_requisition,
            expected_entity_type="requisition",
            expected_action="UNFREEZE",
            expected_target=None,
            operator_id="QL0102",
            action="UNFREEZE",
            req_id=req_id,
        )

        # 3. 关闭需求自动级联取消审批单
        closed = self.req.hm_create_or_update_requisition(
            operator_id="QL0102",
            action="CLOSE",
            req_id=req_id,
        )
        self.assertEqual(closed["requisition"]["status"], "CLOSED")
        self.assertIn(apr_id, closed["cancelled_approvals"])

        with self.db.read_connection() as conn:
            wf_status = conn.execute(
                "SELECT status FROM approval_workflows WHERE approval_id = ?", (apr_id,)
            ).fetchone()[0]
            self.assertEqual(wf_status, "CANCELLED")

        # 4. 后续审批人再批已取消审批单应被拒
        self._assert_state_error(
            self.req.apr_approve,
            expected_entity_type="approval_workflow",
            expected_action="APPROVE",
            expected_target="APPROVED",
            operator_id="QL0101",
            approval_id=apr_id,
        )

        # 5. 已关闭需求禁止修改面试官池
        self._assert_state_error(
            self.req.hm_configure_interviewer_pool,
            expected_entity_type="requisition",
            expected_action="CONFIGURE_INTERVIEWER_POOL",
            expected_target=None,
            operator_id="QL0102",
            req_id=req_id,
            interviewer_ids=["QL0106"],
        )

        # 6. UPDATE 调小 hc_total 小于已锁定 + 已入职人数被拦截
        with self.db.read_connection() as conn:
            row = conn.execute(
                "SELECT req_id, hc_reserved, hc_filled FROM requisitions "
                "WHERE status = 'OPEN' AND (hc_reserved + hc_filled) >= 1 LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(row)
        self._assert_error_code(
            ErrorCode.INVALID_PARAMETER,
            self.req.hm_create_or_update_requisition,
            operator_id="QL0603",
            action="UPDATE",
            req_id=row["req_id"],
            hc_total=0,
        )

    # ---------------- Offer & ApprovalWorkflow ----------------

    def test_offer_revoke_cascade_and_invalid_revisions(self) -> None:
        # 1. 创建 Offer 并提审，撤回后关联审批单自动取消
        draft = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="CREATE",
            application_id="APP-2026-023",
            level="P6",
            monthly_salary_cny=34000.0,
            planned_start_date="2027-01-04",
        )
        offer_id = draft["offer"]["offer_id"]
        sub = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="SUBMIT_APPROVAL",
            application_id="APP-2026-023",
            offer_id=offer_id,
        )
        apr_id = sub["approval"]["approval_id"]
        revoked = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="REVOKE",
            application_id="APP-2026-023",
            offer_id=offer_id,
        )
        self.assertEqual(revoked["status"], "REVOKED")
        self.assertIn(apr_id, revoked["cancelled_approvals"])

        # 2. 重复撤回被拒
        self._assert_state_error(
            self.offer.rec_manage_offer_draft,
            expected_entity_type="offer",
            expected_action="REVOKE",
            expected_target="REVOKED",
            operator_id="QL0604",
            action="REVOKE",
            application_id="APP-2026-023",
            offer_id=offer_id,
        )

        # 3. 审批人再审已取消单被拒
        self._assert_state_error(
            self.req.apr_approve,
            expected_entity_type="approval_workflow",
            expected_action="APPROVE",
            expected_target="APPROVED",
            operator_id="QL0101",
            approval_id=apr_id,
        )

        # 4. 已 ONBOARDED 投递关联的 ACCEPTED Offer 撤回被拒
        with self.db.read_connection() as conn:
            onboarded_ofr = conn.execute(
                "SELECT o.offer_id, o.application_id FROM offers o "
                "JOIN applications a ON a.application_id = o.application_id "
                "WHERE a.stage = 'ONBOARDED' AND o.status = 'ACCEPTED' LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(onboarded_ofr)
        self._assert_state_error(
            self.offer.rec_manage_offer_draft,
            expected_entity_type="application",
            expected_action="REVOKE",
            expected_target="WITHDRAWN",
            operator_id="QL0604",
            action="REVOKE",
            application_id=onboarded_ofr["application_id"],
            offer_id=onboarded_ofr["offer_id"],
        )

        # 5. 非最新版本 Offer 修订被拒
        with self.db.write_transaction() as conn:
            conn.execute(
                "UPDATE offers SET is_latest = 0 WHERE offer_id = 'OFR-2026-001'"
            )
        self._assert_state_error(
            self.offer.rec_manage_offer_draft,
            expected_entity_type="offer",
            expected_action="REVISE",
            expected_target="SUPERSEDED",
            operator_id="QL0604",
            action="REVISE",
            application_id="APP-2026-021",
            offer_id="OFR-2026-001",
            monthly_salary_cny=38000.0,
        )

    # ---------------- Interview ----------------

    def test_interview_terminal_state_guards(self) -> None:
        # 1. 已 COMPLETED 面试不可改期、取消、标缺席或接收候选人回复
        self._assert_state_error(
            self.iv.rec_schedule_interview,
            expected_entity_type="interview",
            expected_action="RESCHEDULE",
            expected_target=None,
            operator_id="QL0604",
            action="RESCHEDULE",
            interview_id="IV-2026-006",
            start_at="2026-11-28T10:00:00+08:00",
            end_at="2026-11-28T11:00:00+08:00",
        )
        self._assert_state_error(
            self.iv.rec_schedule_interview,
            expected_entity_type="interview",
            expected_action="CANCEL",
            expected_target="CANCELLED",
            operator_id="QL0604",
            action="CANCEL",
            interview_id="IV-2026-006",
        )
        self._assert_state_error(
            self.iv.iv_report_candidate_no_show,
            expected_entity_type="interview",
            expected_action="REPORT_NO_SHOW",
            expected_target="CANDIDATE_NO_SHOW",
            operator_id="QL0111",
            interview_id="IV-2026-006",
        )
        self._assert_state_error(
            self.sim.sim_candidate_interview_reply,
            expected_entity_type="interview",
            expected_action="CANDIDATE_CONFIRM",
            expected_target="CANDIDATE_CONFIRMED",
            operator_id="QL0604",
            interview_id="IV-2026-006",
            reply="CONFIRM",
        )

    # ---------------- Assessment ----------------

    def test_assessment_callback_cannot_overwrite_terminal_state(self) -> None:
        with self.db.read_connection() as conn:
            asm = conn.execute(
                "SELECT assessment_id FROM assessments WHERE status IN ('PASSED', 'FAILED', 'EXPIRED') LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(asm)
        self._assert_state_error(
            self.sim.sim_assessment_callback,
            expected_entity_type="assessment",
            expected_action="ASSESSMENT_CALLBACK",
            expected_target="PASSED",
            operator_id="QL0604",
            assessment_id=asm["assessment_id"],
            score=95.0,
        )

    # ---------------- BackgroundCheck ----------------

    def test_background_check_guards(self) -> None:
        # 1. 非 APPEAL_PENDING 回调 APPEAL_CLEARED 被拒
        with self.db.read_connection() as conn:
            init_bgc = conn.execute(
                "SELECT bgc_id FROM background_checks WHERE status IN ('INITIATED', 'IN_PROGRESS') LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(init_bgc)
        self._assert_state_error(
            self.sim.sim_bgc_callback,
            expected_entity_type="background_check",
            expected_action="BGC_CALLBACK",
            expected_target="APPEAL_CLEARED",
            operator_id="QL0604",
            bgc_id=init_bgc["bgc_id"],
            result="APPEAL_CLEARED",
            items_json={"identity": "PASS"},
        )

        # 2. 已 GREEN 不可再次回调覆盖
        with self.db.read_connection() as conn:
            green_bgc = conn.execute(
                "SELECT bgc_id FROM background_checks WHERE status = 'GREEN' LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(green_bgc)
        self._assert_state_error(
            self.sim.sim_bgc_callback,
            expected_entity_type="background_check",
            expected_action="BGC_CALLBACK",
            expected_target="RED",
            operator_id="QL0604",
            bgc_id=green_bgc["bgc_id"],
            result="RED",
            items_json={"identity": "FAIL"},
        )

        # 3. 重复发起黄灯特批被拒
        self.offer.vop_handle_bgc_exception(
            operator_id="QL0606",
            action="REQUEST_YELLOW_WAIVER",
            bgc_id="BGC-2026-003",
            justification="首次特批",
        )
        self._assert_state_error(
            self.offer.vop_handle_bgc_exception,
            expected_entity_type="background_check",
            expected_action="REQUEST_YELLOW_WAIVER",
            expected_target="YELLOW_WAIVED",
            operator_id="QL0606",
            action="REQUEST_YELLOW_WAIVER",
            bgc_id="BGC-2026-003",
            justification="重复特批",
        )

    # ---------------- OnboardingHandoff ----------------

    def test_onboarding_handoff_terminal_guards(self) -> None:
        with self.db.read_connection() as conn:
            ho = conn.execute(
                "SELECT handoff_id FROM onboarding_handoffs WHERE status IN ('ONBOARDED', 'NO_SHOW', 'PROBATION_EXITED') LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(ho)
        self._assert_state_error(
            self.sim.sim_onboarding_and_state_control,
            expected_entity_type="onboarding_handoff",
            expected_action="SUBMIT_MEDICAL",
            expected_target=None,
            operator_id="QL0604",
            action="SUBMIT_MEDICAL",
            handoff_id=ho["handoff_id"],
            medical_passed=True,
        )

    # ---------------- AgencySettlement & ReferralBonus ----------------

    def test_settlement_and_referral_bonus_guards(self) -> None:
        # 1. 猎头结算重复提交异常审批被拒
        with self.db.read_connection() as conn:
            stl = conn.execute(
                "SELECT settlement_id FROM agency_settlements WHERE status = 'LOCKED_IN_GUARANTEE' LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(stl)
        self.vc.vop_manage_agency_settlement(
            operator_id="QL0606",
            action="REQUEST_EXCEPTION",
            settlement_id=stl["settlement_id"],
            note="首次异常审批",
        )
        self._assert_state_error(
            self.vc.vop_manage_agency_settlement,
            expected_entity_type="agency_settlement",
            expected_action="REQUEST_EXCEPTION",
            expected_target="PENDING_APPROVAL",
            operator_id="QL0606",
            action="REQUEST_EXCEPTION",
            settlement_id=stl["settlement_id"],
            note="重复异常审批",
        )

        # 2. 内推奖金已 APPROVED / VOIDED 不可再次发放
        with self.db.read_connection() as conn:
            bon = conn.execute(
                "SELECT bonus_id FROM referral_bonuses WHERE status = 'WAITING_PROBATION' LIMIT 1"
            ).fetchone()
        if bon is None:
            with self.db.read_connection() as conn:
                bon = conn.execute(
                    "SELECT bonus_id FROM referral_bonuses LIMIT 1"
                ).fetchone()
        self.assertIsNotNone(bon)
        with self.db.write_transaction() as conn:
            conn.execute(
                "UPDATE referral_bonuses SET status = 'VOIDED' WHERE bonus_id = ?",
                (bon["bonus_id"],),
            )
        self._assert_state_error(
            self.vc.vop_manage_referral_bonus,
            expected_entity_type="referral_bonus",
            expected_action="APPROVE_PAYOUT",
            expected_target="APPROVED",
            operator_id="QL0606",
            action="APPROVE_PAYOUT",
            bonus_id=bon["bonus_id"],
        )

    # ---------------- CampusEvent ----------------

    def test_campus_event_and_batch_offer_guards(self) -> None:
        with self.db.read_connection() as conn:
            ev = conn.execute(
                "SELECT event_id, req_id FROM campus_events WHERE status = 'OPEN' LIMIT 1"
            ).fetchone()
        self.assertIsNotNone(ev)
        ev_id = ev["event_id"]

        # 1. 关闭场次后修改、重复关闭、录结果均被拒
        self.vc.cmp_manage_event(
            operator_id="QL0607", action="CLOSE", event_id=ev_id
        )
        self._assert_state_error(
            self.vc.cmp_manage_event,
            expected_entity_type="campus_event",
            expected_action="UPDATE",
            expected_target=None,
            operator_id="QL0607",
            action="UPDATE",
            event_id=ev_id,
            event_name="改名测试",
        )
        self._assert_state_error(
            self.vc.cmp_manage_event,
            expected_entity_type="campus_event",
            expected_action="CLOSE",
            expected_target="COMPLETED",
            operator_id="QL0607",
            action="CLOSE",
            event_id=ev_id,
        )
        self._assert_state_error(
            self.vc.cmp_record_group_results,
            expected_entity_type="campus_event",
            expected_action="RECORD_GROUP_RESULTS",
            expected_target=None,
            operator_id="QL0607",
            event_id=ev_id,
            results=[],
        )

        # 2. 对未进面的投递（SCREENING）批签校招标准包 Offer 被拒
        self._assert_state_error(
            self.vc.cmp_batch_issue_standard_offers,
            expected_entity_type="application",
            expected_action="BATCH_ISSUE_CAMPUS_OFFERS",
            expected_target=None,
            operator_id="QL0607",
            req_id="REQ-2026-013",
            application_ids=["APP-2026-054"],
            planned_start_date="2027-07-01",
        )

    # ---------------- SQLite CHECK 约束 ----------------

    def test_sqlite_check_constraints_reject_invalid_states(self) -> None:
        cases = [
            ("requisitions", "status", "req_id", "REQ-2026-001"),
            ("applications", "stage", "application_id", "APP-2026-001"),
            ("offers", "status", "offer_id", "OFR-2026-001"),
            ("interviews", "status", "interview_id", "IV-2026-006"),
            ("assessments", "status", "assessment_id", None),
            ("background_checks", "status", "bgc_id", "BGC-2026-003"),
            ("onboarding_handoffs", "status", "handoff_id", None),
            ("approval_workflows", "status", "approval_id", None),
            ("approval_nodes", "decision", "node_id", None),
            ("agency_settlements", "status", "settlement_id", None),
            ("referral_bonuses", "status", "bonus_id", None),
            ("campus_events", "status", "event_id", None),
        ]
        with self.db.write_transaction() as conn:
            for table, column, pk_col, pk_val in cases:
                if pk_val is None:
                    row = conn.execute(
                        f"SELECT {pk_col} FROM {table} LIMIT 1"
                    ).fetchone()
                    self.assertIsNotNone(row, f"表 {table} 缺少测试行")
                    pk_val = row[0]
                with self.assertRaises(
                    sqlite3.IntegrityError, msg=f"{table}.{column} 未拦截非法值"
                ):
                    conn.execute(
                        f"UPDATE {table} SET {column} = '__INVALID_STATE__' WHERE {pk_col} = ?",
                        (pk_val,),
                    )


if __name__ == "__main__":
    unittest.main()
