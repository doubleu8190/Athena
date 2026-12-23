"""端到端业务闭环测试（E2E-01 至 E2E-11，零 Mock，真实 SQLite WAL）。"""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.analytics_service import AnalyticsService
from mcp_servers.enterprise_recruitment.services.candidate_service import CandidateService
from mcp_servers.enterprise_recruitment.services.interview_service import InterviewService
from mcp_servers.enterprise_recruitment.services.offer_bgc_service import OfferBgcService
from mcp_servers.enterprise_recruitment.services.requisition_service import RequisitionService
from mcp_servers.enterprise_recruitment.services.simulation_service import SimulationService
from mcp_servers.enterprise_recruitment.services.vendor_campus_service import VendorCampusService


class EnterpriseRecruitmentE2ETest(unittest.TestCase):
    """覆盖设计文档 E2E-01 ~ E2E-11 全部核心业务场景。"""

    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "test_recruit.db"
        self.db = RecruitmentDB(self.db_path)
        self.db.reset_to_baseline()

        self.req = RequisitionService(self.db)
        self.cand = CandidateService(self.db)
        self.iv = InterviewService(self.db)
        self.offer = OfferBgcService(self.db)
        self.vc = VendorCampusService(self.db)
        self.ana = AnalyticsService(self.db)
        self.sim = SimulationService(self.db)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def _assert_error(self, code: str, fn, *args, **kwargs) -> RecruitmentError:
        with self.assertRaises(RecruitmentError) as ctx:
            fn(*args, **kwargs)
        self.assertEqual(ctx.exception.error_code, code, f"期望错误码 {code}，实际 {ctx.exception}")
        return ctx.exception

    # ------------------------------------------------------------------
    # E2E-01: 社招全链路闭环（录入 -> 初筛 -> 笔试 -> 面试 -> Offer -> 背调 -> 入职）
    # ------------------------------------------------------------------
    def test_e2e_01_full_social_hiring_lifecycle(self) -> None:
        # 1. HR 录入新候选人投递 REQ-2026-001 (Java P6, 需笔试 pass=75, 需 TECH_1/TECH_2/HM/HRBP)
        sub = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={
                "name": "陆明远",
                "phone": "13900112233",
                "email": "lumingyuan@example.com",
                "current_company": "蓝海软件",
                "current_title": "高级 Java 工程师",
                "years_experience": 6.0,
                "education_degree": "硕士",
                "school": "上海交通大学",
                "skills": ["Java", "Spring Cloud", "Kafka", "MySQL"],
                "expected_salary_monthly_cny": 32000,
                "bgc_consent_signed": True,
            },
            source_channel="DIRECT",
        )
        app_id = sub["application"]["application_id"]
        self.assertEqual(sub["application"]["stage"], "APPLIED")

        # 2. HM 简历初筛通过 -> 进入 ASSESSMENT
        scr = self.cand.hm_submit_resume_screening(
            operator_id="QL0102",
            application_id=app_id,
            decision="PASS",
            comment="分布式经验扎实，安排笔试",
        )
        self.assertEqual(scr["application"]["stage"], "ASSESSMENT")

        # 3. 笔试未通过前排面试应被拦截
        self._assert_error(
            ErrorCode.ASSESSMENT_NOT_PASSED,
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            application_id=app_id,
            round_type="TECH_1",
            interviewer_ids=["QL0106"],
            start_at="2026-11-26T10:00:00+08:00",
            end_at="2026-11-26T11:00:00+08:00",
        )

        # 4. 派发笔试并模拟高分回调
        asmt = self.iv.vop_assign_assessment(
            operator_id="QL0606",
            application_id=app_id,
            test_template="JAVA_BACKEND_P6_V2",
            valid_hours=72.0,
        )
        cb = self.sim.sim_assessment_callback(
            operator_id="QL0604",
            assessment_id=asmt["assessment"]["assessment_id"],
            score=88.5,
            cheating_flagged=False,
            report_summary="并发与算法题表现优秀",
        )
        self.assertEqual(cb["assessment"]["status"], "PASSED")

        # 5. 依次安排并完成 4 轮面试（TECH_1, TECH_2, HM, HRBP）
        rounds = [
            ("TECH_1", ["QL0106"], "2026-11-26T10:00:00+08:00", "2026-11-26T11:00:00+08:00"),
            ("TECH_2", ["QL0107"], "2026-11-26T14:00:00+08:00", "2026-11-26T15:00:00+08:00"),
            ("HM_FINAL", ["QL0102"], "2026-11-27T10:00:00+08:00", "2026-11-27T11:00:00+08:00"),
            ("HR_FINAL", ["QL0603"], "2026-11-28T10:00:00+08:00", "2026-11-28T11:00:00+08:00"),
        ]
        for r_type, iv_ids, s_at, e_at in rounds:
            sch = self.iv.rec_schedule_interview(
                operator_id="QL0604",
                action="SCHEDULE",
                application_id=app_id,
                round_type=r_type,
                interviewer_ids=iv_ids,
                start_at=s_at,
                end_at=e_at,
                mode="VIDEO",
            )
            iv_id = sch["interview"]["interview_id"]
            self.sim.sim_candidate_interview_reply(interview_id=iv_id, reply="CONFIRM", operator_id="QL0604")
            fb = self.iv.iv_submit_feedback(
                operator_id=iv_ids[0],
                interview_id=iv_id,
                recommendation="STRONG_HIRE",
                overall_score=4.5,
                dimension_scores={"coding": 4.5, "system_design": 4.5, "communication": 4.5},
                strengths="架构清晰，落地能力强",
                concerns="无明显短板",
            )
            self.assertTrue(fb["blind_unlocked"])

        # 6. HM 查看综合评估并提交定级定薪（P6, 32000，带宽内）
        summary = self.iv.hm_get_candidate_evaluation_summary(operator_id="QL0102", application_id=app_id)
        self.assertEqual(len(summary["feedbacks"]), 4)
        self.assertTrue(summary["rounds_complete"])
        prop = self.iv.hm_submit_level_and_comp_proposal(
            operator_id="QL0102",
            application_id=app_id,
            proposed_level="P6",
            proposed_monthly_salary_cny=32000.0,
            justification="四轮全强推，建议 P6 中位薪资",
        )
        self.assertEqual(prop["application"]["stage"], "OFFER_DRAFT")

        # 7. HR 创建 Offer 草案并提交审批（P6 32000 <= P75 -> 2 级审批）
        draft = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="CREATE",
            application_id=app_id,
            level="P6",
            monthly_salary_cny=32000.0,
            salary_months=15,
            planned_start_date="2026-12-21",
        )
        offer_id = draft["offer"]["offer_id"]
        sub_apr = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="SUBMIT_APPROVAL",
            application_id=app_id,
            offer_id=offer_id,
        )
        approval_id = sub_apr["approval"]["approval_id"]
        detail = self.req.apr_get_approval_detail(operator_id="QL0101", approval_id=approval_id)
        for node in detail["nodes"]:
            self.req.apr_approve(
                operator_id=node["assignee_id"],
                approval_id=approval_id,
                comment="同意发薪方案",
            )

        # 8. 发出 Offer（预占 1 HC）并模拟候选人接受
        ext = self.offer.rec_issue_offer_and_handoff(
            operator_id="QL0604",
            action="EXTEND_OFFER",
            application_id=app_id,
            offer_id=offer_id,
        )
        self.assertEqual(ext["offer"]["status"], "EXTENDED")
        acc = self.sim.sim_candidate_offer_reply(offer_id=offer_id, reply="ACCEPT", note="期待加入", operator_id="QL0604")
        self.assertEqual(acc["offer"]["status"], "ACCEPTED")

        # 9. 未背调前直接创建入职交接单应被阻断
        self._assert_error(
            ErrorCode.BGC_NOT_CLEARED,
            self.offer.rec_issue_offer_and_handoff,
            operator_id="QL0604",
            action="INITIATE_ONBOARDING",
            application_id=app_id,
            mentor_employee_id="QL0106",
            planned_start_date="2026-12-21",
        )

        # 10. 发起背调并模拟绿灯回调
        bgc = self.offer.vop_initiate_background_check(
            operator_id="QL0606",
            application_id=app_id,
            vendor_name="全景背调",
            package_level="STANDARD",
        )
        self.sim.sim_bgc_callback(
            operator_id="QL0604",
            bgc_id=bgc["background_check"]["bgc_id"],
            result="GREEN",
            items_json={"identity": "PASS", "education": "PASS", "employment": "PASS"},
            risk_summary="全部核验通过",
        )

        # 11. 发起入职交接、核验材料、体检通过、正式报到入职
        handoff = self.offer.rec_issue_offer_and_handoff(
            operator_id="QL0604",
            action="INITIATE_ONBOARDING",
            application_id=app_id,
            mentor_employee_id="QL0106",
            planned_start_date="2026-12-21",
        )
        handoff_id = handoff["onboarding_handoff"]["handoff_id"]
        self.offer.rec_issue_offer_and_handoff(
            operator_id="QL0604",
            action="UPDATE_ONBOARDING",
            application_id=app_id,
            documents_verified=True,
        )
        self.sim.sim_onboarding_and_state_control(
            operator_id="QL0604",
            action="SUBMIT_MEDICAL",
            handoff_id=handoff_id,
            medical_passed=True,
        )
        onb = self.sim.sim_onboarding_and_state_control(
            operator_id="QL0604",
            action="REPORT_ONBOARDED",
            handoff_id=handoff_id,
        )
        self.assertEqual(onb["onboarding_handoff"]["status"], "ONBOARDED")
        self.assertGreaterEqual(onb["requisition_hc"]["hc_filled"], 1)

    # ------------------------------------------------------------------
    # E2E-02: 冻结部门阻断、超编审批与审批转签
    # ------------------------------------------------------------------
    def test_e2e_02_hc_freeze_over_budget_and_delegation(self) -> None:
        # 1. 冻结部门 DEPT_PM_CORE 创建需求被拒
        self._assert_error(
            ErrorCode.DEPARTMENT_HC_FROZEN,
            self.req.hm_create_or_update_requisition,
            operator_id="QL0302",
            action="CREATE",
            department_id="DEPT_PM_CORE",
            job_title="产品经理",
            job_family="PM",
            level="P6",
            hc_total=1,
        )

        # 2. P8 需求审批单 APR-2026-0001 转签后完成审批，REQ-2026-008 变为 OPEN
        detail = self.req.apr_get_approval_detail(operator_id="QL0101", approval_id="APR-2026-0001")
        nodes = detail["nodes"]
        self.assertGreaterEqual(len(nodes), 2)
        first_approver = nodes[0]["assignee_id"]

        # 测试转签给另一位具备审批资格的同事（如 QL0201 硬件 VP）
        self.req.apr_delegate_approval(
            operator_id=first_approver,
            approval_id="APR-2026-0001",
            delegate_to_employee_id="QL0201",
            reason="出差期间委托代审",
        )
        # 原审批人已无权审批
        self._assert_error(
            ErrorCode.APPROVAL_NOT_ASSIGNEE,
            self.req.apr_approve,
            operator_id=first_approver,
            approval_id="APR-2026-0001",
            comment="尝试越权审批",
        )
        # 转签受托人依次批准剩余步骤
        self.req.apr_approve(operator_id="QL0201", approval_id="APR-2026-0001", comment="代审通过")
        detail2 = self.req.apr_get_approval_detail(operator_id="QL0601", approval_id="APR-2026-0001")
        for n in detail2["nodes"]:
            if n["decision"] == "PENDING":
                self.req.apr_approve(operator_id=n["assignee_id"], approval_id="APR-2026-0001", comment="通过")

        reqs = self.req.rec_list_requisitions(operator_id="QL0604", status="OPEN")
        req_ids = [r["req_id"] for r in reqs["items"]]
        self.assertIn("REQ-2026-008", req_ids)

    # ------------------------------------------------------------------
    # E2E-03: 黑名单、重复投递、冷却期与人才库激活
    # ------------------------------------------------------------------
    def test_e2e_03_blacklist_cooldown_and_talent_pool(self) -> None:
        with self.db.read_connection() as conn:
            bl = conn.execute("SELECT name, phone, email FROM candidates WHERE candidate_id = 'CAND-2026-033'").fetchone()
            cd_active = conn.execute("SELECT name, phone, email FROM candidates WHERE candidate_id = 'CAND-2026-035'").fetchone()
            cd_short = conn.execute("SELECT name, phone, email FROM candidates WHERE candidate_id = 'CAND-2026-036'").fetchone()

        # 1. 黑名单候选人 CAND-2026-033 投递被拒
        self._assert_error(
            ErrorCode.CANDIDATE_BLACKLISTED,
            self.cand.rec_submit_application,
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={"name": bl["name"], "phone": bl["phone"], "email": bl["email"]},
        )

        # 2. 冷却期未满 CAND-2026-035 (90 天) 与 CAND-2026-036 (30 天，截止 2026-12-22) 投递被拒
        self._assert_error(
            ErrorCode.COOLDOWN_ACTIVE,
            self.cand.rec_submit_application,
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={"name": cd_active["name"], "phone": cd_active["phone"], "email": cd_active["email"]},
        )
        self._assert_error(
            ErrorCode.COOLDOWN_ACTIVE,
            self.cand.rec_submit_application,
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={"name": cd_short["name"], "phone": cd_short["phone"], "email": cd_short["email"]},
        )

        # 3. 推进虚拟时钟 30 天（越过 2026-12-22）后，CAND-2026-036 冷却期满可重新投递
        self.sim.sim_advance_time(delta_days=30.0, operator_id="QL0604")
        ok_sub = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={"name": cd_short["name"], "phone": cd_short["phone"], "email": cd_short["email"]},
        )
        self.assertTrue(ok_sub["ok"])

        # 4. 重复投递同一岗位被拒
        self._assert_error(
            ErrorCode.DUPLICATE_APPLICATION,
            self.cand.rec_submit_application,
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={"name": cd_short["name"], "phone": cd_short["phone"], "email": cd_short["email"]},
        )

        # 5. 人才库检索与激活
        pool = self.cand.rec_manage_talent_pool(operator_id="QL0604", action="SEARCH")
        self.assertGreaterEqual(len(pool["items"]), 1)
        reactivated = False
        for entry in pool["items"]:
            try:
                res = self.cand.rec_manage_talent_pool(
                    operator_id="QL0604",
                    action="REACTIVATE",
                    candidate_id=entry["candidate_id"],
                    target_req_id="REQ-2026-005",
                )
                self.assertTrue(res["ok"])
                reactivated = True
                break
            except RecruitmentError:
                continue
        self.assertTrue(reactivated, "应至少有一个人才库候选人可成功激活")

    # ------------------------------------------------------------------
    # E2E-04: 排期冲突、利益冲突回避与面试爽约
    # ------------------------------------------------------------------
    def test_e2e_04_schedule_conflict_coi_and_no_show(self) -> None:
        # 1. 利益冲突：APP-2026-014 内推人为 QL0108，指派 QL0108 面试应被阻断
        self._assert_error(
            ErrorCode.INTERVIEWER_CONFLICT_OF_INTEREST,
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-014",
            round_type="TECH_1",
            interviewer_ids=["QL0108"],
            start_at="2026-11-26T10:00:00+08:00",
            end_at="2026-11-26T11:00:00+08:00",
        )

        # 2. 利益冲突：APP-2026-015 候选人在星河云计算，QL0106 前司为星河云计算，应被阻断
        self._assert_error(
            ErrorCode.INTERVIEWER_CONFLICT_OF_INTEREST,
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-015",
            round_type="TECH_1",
            interviewer_ids=["QL0106"],
            start_at="2026-11-26T10:00:00+08:00",
            end_at="2026-11-26T11:00:00+08:00",
        )

        # 3. 资源冲突：IV-2026-002 占用 RM-SH-01 与 QL0108 (2026-11-25T10:00~11:00)
        self._assert_error(
            ErrorCode.SCHEDULE_CONFLICT,
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-015",
            round_type="TECH_1",
            interviewer_ids=["QL0107"],
            start_at="2026-11-25T10:00:00+08:00",
            end_at="2026-11-25T11:00:00+08:00",
            mode="ONSITE",
            room_id="RM-SH-01",
        )

        # 4. 上报爽约释放资源后，同会议室可重新预约
        ns = self.iv.iv_report_candidate_no_show(
            operator_id="QL0108",
            interview_id="IV-2026-002",
            note="候选人未到场且失联",
        )
        self.assertEqual(ns["status"], "CANDIDATE_NO_SHOW")
        rebooked = self.iv.rec_schedule_interview(
            operator_id="QL0604",
            action="SCHEDULE",
            application_id="APP-2026-015",
            round_type="TECH_1",
            interviewer_ids=["QL0107"],
            start_at="2026-11-25T10:00:00+08:00",
            end_at="2026-11-25T11:00:00+08:00",
            mode="ONSITE",
            room_id="RM-SH-01",
        )
        self.assertTrue(rebooked["ok"])

    # ------------------------------------------------------------------
    # E2E-05: 薪资带宽 2/3/4 级审批与谈薪 COUNTER_OFFER 修订重审
    # ------------------------------------------------------------------
    def test_e2e_05_salary_band_tiers_and_counter_offer(self) -> None:
        # 验证基线 3 张待批 Offer 分别对应 2 / 3 / 4 级审批链
        d1 = self.req.apr_get_approval_detail(operator_id="QL0101", approval_id="APR-2026-0002")
        d2 = self.req.apr_get_approval_detail(operator_id="QL0101", approval_id="APR-2026-0003")
        d3 = self.req.apr_get_approval_detail(operator_id="QL0101", approval_id="APR-2026-0004")
        self.assertEqual(len(d1["nodes"]), 2)
        self.assertEqual(len(d2["nodes"]), 3)
        self.assertEqual(len(d3["nodes"]), 4)

        # 走完 APR-2026-0002 (OFR-2026-001) -> 发出 Offer -> 候选人 COUNTER_OFFER -> 修订重审
        for node in d1["nodes"]:
            self.req.apr_approve(operator_id=node["assignee_id"], approval_id="APR-2026-0002", comment="同意")

        with self.db.read_connection() as conn:
            app_id = conn.execute("SELECT application_id FROM offers WHERE offer_id = 'OFR-2026-001'").fetchone()["application_id"]

        self.offer.rec_issue_offer_and_handoff(
            operator_id="QL0604",
            action="EXTEND_OFFER",
            application_id=app_id,
            offer_id="OFR-2026-001",
        )
        counter = self.sim.sim_candidate_offer_reply(
            operator_id="QL0604",
            offer_id="OFR-2026-001",
            reply="COUNTER_OFFER",
            counter_salary_cny=58000.0,
            note="手头有竞品 Offer，希望涨薪",
        )
        self.assertEqual(counter["offer"]["status"], "NEGOTIATING")

        # 修订（REVISE 上调 P7 薪资至 62000 超带宽上限 6.9%，自动生成新版本并触发 3 级审批链）
        rev = self.offer.rec_manage_offer_draft(
            operator_id="QL0604",
            action="REVISE",
            application_id=app_id,
            offer_id="OFR-2026-001",
            monthly_salary_cny=62000.0,
        )
        self.assertEqual(rev["offer"]["version_no"], 2)
        self.assertEqual(rev["offer"]["band_status"], "ABOVE_BAND_15PCT")
        self.assertEqual(len(rev["approval"]["nodes"]), 3)

    # ------------------------------------------------------------------
    # E2E-06: 背调未授权、黄灯例外特批与红灯阻断
    # ------------------------------------------------------------------
    def test_e2e_06_bgc_consent_yellow_waiver_and_red_block(self) -> None:
        # 1. 未签署背调授权 APP-2026-024 发起背调被阻断
        self._assert_error(
            ErrorCode.BGC_CONSENT_MISSING,
            self.offer.vop_initiate_background_check,
            operator_id="QL0606",
            application_id="APP-2026-024",
        )

        # 2. 黄灯背调 BGC-2026-003 (APP-2026-027) 直接入职被拒 -> 发起黄灯特批 -> HRD 批准 -> 允许入职
        self._assert_error(
            ErrorCode.BGC_NOT_CLEARED,
            self.offer.rec_issue_offer_and_handoff,
            operator_id="QL0604",
            action="INITIATE_ONBOARDING",
            application_id="APP-2026-027",
            mentor_employee_id="QL0106",
            planned_start_date="2026-12-20",
        )
        waiver = self.offer.vop_handle_bgc_exception(
            operator_id="QL0606",
            action="REQUEST_YELLOW_WAIVER",
            bgc_id="BGC-2026-003",
            justification="候选人已提供前司社保记录证明日期偏差仅 1 个月",
        )
        waiver_apr_id = waiver["approval"]["approval_id"]
        waiver_detail = self.req.apr_get_approval_detail(operator_id="QL0601", approval_id=waiver_apr_id)
        for node in waiver_detail["nodes"]:
            self.req.apr_approve(
                operator_id=node["assignee_id"],
                approval_id=waiver_apr_id,
                comment="风险可控，批准特批放行",
            )
        handoff = self.offer.rec_issue_offer_and_handoff(
            operator_id="QL0604",
            action="INITIATE_ONBOARDING",
            application_id="APP-2026-027",
            mentor_employee_id="QL0106",
            planned_start_date="2026-12-20",
        )
        self.assertTrue(handoff["ok"])

        # 3. 红灯背调 BGC-2026-004 (APP-2026-028) 阻断入职
        self._assert_error(
            ErrorCode.BGC_RED_BLOCKED,
            self.offer.rec_issue_offer_and_handoff,
            operator_id="QL0604",
            action="INITIATE_ONBOARDING",
            application_id="APP-2026-028",
            mentor_employee_id="QL0106",
            planned_start_date="2026-12-20",
        )

    # ------------------------------------------------------------------
    # E2E-07: 猎头供应商状态校验与归属期冲突仲裁
    # ------------------------------------------------------------------
    def test_e2e_07_agency_suspended_and_ownership_conflict(self) -> None:
        # 1. 停用猎头 AGY-004 推荐候选人被拒
        self._assert_error(
            ErrorCode.AGENCY_SUSPENDED,
            self.cand.vop_submit_agency_candidate,
            operator_id="QL0606",
            agency_id="AGY-004",
            req_id="REQ-2026-001",
            candidate_payload={"name": "新猎头候选人", "phone": "13899001122", "email": "newagy@example.com"},
        )

        # 2. CAND-2026-043 处于 DIRECT 归属期，猎头 AGY-001 重复推荐应触发归属冲突
        with self.db.read_connection() as conn:
            c43 = conn.execute("SELECT name, phone, email FROM candidates WHERE candidate_id = 'CAND-2026-043'").fetchone()
            c44 = conn.execute("SELECT name, phone, email FROM candidates WHERE candidate_id = 'CAND-2026-044'").fetchone()

        self._assert_error(
            ErrorCode.AGENCY_OWNERSHIP_CONFLICT,
            self.cand.vop_submit_agency_candidate,
            operator_id="QL0606",
            agency_id="AGY-001",
            req_id="REQ-2026-001",
            candidate_payload={"name": c43["name"], "phone": c43["phone"], "email": c43["email"]},
        )

        # 3. CAND-2026-044 处于 AGY-001 归属期，AGY-002 重复推荐应触发归属冲突
        self._assert_error(
            ErrorCode.AGENCY_OWNERSHIP_CONFLICT,
            self.cand.vop_submit_agency_candidate,
            operator_id="QL0606",
            agency_id="AGY-002",
            req_id="REQ-2026-001",
            candidate_payload={"name": c44["name"], "phone": c44["phone"], "email": c44["email"]},
        )

    # ------------------------------------------------------------------
    # E2E-08: 猎头保证期结算（时间推进达标）与试用期离职作废
    # ------------------------------------------------------------------
    def test_e2e_08_agency_settlement_guarantee_and_probation_exit_void(self) -> None:
        # 1. STL-2026-001 保证期截止 2026-11-29，当前 2026-11-24 申请付款被拒
        self._assert_error(
            ErrorCode.GUARANTEE_PERIOD_NOT_MET,
            self.vc.vop_manage_agency_settlement,
            operator_id="QL0606",
            action="CONFIRM_PAYMENT",
            settlement_id="STL-2026-001",
        )

        # 2. 推进虚拟时钟 6 天（到 2026-11-30），STL-2026-001 自动转为 ELIGIBLE
        adv = self.sim.sim_advance_time(delta_days=6.0, operator_id="QL0604")
        self.assertIn("STL-2026-001", adv["jobs_triggered"]["eligible_settlements"])

        # 3. 确认结算付款 -> 状态转为 PAID
        pay = self.vc.vop_manage_agency_settlement(
            operator_id="QL0606",
            action="CONFIRM_PAYMENT",
            settlement_id="STL-2026-001",
            note="满 90 天保证期，确认付款",
        )
        self.assertEqual(pay["settlement"]["status"], "PAID")

        # 4. 模拟 ONB-2026-006 试用期离职 -> 关联猎头结算单 STL-2026-004 自动 VOIDED
        ex = self.sim.sim_onboarding_and_state_control(
            operator_id="QL0604",
            action="PROBATION_EXIT",
            handoff_id="ONB-2026-006",
            exit_date="2026-12-01",
        )
        affected_ids = [s["settlement_id"] for s in ex["affected_settlements"]]
        self.assertIn("STL-2026-004", affected_ids)

    # ------------------------------------------------------------------
    # E2E-09: 内推奖金政策拦截与试用期达标发放
    # ------------------------------------------------------------------
    def test_e2e_09_referral_bonus_policy_and_payout(self) -> None:
        # 1. REF-2026-002 (HR/高管禁领) 申请发放被政策拦截
        self._assert_error(
            ErrorCode.REFERRAL_INELIGIBLE_POLICY,
            self.vc.vop_manage_referral_bonus,
            operator_id="QL0606",
            action="APPROVE_PAYOUT",
            bonus_id="REF-2026-002",
        )

        # 2. REF-2026-001 (eligible_date=2026-11-26) 推进 3 天后达标 -> 发放成功
        adv = self.sim.sim_advance_time(delta_days=3.0, operator_id="QL0604")
        self.assertIn("REF-2026-001", adv["jobs_triggered"]["eligible_referrals"])
        paid = self.vc.vop_manage_referral_bonus(
            operator_id="QL0606",
            action="APPROVE_PAYOUT",
            bonus_id="REF-2026-001",
        )
        self.assertEqual(paid["referral_bonus"]["status"], "APPROVED")

    # ------------------------------------------------------------------
    # E2E-10: 校招批量场次、群面结果、批量标准 Offer 与候补递补
    # ------------------------------------------------------------------
    def test_e2e_10_campus_batch_workflow_and_waitlist(self) -> None:
        # 1. 批量分配 APP-2026-054, APP-2026-055 至 CMP-2026-001
        assign = self.vc.cmp_batch_assign_participants(
            operator_id="QL0607",
            event_id="CMP-2026-001",
            application_ids=["APP-2026-054", "APP-2026-055"],
            batch_group="GROUP-B",
        )
        self.assertEqual(assign["count"], 2)

        # 2. 批量录入群面结果
        rec = self.vc.cmp_record_group_results(
            operator_id="QL0607",
            event_id="CMP-2026-001",
            results=[
                {"application_id": "APP-2026-054", "evaluation_result": "PASS", "score": 90.0},
                {"application_id": "APP-2026-055", "evaluation_result": "WAITLIST", "score": 78.0},
            ],
        )
        self.assertEqual(rec["recorded_count"], 2)
        self.assertEqual(rec["summary"], {"PASS": 1, "WAITLIST": 1, "FAIL": 0})

        # 3. 批量发放校招标准 Offer（APP-2026-051, APP-2026-052, APP-2026-054）
        batch_ofr = self.vc.cmp_batch_issue_standard_offers(
            operator_id="QL0607",
            req_id="REQ-2026-013",
            application_ids=["APP-2026-051", "APP-2026-052", "APP-2026-054"],
            planned_start_date="2027-07-01",
        )
        self.assertEqual(batch_ofr["issued_count"], 3)

        # 4. 候补池递补转正 1 人
        conv = self.vc.cmp_convert_waitlist(
            operator_id="QL0607",
            req_id="REQ-2026-013",
            count=1,
        )
        self.assertEqual(conv["count"], 1)

        # 5. 查看校招看板
        dash = self.vc.cmp_get_event_dashboard(operator_id="QL0607", event_id="CMP-2026-001")
        self.assertGreaterEqual(dash["metrics"]["passed"], 3)

    # ------------------------------------------------------------------
    # E2E-11: 虚拟时钟推进触发 Offer 过期释放 HC + 禁止倒流 + 全套报表
    # ------------------------------------------------------------------
    def test_e2e_11_clock_expiry_hc_release_and_analytics(self) -> None:
        # 1. 禁止虚拟时钟倒流
        self._assert_error(
            ErrorCode.CLOCK_REWIND_FORBIDDEN,
            self.sim.sim_advance_time,
            target_iso="2026-11-23T09:00:00+08:00",
            operator_id="QL0604",
        )

        # 2. REQ-2026-006 基线 hc_reserved=1 (OFR-2026-005 expires 2026-11-25T09:00:00+08:00)
        with self.db.read_connection() as conn:
            before_hc = conn.execute("SELECT hc_reserved FROM requisitions WHERE req_id = 'REQ-2026-006'").fetchone()["hc_reserved"]
        self.assertEqual(before_hc, 1)

        # 推进 25 小时 -> OFR-2026-005 自动 EXPIRED 且 hc_reserved 归零
        adv = self.sim.sim_advance_time(delta_hours=25.0, operator_id="QL0604")
        expired_ids = [o["offer_id"] for o in adv["jobs_triggered"]["expired_offers"]]
        self.assertIn("OFR-2026-005", expired_ids)
        with self.db.read_connection() as conn:
            after_hc = conn.execute("SELECT hc_reserved FROM requisitions WHERE req_id = 'REQ-2026-006'").fetchone()["hc_reserved"]
        self.assertEqual(after_hc, 0)

        # 3. 验证全部 4 个分析报表可正常聚合输出
        funnel = self.ana.ana_get_hiring_funnel(operator_id="QL0608")
        self.assertGreater(funnel["total_applications"], 0)
        hc_ttf = self.ana.ana_get_hc_and_ttf_metrics(operator_id="QL0608")
        self.assertGreater(hc_ttf["summary"]["hc_total"], 0)
        roi = self.ana.ana_get_channel_roi_report(operator_id="QL0608")
        self.assertGreater(len(roi["channels"]), 0)
        sla = self.ana.ana_get_interviewer_sla_report(operator_id="QL0608")
        self.assertIn("interviewers", sla)


if __name__ == "__main__":
    unittest.main()
