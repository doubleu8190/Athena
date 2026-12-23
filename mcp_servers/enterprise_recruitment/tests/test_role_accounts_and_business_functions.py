"""角色账号创建、CLI 持久化以及通过真实 stdio MCP 调用覆盖全部业务工具。"""

from __future__ import annotations

import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from contextlib import ExitStack, closing
from pathlib import Path
from typing import Any

from mcp_servers.enterprise_recruitment.accounts import (
    ROLE_ACCOUNTS,
    list_role_accounts,
    provision_role_accounts,
)
from mcp_servers.enterprise_recruitment.db import RecruitmentDB

REPO_ROOT = Path(__file__).resolve().parents[3]
SERVER_MODULE = "mcp_servers.enterprise_recruitment.mcp_server"

EXPECTED_TOOLS_BY_PROFILE = {
    "recruiter": (
        "rec_list_requisitions",
        "rec_submit_application",
        "rec_list_applications",
        "rec_get_application_detail",
        "rec_advance_or_reject_application",
        "rec_manage_talent_pool",
        "rec_schedule_interview",
        "rec_manage_offer_draft",
        "rec_issue_offer_and_handoff",
    ),
    "hiring_manager": (
        "hm_get_department_hc_overview",
        "hm_create_or_update_requisition",
        "hm_list_department_candidates",
        "hm_submit_resume_screening",
        "hm_configure_interviewer_pool",
        "hm_get_candidate_evaluation_summary",
        "hm_submit_level_and_comp_proposal",
    ),
    "interviewer": (
        "iv_list_my_interviews",
        "iv_get_interview_brief",
        "iv_manage_availability_slots",
        "iv_submit_feedback",
        "iv_report_candidate_no_show",
    ),
    "approver": (
        "apr_list_my_approvals",
        "apr_get_approval_detail",
        "apr_approve",
        "apr_reject",
        "apr_delegate_approval",
        "apr_get_budget_and_band_reference",
    ),
    "vendor_ops": (
        "vop_assign_assessment",
        "vop_get_assessment_result",
        "vop_initiate_background_check",
        "vop_handle_bgc_exception",
        "vop_list_agencies",
        "vop_submit_agency_candidate",
        "vop_manage_agency_settlement",
        "vop_manage_referral_bonus",
    ),
    "campus_ops": (
        "cmp_manage_event",
        "cmp_batch_assign_participants",
        "cmp_record_group_results",
        "cmp_batch_issue_standard_offers",
        "cmp_get_event_dashboard",
        "cmp_convert_waitlist",
    ),
    "analytics": (
        "ana_list_org_and_requisitions",
        "ana_get_bottleneck_and_loss_reasons",
        "ana_get_hiring_funnel",
        "ana_get_hc_and_ttf_metrics",
        "ana_get_channel_roi_report",
        "ana_get_interviewer_sla_report",
        "ana_query_audit_logs",
    ),
    "sim_admin": (
        "sim_get_clock",
        "sim_advance_time",
        "sim_candidate_interview_reply",
        "sim_assessment_callback",
        "sim_bgc_callback",
        "sim_candidate_offer_reply",
        "sim_onboarding_and_state_control",
    ),
}


class MCPProfileClient:
    """绑定固定操作人的常驻 stdio JSON-RPC 客户端，记录本次实际调用的工具。"""

    def __init__(
        self,
        profile: str,
        db_path: Path,
        *,
        operator_id: str | None,
        coverage: set[str],
    ) -> None:
        command = [
            sys.executable,
            "-m",
            SERVER_MODULE,
            "--profile",
            profile,
            "--state-file",
            str(db_path),
        ]
        if operator_id is not None:
            command.extend(["--bound-operator", operator_id])
        self._profile = profile
        self._operator_id = operator_id
        self._coverage = coverage
        self._next_id = 0
        self._proc = subprocess.Popen(
            command,
            cwd=str(REPO_ROOT),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        self._rpc("initialize", {"protocolVersion": "2025-03-26"})

    def _rpc(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        self._next_id += 1
        request_id = self._next_id
        request = {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}
        assert self._proc.stdin is not None
        assert self._proc.stdout is not None
        self._proc.stdin.write(json.dumps(request, ensure_ascii=False) + "\n")
        self._proc.stdin.flush()
        line = self._proc.stdout.readline()
        if not line:
            stderr = self._proc.stderr.read() if self._proc.stderr is not None else ""
            raise AssertionError(f"{self._profile} 进程提前退出：{stderr}")
        response = json.loads(line)
        if response.get("id") != request_id:
            raise AssertionError(f"响应 id 不匹配：{response}")
        if "error" in response:
            raise AssertionError(f"JSON-RPC 错误：{response['error']}")
        return response["result"]

    def list_tools(self) -> list[str]:
        return [tool["name"] for tool in self._rpc("tools/list", {})["tools"]]

    def call(
        self,
        name: str,
        *,
        expect_error: str | None = None,
        **arguments: Any,
    ) -> dict[str, Any]:
        if self._operator_id is not None:
            arguments["operator_id"] = self._operator_id
        elif name.startswith("sim_"):
            arguments.setdefault("operator_id", "QL0604")
        result = self._rpc("tools/call", {"name": name, "arguments": arguments})
        payload = json.loads(result["content"][0]["text"])
        is_error = bool(result.get("isError"))
        if expect_error is not None:
            if not is_error or payload.get("error_code") != expect_error:
                raise AssertionError(
                    f"{name} 预期错误 {expect_error}，实际 isError={is_error} payload={payload}"
                )
            self._coverage.add(name)
            return payload
        if is_error:
            raise AssertionError(f"{name} 调用失败：{payload}")
        self._coverage.add(name)
        return payload

    def close(self) -> None:
        if self._proc.poll() is None:
            assert self._proc.stdin is not None
            self._proc.stdin.close()
            try:
                self._proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self._proc.kill()
                self._proc.wait(timeout=5)
        if self._proc.stderr is not None:
            self._proc.stderr.close()
        if self._proc.stdout is not None:
            self._proc.stdout.close()

    def __enter__(self) -> MCPProfileClient:
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()


class RoleAccountProvisionTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "role_accounts.db"
        self.db = RecruitmentDB(self.db_path)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_one_account_per_baseline_role_and_idempotent_provision(self) -> None:
        self.db.reset_to_baseline()
        with self.db.read_connection() as conn:
            baseline_rows = conn.execute("SELECT employee_id, roles_json FROM employees").fetchall()
        baseline_roles = {
            role for row in baseline_rows for role in json.loads(row["roles_json"])
        }
        self.assertEqual(len(baseline_rows), 42)
        self.assertEqual(len(baseline_roles), 14)
        self.assertEqual({account.role for account in ROLE_ACCOUNTS}, baseline_roles)
        self.assertEqual(len({account.employee_id for account in ROLE_ACCOUNTS}), 14)
        self.assertEqual(len({account.email for account in ROLE_ACCOUNTS}), 14)
        self.assertEqual(len({account.role for account in ROLE_ACCOUNTS}), 14)

        first = provision_role_accounts(self.db)
        self.assertEqual(first["created_count"], 14)
        self.assertEqual(first["existing_count"], 0)
        self.assertEqual(first["account_count"], 14)

        second = provision_role_accounts(self.db)
        self.assertEqual(second["created_count"], 0)
        self.assertEqual(second["existing_count"], 14)
        listed = list_role_accounts(self.db)
        self.assertEqual(listed["account_count"], 14)
        with self.db.read_connection() as conn:
            employee_count = conn.execute("SELECT COUNT(*) FROM employees").fetchone()[0]
            audit_count = conn.execute(
                "SELECT COUNT(*) FROM audit_logs WHERE tool_name = 'provision_role_accounts'"
            ).fetchone()[0]
        self.assertEqual(employee_count, 56)
        self.assertEqual(audit_count, 28)
        for account in listed["accounts"]:
            self.assertEqual(account["employment_status"], "ACTIVE")
            self.assertEqual(len(account["roles"]), 1)
            self.assertTrue(account["employee_id"].startswith("U9"))

    def test_cli_reset_provision_and_second_run(self) -> None:
        first = subprocess.run(
            [
                sys.executable,
                "-m",
                SERVER_MODULE,
                "--state-file",
                str(self.db_path),
                "--reset-state",
                "--provision-role-accounts",
            ],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
        self.assertEqual(first.returncode, 0, first.stderr)
        payload = json.loads(first.stdout)
        self.assertEqual(payload["reset"]["status"], "reset")
        self.assertEqual(payload["role_accounts"]["created_count"], 14)
        with closing(sqlite3.connect(self.db_path)) as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM employees").fetchone()[0], 56)
            self.assertEqual(
                conn.execute(
                    "SELECT COUNT(*) FROM employees WHERE employee_id LIKE 'U9%' "
                    "AND employment_status = 'ACTIVE'"
                ).fetchone()[0],
                14,
            )
        second = subprocess.run(
            [
                sys.executable,
                "-m",
                SERVER_MODULE,
                "--state-file",
                str(self.db_path),
                "--provision-role-accounts",
            ],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
        self.assertEqual(second.returncode, 0, second.stderr)
        second_payload = json.loads(second.stdout)
        self.assertEqual(second_payload["role_accounts"]["created_count"], 0)
        self.assertEqual(second_payload["role_accounts"]["existing_count"], 14)


class RoleAccountBusinessFunctionTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db_path = Path(self._tmpdir.name) / "role_business.db"
        self.db = RecruitmentDB(self.db_path)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def _fresh_state(self) -> None:
        self.db.reset_to_baseline()
        provisioned = provision_role_accounts(self.db)
        self.assertEqual(provisioned["account_count"], 14)

    @staticmethod
    def _new_client(
        stack: ExitStack,
        profile: str,
        db_path: Path,
        operator_id: str | None,
        coverage: set[str],
    ) -> MCPProfileClient:
        return stack.enter_context(
            MCPProfileClient(profile, db_path, operator_id=operator_id, coverage=coverage)
        )

    def _approval_client(
        self,
        stack: ExitStack,
        operator_id: str,
        coverage: set[str],
    ) -> MCPProfileClient:
        return self._new_client(stack, "approver", self.db_path, operator_id, coverage)

    def _exercise_unprivileged_accounts(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            executive = self._new_client(stack, "recruiter", self.db_path, "U9013", coverage)
            employee = self._new_client(stack, "recruiter", self.db_path, "U9014", coverage)
            lead = self._new_client(stack, "recruiter", self.db_path, "U9002", coverage)
            executive.call(
                "rec_list_requisitions", expect_error="PERMISSION_DENIED", limit=5
            )
            employee.call(
                "rec_get_application_detail",
                expect_error="PERMISSION_DENIED",
                application_id="APP-2026-001",
            )
            lead_ok = lead.call("rec_list_requisitions", status="DRAFT", limit=5)
            self.assertTrue(lead_ok["ok"])
            self.assertGreaterEqual(lead_ok["total"], 1)

    def _exercise_hiring_manager(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            manager = self._new_client(stack, "hiring_manager", self.db_path, "U9004", coverage)
            before = manager.call(
                "hm_get_department_hc_overview",
                department_id="DEPT_RD_PLAT",
                fiscal_quarter="2026-Q4",
            )
            self.assertEqual(before["items"][0]["allocated_hc"], 15)
            created = manager.call(
                "hm_create_or_update_requisition",
                action="CREATE",
                department_id="DEPT_RD_PLAT",
                job_title="角色账号测试后端工程师",
                job_family="TECH",
                level="P6",
                hc_type="PLANNED",
                hc_total=1,
                city="上海",
                recruitment_type="SOCIAL",
                priority="P2_NORMAL",
                assessment_required=False,
            )
            req_id = created["requisition"]["req_id"]
            self.assertEqual(created["requisition"]["status"], "OPEN")
            self.assertIsNone(created["approval"])
            after = manager.call(
                "hm_get_department_hc_overview",
                department_id="DEPT_RD_PLAT",
                fiscal_quarter="2026-Q4",
            )
            self.assertEqual(after["items"][0]["allocated_hc"], 16)
            updated = manager.call(
                "hm_create_or_update_requisition",
                action="UPDATE",
                req_id=req_id,
                job_title="角色账号测试后端工程师（修订）",
                hc_total=1,
            )
            self.assertEqual(updated["requisition"]["job_title"], "角色账号测试后端工程师（修订）")
            frozen = manager.call(
                "hm_create_or_update_requisition", action="FREEZE", req_id=req_id
            )
            self.assertEqual(frozen["requisition"]["status"], "FROZEN")
            unfrozen = manager.call(
                "hm_create_or_update_requisition", action="UNFREEZE", req_id=req_id
            )
            self.assertEqual(unfrozen["requisition"]["status"], "OPEN")
            closed = manager.call(
                "hm_create_or_update_requisition", action="CLOSE", req_id=req_id
            )
            self.assertEqual(closed["requisition"]["status"], "CLOSED")

            pool = manager.call(
                "hm_configure_interviewer_pool",
                req_id="REQ-2026-001",
                interviewer_ids=["U9005", "QL0106"],
                required_interview_rounds=["TECH_1", "TECH_2", "HM_FINAL", "HR_FINAL"],
            )
            self.assertIn("U9005", pool["requisition"]["interviewer_pool"])

            candidates = manager.call(
                "hm_list_department_candidates",
                req_id="REQ-2026-013",
                stage="SCREENING",
                limit=20,
            )
            self.assertEqual(candidates["total"], 2)
            passed = manager.call(
                "hm_submit_resume_screening",
                application_id="APP-2026-001",
                decision="PASS",
                comment="简历匹配，安排笔试",
            )
            self.assertEqual(passed["application"]["stage"], "ASSESSMENT")
            rejected = manager.call(
                "hm_submit_resume_screening",
                application_id="APP-2026-054",
                decision="REJECT",
                comment="方向不匹配",
            )
            self.assertEqual(rejected["application"]["stage"], "REJECTED")
            transferred = manager.call(
                "hm_submit_resume_screening",
                application_id="APP-2026-055",
                decision="TRANSFER_SUGGEST",
                comment="建议转岗至其他团队",
            )
            self.assertEqual(transferred["application"]["stage"], "SCREENING")
            self.assertIn("HM建议转岗", transferred["application"]["screening_note"])

            summary = manager.call(
                "hm_get_candidate_evaluation_summary", application_id="APP-2026-023"
            )
            self.assertTrue(summary["rounds_complete"])
            self.assertEqual(len(summary["feedbacks"]), 3)
            self.assertIn("expected_salary_monthly_cny", summary["candidate"])
            proposal = manager.call(
                "hm_submit_level_and_comp_proposal",
                application_id="APP-2026-023",
                proposed_level="P6",
                proposed_monthly_salary_cny=34000.0,
                justification="三轮面试均建议录用",
            )
            application = proposal["application"]
            self.assertEqual(application["stage"], "OFFER_DRAFT")
            self.assertEqual(application["hm_proposed_level"], "P6")
            self.assertEqual(application["hm_proposed_salary_cny"], 34000.0)

    def _exercise_approver_workflows(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            vp = self._approval_client(stack, "U9006", coverage)
            approver = self._approval_client(stack, "U9007", coverage)
            hrd = self._approval_client(stack, "U9003", coverage)
            comp = self._approval_client(stack, "U9008", coverage)
            cfo = self._approval_client(stack, "U9009", coverage)
            original_vp = self._approval_client(stack, "QL0101", coverage)
            original_comp = self._approval_client(stack, "QL0602", coverage)
            original_hrd = self._approval_client(stack, "QL0601", coverage)
            original_cfo = self._approval_client(stack, "QL0002", coverage)

            reference = cfo.call(
                "apr_get_budget_and_band_reference",
                department_id="DEPT_RD_PLAT",
                job_family="TECH",
                level="P7",
            )
            self.assertEqual(len(reference["budgets"]), 1)
            self.assertEqual(len(reference["salary_bands"]), 2)

            initial = vp.call("apr_list_my_approvals", decision_filter="PENDING")
            self.assertEqual(initial["total"], 0)
            initial_detail = hrd.call(
                "apr_get_approval_detail", approval_id="APR-2026-0004"
            )
            self.assertEqual(len(initial_detail["nodes"]), 4)
            self.assertEqual(initial_detail["business_context"]["offer"]["offer_id"], "OFR-2026-003")

            original_vp.call(
                "apr_delegate_approval",
                approval_id="APR-2026-0004",
                delegate_to_employee_id="U9006",
                reason="委托角色账号代审",
            )
            delegated_pending = vp.call("apr_list_my_approvals", decision_filter="PENDING")
            self.assertEqual(delegated_pending["total"], 1)
            self.assertEqual(delegated_pending["items"][0]["approval_id"], "APR-2026-0004")
            delegated_detail = vp.call(
                "apr_get_approval_detail", approval_id="APR-2026-0004"
            )
            self.assertEqual(delegated_detail["nodes"][0]["assignee_id"], "U9006")
            step1 = vp.call(
                "apr_approve", approval_id="APR-2026-0004", comment="角色账号-部门 VP 通过"
            )
            self.assertEqual(step1["approval"]["current_step_no"], 2)
            self.assertIsNone(step1["outcome"])

            original_comp.call(
                "apr_delegate_approval",
                approval_id="APR-2026-0004",
                delegate_to_employee_id="U9008",
                reason="委托角色账号代审",
            )
            step2 = comp.call(
                "apr_approve", approval_id="APR-2026-0004", comment="角色账号-薪酬负责人通过"
            )
            self.assertEqual(step2["approval"]["current_step_no"], 3)

            original_hrd.call(
                "apr_delegate_approval",
                approval_id="APR-2026-0004",
                delegate_to_employee_id="U9003",
                reason="委托角色账号代审",
            )
            step3 = hrd.call(
                "apr_approve", approval_id="APR-2026-0004", comment="角色账号-HRD 通过"
            )
            self.assertEqual(step3["approval"]["current_step_no"], 4)

            original_cfo.call(
                "apr_delegate_approval",
                approval_id="APR-2026-0004",
                delegate_to_employee_id="U9009",
                reason="委托角色账号代审",
            )
            step4 = cfo.call(
                "apr_approve", approval_id="APR-2026-0004", comment="角色账号-CFO 终审通过"
            )
            self.assertEqual(step4["approval"]["status"], "APPROVED")
            self.assertEqual(step4["outcome"]["new_status"], "APPROVED")

            original_vp.call(
                "apr_delegate_approval",
                approval_id="APR-2026-0003",
                delegate_to_employee_id="U9007",
                reason="委托审批人角色账号复核",
            )
            rejected = approver.call(
                "apr_reject",
                approval_id="APR-2026-0003",
                reason="薪酬方案超出岗位预算，驳回重报",
            )
            self.assertEqual(rejected["approval"]["status"], "REJECTED")
            self.assertEqual(rejected["outcome"]["new_status"], "DRAFT")

    def _exercise_recruiter_and_interviewer(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            recruiter = self._new_client(stack, "recruiter", self.db_path, "U9001", coverage)
            interviewer = self._new_client(stack, "interviewer", self.db_path, "U9005", coverage)
            simulator = self._new_client(stack, "sim_admin", self.db_path, None, coverage)

            requisitions = recruiter.call(
                "rec_list_requisitions",
                department_id="DEPT_RD_PLAT",
                status="OPEN",
                recruitment_type="SOCIAL",
                limit=20,
            )
            self.assertEqual(
                {item["req_id"] for item in requisitions["items"]},
                {"REQ-2026-001", "REQ-2026-006"},
            )
            submitted = recruiter.call(
                "rec_submit_application",
                req_id="REQ-2026-002",
                candidate_payload={
                    "name": "角色测试候选人甲",
                    "phone": "13900009001",
                    "email": "role.candidate.a@example.com",
                    "years_experience": 5.0,
                    "education_degree": "本科",
                    "school": "同济大学",
                    "current_company": "蓝海科技",
                    "current_title": "后端工程师",
                    "skills": ["Java", "Spring Boot", "MySQL"],
                    "bgc_consent_signed": True,
                },
                source_channel="DIRECT",
                idempotency_key="role-account-submit-a",
            )
            new_app = submitted["application"]["application_id"]
            self.assertEqual(submitted["application"]["stage"], "APPLIED")
            self.assertEqual(submitted["ownership"]["owner_type"], "DIRECT")
            replay = recruiter.call(
                "rec_submit_application",
                req_id="REQ-2026-002",
                candidate_payload={
                    "name": "角色测试候选人甲",
                    "phone": "13900009001",
                    "email": "role.candidate.a@example.com",
                    "years_experience": 5.0,
                    "education_degree": "本科",
                    "school": "同济大学",
                    "current_company": "蓝海科技",
                    "current_title": "后端工程师",
                    "skills": ["Java", "Spring Boot", "MySQL"],
                    "bgc_consent_signed": True,
                },
                source_channel="DIRECT",
                idempotency_key="role-account-submit-a",
            )
            self.assertEqual(replay["application"]["application_id"], new_app)
            listed = recruiter.call(
                "rec_list_applications",
                req_id="REQ-2026-002",
                stage="APPLIED",
                source_channel="DIRECT",
                keyword="角色测试",
            )
            self.assertEqual(listed["total"], 1)
            self.assertEqual(listed["items"][0]["application_id"], new_app)
            progressed = recruiter.call(
                "rec_advance_or_reject_application",
                application_id=new_app,
                action="ADVANCE",
                reason="简历初筛通过",
            )
            self.assertEqual(progressed["application"]["stage"], "SCREENING")
            progressed = recruiter.call(
                "rec_advance_or_reject_application",
                application_id=new_app,
                action="ADVANCE",
                reason="安排业务面试",
            )
            self.assertEqual(progressed["application"]["stage"], "INTERVIEWING")
            rejected_app = recruiter.call(
                "rec_advance_or_reject_application",
                application_id=new_app,
                action="REJECT",
                reason="角色测试：淘汰转入人才库",
            )
            self.assertEqual(rejected_app["application"]["stage"], "REJECTED")
            self.assertIsNotNone(rejected_app["application"]["cooldown_until"])
            pooled = recruiter.call(
                "rec_advance_or_reject_application",
                application_id=new_app,
                action="TALENT_POOL",
                reason="保留高潜候选人",
                pool_category="SILVER_MEDALIST",
            )
            self.assertEqual(pooled["application"]["stage"], "TALENT_POOLED")
            self.assertTrue(pooled["pool_id"].startswith("POOL-"))

            detail = recruiter.call(
                "rec_get_application_detail", application_id="APP-2026-012"
            )
            self.assertEqual(detail["application"]["stage"], "INTERVIEWING")
            self.assertIn("phone", detail["candidate"])
            self.assertIn("current_salary_monthly_cny", detail["candidate"])
            self.assertEqual(len(detail["interviews"]), 1)

            pool_search = recruiter.call(
                "rec_manage_talent_pool", action="SEARCH", skills=["Java"]
            )
            self.assertGreaterEqual(pool_search["total"], 1)
            reactivated = recruiter.call(
                "rec_manage_talent_pool",
                action="REACTIVATE",
                candidate_id="CAND-2026-037",
                target_req_id="REQ-2026-005",
            )
            self.assertTrue(reactivated["cooldown_exempted"])
            self.assertEqual(reactivated["application"]["stage"], "INTERVIEWING")
            self.assertEqual(reactivated["application"]["source_channel"], "TALENT_POOL")

            slots_initial = interviewer.call(
                "iv_manage_availability_slots", action="LIST"
            )
            self.assertEqual(slots_initial["total"], 0)
            slot_a = interviewer.call(
                "iv_manage_availability_slots",
                action="ADD",
                start_at="2026-12-02T10:00:00+08:00",
                end_at="2026-12-02T11:00:00+08:00",
            )["slot"]
            slot_b = interviewer.call(
                "iv_manage_availability_slots",
                action="ADD",
                start_at="2026-12-02T14:00:00+08:00",
                end_at="2026-12-02T15:00:00+08:00",
            )["slot"]
            blocked = interviewer.call(
                "iv_manage_availability_slots", action="BLOCK", slot_id=slot_b["slot_id"]
            )
            self.assertEqual(blocked["slot"]["status"], "BLOCKED")
            slots = interviewer.call("iv_manage_availability_slots", action="LIST")
            self.assertEqual(slots["total"], 2)

            found = recruiter.call(
                "rec_schedule_interview",
                action="FIND_SLOTS",
                interviewer_ids=["U9005"],
                start_at="2026-12-02T00:00:00+08:00",
                end_at="2026-12-03T00:00:00+08:00",
            )
            self.assertEqual([slot["slot_id"] for slot in found["available_slots"]], [slot_a["slot_id"]])
            self.assertEqual(len(found["meeting_rooms"]), 8)

            cancelled = recruiter.call(
                "rec_schedule_interview", action="CANCEL", interview_id="IV-2026-002"
            )
            self.assertEqual(cancelled["status"], "CANCELLED")
            scheduled = recruiter.call(
                "rec_schedule_interview",
                action="SCHEDULE",
                application_id="APP-2026-003",
                round_type="TECH_1",
                interviewer_ids=["U9005"],
                start_at="2026-12-02T10:00:00+08:00",
                end_at="2026-12-02T11:00:00+08:00",
                mode="ONSITE",
                room_id="RM-SH-01",
            )
            interview_id = scheduled["interview"]["interview_id"]
            self.assertEqual(scheduled["interview"]["status"], "SCHEDULED")
            self.assertEqual(scheduled["interview"]["mode"], "ONSITE")
            confirmed = simulator.call(
                "sim_candidate_interview_reply", interview_id=interview_id, reply="CONFIRM"
            )
            self.assertEqual(confirmed["status"], "CANDIDATE_CONFIRMED")
            rescheduled = recruiter.call(
                "rec_schedule_interview",
                action="RESCHEDULE",
                interview_id=interview_id,
                start_at="2026-12-02T11:00:00+08:00",
                end_at="2026-12-02T12:00:00+08:00",
                mode="VIDEO",
            )
            self.assertEqual(rescheduled["interview"]["status"], "SCHEDULED")
            self.assertEqual(rescheduled["interview"]["mode"], "VIDEO")
            reschedule_requested = simulator.call(
                "sim_candidate_interview_reply",
                interview_id=interview_id,
                reply="REQUEST_RESCHEDULE",
                note="候选人提出改期",
            )
            self.assertEqual(reschedule_requested["status"], "RESCHEDULE_REQUESTED")

            my_interviews = interviewer.call("iv_list_my_interviews")
            self.assertEqual(my_interviews["total"], 1)
            self.assertFalse(my_interviews["items"][0]["my_feedback_submitted"])
            brief_before = interviewer.call(
                "iv_get_interview_brief", interview_id=interview_id
            )
            self.assertTrue(brief_before["blind_masked"])
            self.assertEqual(brief_before["peer_feedbacks"], [])
            self.assertNotIn("expected_salary_monthly_cny", brief_before["candidate"])
            self.assertIn("*", brief_before["candidate"]["phone"])
            feedback = interviewer.call(
                "iv_submit_feedback",
                interview_id=interview_id,
                recommendation="STRONG_HIRE",
                overall_score=4.6,
                dimension_scores={"coding": 4.7, "system_design": 4.5, "communication": 4.6},
                strengths="工程基础扎实，沟通清晰",
                concerns="无",
            )
            self.assertTrue(feedback["blind_unlocked"])
            brief_after = interviewer.call(
                "iv_get_interview_brief", interview_id=interview_id
            )
            self.assertFalse(brief_after["blind_masked"])
            self.assertEqual(len(brief_after["peer_feedbacks"]), 1)

            withdraw_scheduled = recruiter.call(
                "rec_schedule_interview",
                action="SCHEDULE",
                application_id="APP-2026-004",
                round_type="TECH_1",
                interviewer_ids=["U9005"],
                start_at="2026-12-03T10:00:00+08:00",
                end_at="2026-12-03T11:00:00+08:00",
                mode="VIDEO",
            )
            withdraw_interview_id = withdraw_scheduled["interview"]["interview_id"]
            withdrawn = simulator.call(
                "sim_candidate_interview_reply",
                interview_id=withdraw_interview_id,
                reply="WITHDRAW",
                note="候选人接受其他机会",
            )
            self.assertEqual(withdrawn["status"], "CANCELLED")
            no_show_scheduled = recruiter.call(
                "rec_schedule_interview",
                action="SCHEDULE",
                application_id="APP-2026-008",
                round_type="TECH_2",
                interviewer_ids=["U9005"],
                start_at="2026-12-04T10:00:00+08:00",
                end_at="2026-12-04T11:00:00+08:00",
                mode="VIDEO",
            )
            no_show = interviewer.call(
                "iv_report_candidate_no_show",
                interview_id=no_show_scheduled["interview"]["interview_id"],
                note="候选人在线等待未到场",
            )
            self.assertEqual(no_show["status"], "CANDIDATE_NO_SHOW")

            draft_one = recruiter.call(
                "rec_manage_offer_draft",
                action="CREATE",
                application_id="APP-2026-006",
                level="P6",
                monthly_salary_cny=28000.0,
                salary_months=15,
                sign_on_bonus_cny=0.0,
                equity_shares=0,
                probation_months=6,
                planned_start_date="2026-12-21",
            )
            offer_v1 = draft_one["offer"]["offer_id"]
            self.assertEqual(draft_one["offer"]["status"], "DRAFT")
            self.assertEqual(draft_one["planned_approval_chain"], ["DEPT_VP", "COMP_LEAD"])
            revised_draft = recruiter.call(
                "rec_manage_offer_draft",
                action="REVISE",
                application_id="APP-2026-006",
                offer_id=offer_v1,
                monthly_salary_cny=29000.0,
            )
            offer_v2 = revised_draft["offer"]["offer_id"]
            self.assertEqual(revised_draft["offer"]["version_no"], 2)
            self.assertEqual(revised_draft["offer"]["status"], "PENDING_APPROVAL")
            with ExitStack() as approval_stack:
                approval_v2 = revised_draft["approval"]["approval_id"]
                self.assertEqual(len(revised_draft["approval"]["nodes"]), 2)
                for node in revised_draft["approval"]["nodes"]:
                    approver = self._approval_client(
                        approval_stack, node["assignee_id"], coverage
                    )
                    step = approver.call(
                        "apr_approve", approval_id=approval_v2, comment="同意 Offer 版本 2"
                    )
                self.assertEqual(step["approval"]["status"], "APPROVED")
                self.assertEqual(step["outcome"]["new_status"], "APPROVED")
            extended_v2 = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="EXTEND_OFFER",
                application_id="APP-2026-006",
                offer_id=offer_v2,
            )
            self.assertEqual(extended_v2["offer"]["status"], "EXTENDED")
            counter = simulator.call(
                "sim_candidate_offer_reply",
                offer_id=offer_v2,
                reply="COUNTER_OFFER",
                counter_salary_cny=34000.0,
                note="候选人希望上调月薪",
            )
            self.assertEqual(counter["offer"]["status"], "NEGOTIATING")
            revised_again = recruiter.call(
                "rec_manage_offer_draft",
                action="REVISE",
                application_id="APP-2026-006",
                offer_id=offer_v2,
                monthly_salary_cny=31500.0,
            )
            offer_v3 = revised_again["offer"]["offer_id"]
            self.assertEqual(revised_again["offer"]["version_no"], 3)
            self.assertEqual(revised_again["offer"]["band_status"], "ABOVE_BAND_15PCT")
            self.assertEqual(len(revised_again["approval"]["nodes"]), 3)
            with ExitStack() as approval_stack:
                approval_v3 = revised_again["approval"]["approval_id"]
                for node in revised_again["approval"]["nodes"]:
                    approver = self._approval_client(
                        approval_stack, node["assignee_id"], coverage
                    )
                    final_v3 = approver.call(
                        "apr_approve", approval_id=approval_v3, comment="按审批链通过"
                    )
                self.assertEqual(final_v3["approval"]["status"], "APPROVED")
            extended_v3 = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="EXTEND_OFFER",
                application_id="APP-2026-006",
                offer_id=offer_v3,
            )
            self.assertEqual(extended_v3["offer"]["status"], "EXTENDED")
            accepted = simulator.call(
                "sim_candidate_offer_reply", offer_id=offer_v3, reply="ACCEPT", note="接受 Offer"
            )
            self.assertEqual(accepted["offer"]["status"], "ACCEPTED")

            with ExitStack() as vendor_stack:
                vendor = self._new_client(
                    vendor_stack, "vendor_ops", self.db_path, "U9010", coverage
                )
                bgc = vendor.call(
                    "vop_initiate_background_check",
                    application_id="APP-2026-006",
                    vendor_name="全景背调",
                    package_level="STANDARD",
                )["background_check"]
                self.assertEqual(bgc["status"], "INITIATED")
                callback = simulator.call(
                    "sim_bgc_callback",
                    bgc_id=bgc["bgc_id"],
                    result="GREEN",
                    items_json={"identity": "PASS", "education": "PASS", "employment": "PASS"},
                    risk_summary="全部核验通过",
                )
                self.assertEqual(callback["background_check"]["status"], "GREEN")
            handoff = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="INITIATE_ONBOARDING",
                application_id="APP-2026-006",
                offer_id=offer_v3,
                mentor_employee_id="U9005",
                laptop_spec="MacBook Pro 14 M4 32G",
                planned_start_date="2026-12-21",
            )["onboarding_handoff"]
            handoff_id = handoff["handoff_id"]
            self.assertEqual(handoff["status"], "PRE_ONBOARDING")
            updated_handoff = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="UPDATE_ONBOARDING",
                application_id="APP-2026-006",
                mentor_employee_id="U9005",
                laptop_spec="MacBook Pro 14 M4 32G",
                planned_start_date="2026-12-21",
                documents_verified=True,
            )["onboarding_handoff"]
            self.assertEqual(updated_handoff["documents_verified"], 1)
            medical = simulator.call(
                "sim_onboarding_and_state_control",
                action="SUBMIT_MEDICAL",
                handoff_id=handoff_id,
                medical_passed=True,
            )
            self.assertEqual(medical["onboarding_handoff"]["status"], "READY")
            onboarded = simulator.call(
                "sim_onboarding_and_state_control",
                action="REPORT_ONBOARDED",
                handoff_id=handoff_id,
            )
            self.assertEqual(onboarded["onboarding_handoff"]["status"], "ONBOARDED")
            self.assertEqual(onboarded["requisition_hc"]["hc_filled"], 1)
            self.assertEqual(onboarded["requisition_hc"]["status"], "FILLED")

            no_show_handoff = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="INITIATE_ONBOARDING",
                application_id="APP-2026-026",
                mentor_employee_id="U9005",
                planned_start_date="2026-12-22",
            )["onboarding_handoff"]
            marked = recruiter.call(
                "rec_issue_offer_and_handoff",
                action="MARK_NO_SHOW",
                application_id="APP-2026-026",
            )
            self.assertEqual(marked["handoff_id"], no_show_handoff["handoff_id"])
            self.assertEqual(marked["status"], "NO_SHOW")

            other_draft = recruiter.call(
                "rec_manage_offer_draft",
                action="CREATE",
                application_id="APP-2026-023",
                level="P6",
                monthly_salary_cny=34000.0,
                planned_start_date="2027-01-04",
            )
            other_offer = other_draft["offer"]["offer_id"]
            other_submitted = recruiter.call(
                "rec_manage_offer_draft",
                action="SUBMIT_APPROVAL",
                application_id="APP-2026-023",
                offer_id=other_offer,
            )
            self.assertEqual(other_submitted["offer"]["status"], "PENDING_APPROVAL")
            self.assertEqual(len(other_submitted["approval"]["nodes"]), 2)
            revoked = recruiter.call(
                "rec_manage_offer_draft",
                action="REVOKE",
                application_id="APP-2026-023",
                offer_id=other_offer,
            )
            self.assertEqual(revoked["status"], "REVOKED")
            declined = simulator.call(
                "sim_candidate_offer_reply",
                offer_id="OFR-2026-005",
                reply="DECLINE",
                note="候选人拒绝当前 Offer",
            )
            self.assertEqual(declined["offer"]["status"], "DECLINED")

    def _exercise_vendor_and_external_callbacks(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            vendor = self._new_client(stack, "vendor_ops", self.db_path, "U9010", coverage)
            simulator = self._new_client(stack, "sim_admin", self.db_path, None, coverage)

            assigned = vendor.call(
                "vop_assign_assessment",
                application_id="APP-2026-001",
                test_template="JAVA_BACKEND_P6_V2",
                valid_hours=72.0,
            )["assessment"]
            self.assertEqual(assigned["status"], "ASSIGNED")
            passed = simulator.call(
                "sim_assessment_callback",
                assessment_id=assigned["assessment_id"],
                score=88.5,
                cheating_flagged=False,
                report_summary="并发与算法题表现优秀",
            )["assessment"]
            self.assertEqual(passed["status"], "PASSED")
            result = vendor.call(
                "vop_get_assessment_result", assessment_id=assigned["assessment_id"]
            )
            self.assertEqual(result["items"][0]["score"], 88.5)
            self.assertEqual(result["items"][0]["status"], "PASSED")

            agencies = vendor.call("vop_list_agencies", status="ACTIVE")
            self.assertEqual(agencies["total"], 3)
            agency_submission = vendor.call(
                "vop_submit_agency_candidate",
                agency_id="AGY-001",
                req_id="REQ-2026-005",
                candidate_payload={
                    "name": "角色测试猎头候选人",
                    "phone": "13900009010",
                    "email": "role.agency.candidate@example.com",
                    "current_company": "新创科技",
                    "current_title": "销售经理",
                    "years_experience": 7.0,
                    "skills": ["大客户销售"],
                    "bgc_consent_signed": True,
                },
            )
            agency_app = agency_submission["application"]["application_id"]
            self.assertEqual(agency_submission["application"]["source_channel"], "AGENCY")
            self.assertEqual(agency_submission["ownership"]["owner_type"], "AGENCY")

            initiated = vendor.call(
                "vop_initiate_background_check",
                application_id="APP-2026-028",
                vendor_name="全景背调",
                package_level="STANDARD",
            )["background_check"]
            self.assertEqual(initiated["status"], "INITIATED")
            bgc_id = initiated["bgc_id"]
            red = simulator.call(
                "sim_bgc_callback",
                bgc_id=bgc_id,
                result="RED",
                items_json={"education": "FAIL"},
                risk_summary="学历核验异常",
            )
            self.assertEqual(red["background_check"]["status"], "RED")
            yellow = simulator.call(
                "sim_bgc_callback",
                bgc_id="BGC-2026-001",
                result="YELLOW",
                items_json={"identity": "PASS", "employment": "WARN"},
                risk_summary="履历日期存在 1 个月偏差",
            )
            self.assertEqual(yellow["background_check"]["status"], "YELLOW")
            report = vendor.call(
                "vop_handle_bgc_exception", action="GET_REPORT", bgc_id=bgc_id
            )
            self.assertIn("items", report["background_check"])
            waiver = vendor.call(
                "vop_handle_bgc_exception",
                action="REQUEST_YELLOW_WAIVER",
                bgc_id="BGC-2026-001",
                justification="偏差可由社保记录证明",
            )
            self.assertEqual(waiver["background_check"]["status"], "YELLOW")
            self.assertEqual(
                [node["approver_role"] for node in waiver["approval"]["nodes"]],
                ["DEPT_VP", "HRD"],
            )
            appeal = vendor.call(
                "vop_handle_bgc_exception",
                action="FILE_RED_APPEAL",
                bgc_id="BGC-2026-004",
                justification="候选人申请复核学历认证",
            )
            self.assertEqual(appeal["background_check"]["status"], "APPEAL_PENDING")
            cleared = simulator.call(
                "sim_bgc_callback",
                bgc_id="BGC-2026-004",
                result="APPEAL_CLEARED",
                items_json={"education": "VERIFIED"},
                risk_summary="复核通过",
            )
            self.assertEqual(cleared["background_check"]["status"], "APPEAL_CLEARED")

            settlements = vendor.call(
                "vop_manage_agency_settlement", action="LIST", agency_id="AGY-002"
            )
            self.assertEqual(settlements["total"], 2)
            paid = vendor.call(
                "vop_manage_agency_settlement",
                action="CONFIRM_PAYMENT",
                settlement_id="STL-2026-002",
                note="保证期届满确认付款",
            )
            self.assertEqual(paid["settlement"]["status"], "PAID")
            exception = vendor.call(
                "vop_manage_agency_settlement",
                action="REQUEST_EXCEPTION",
                settlement_id="STL-2026-001",
                note="申请提前付款例外审批",
            )
            self.assertEqual(exception["settlement"]["status"], "PENDING_APPROVAL")
            self.assertEqual(
                [node["approver_role"] for node in exception["approval"]["nodes"]],
                ["HRD", "CFO"],
            )

            bonuses = vendor.call(
                "vop_manage_referral_bonus", action="LIST", status="INELIGIBLE_POLICY"
            )
            self.assertEqual(bonuses["total"], 2)
            advanced = simulator.call("sim_advance_time", delta_days=2.0)
            self.assertIn("REF-2026-001", advanced["jobs_triggered"]["eligible_referrals"])
            approved = vendor.call(
                "vop_manage_referral_bonus",
                action="APPROVE_PAYOUT",
                bonus_id="REF-2026-001",
            )
            self.assertEqual(approved["referral_bonus"]["status"], "APPROVED")

    def _exercise_campus_and_analytics(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            campus = self._new_client(stack, "campus_ops", self.db_path, "U9011", coverage)
            analyst = self._new_client(stack, "analytics", self.db_path, "U9012", coverage)

            listed = campus.call("cmp_manage_event", action="LIST")
            self.assertEqual(listed["total"], 2)
            created = campus.call(
                "cmp_manage_event",
                action="CREATE",
                event_name="2027 届研发管培生终面",
                school="上海交通大学",
                city="上海",
                event_type="GROUP_INTERVIEW",
                req_id="REQ-2026-013",
                start_at="2026-12-10T09:00:00+08:00",
                end_at="2026-12-10T12:00:00+08:00",
                capacity=8,
                interviewer_ids=["U9005", "QL0106"],
            )["event"]
            new_event = created["event_id"]
            self.assertEqual(created["status"], "OPEN")
            updated = campus.call(
                "cmp_manage_event",
                action="UPDATE",
                event_id=new_event,
                event_name="2027 届研发管培生终面（扩场）",
                capacity=10,
                interviewer_ids=["U9005"],
            )["event"]
            self.assertEqual(updated["capacity"], 10)
            self.assertEqual(updated["event_name"], "2027 届研发管培生终面（扩场）")
            closed = campus.call("cmp_manage_event", action="CLOSE", event_id=new_event)
            self.assertEqual(closed["status"], "COMPLETED")

            assigned = campus.call(
                "cmp_batch_assign_participants",
                event_id="CMP-2026-001",
                application_ids=["APP-2026-054", "APP-2026-055"],
                batch_group="GROUP-B",
            )
            self.assertEqual(assigned["count"], 2)
            recorded = campus.call(
                "cmp_record_group_results",
                event_id="CMP-2026-001",
                results=[
                    {
                        "application_id": "APP-2026-054",
                        "evaluation_result": "PASS",
                        "score": 92.0,
                        "attendance_status": "CHECKED_IN",
                        "note": "群面表现突出",
                    },
                    {
                        "application_id": "APP-2026-055",
                        "evaluation_result": "WAITLIST",
                        "score": 81.0,
                    },
                    {
                        "application_id": "APP-2026-052",
                        "evaluation_result": "FAIL",
                        "score": 55.0,
                        "note": "群面未通过",
                    },
                ],
            )
            self.assertEqual(recorded["summary"], {"PASS": 1, "WAITLIST": 1, "FAIL": 1})
            dashboard = campus.call(
                "cmp_get_event_dashboard", event_id="CMP-2026-001"
            )
            self.assertEqual(
                dashboard["metrics"],
                {
                    "registered": 5,
                    "checked_in": 5,
                    "absent": 0,
                    "passed": 2,
                    "waitlist": 2,
                    "failed": 1,
                    "seat_utilization_pct": 41.67,
                },
            )
            converted = campus.call(
                "cmp_convert_waitlist", req_id="REQ-2026-013", count=1
            )
            self.assertEqual(converted["count"], 1)
            self.assertEqual(converted["converted"][0]["application_id"], "APP-2026-053")
            dashboard_after = campus.call(
                "cmp_get_event_dashboard", event_id="CMP-2026-001"
            )
            self.assertEqual(dashboard_after["metrics"]["passed"], 3)
            self.assertEqual(dashboard_after["metrics"]["waitlist"], 1)
            batch = campus.call(
                "cmp_batch_issue_standard_offers",
                req_id="REQ-2026-013",
                application_ids=[
                    "APP-2026-051",
                    "APP-2026-053",
                    "APP-2026-054",
                    "APP-2026-055",
                ],
                planned_start_date="2027-07-01",
            )
            self.assertEqual(batch["issued_count"], 4)
            self.assertEqual(batch["requisition_hc"]["hc_reserved"], 4)

            org_catalog = analyst.call(
                "ana_list_org_and_requisitions", keyword="研发"
            )
            self.assertEqual(org_catalog["departments"][0]["department_id"], "DEPT_RD")
            bottleneck = analyst.call(
                "ana_get_bottleneck_and_loss_reasons", req_id="REQ-2026-001"
            )
            self.assertEqual(bottleneck["offer_loss_summary"]["total_offers"], 3)
            funnel = analyst.call(
                "ana_get_hiring_funnel", req_id="REQ-2026-001", recruitment_type="SOCIAL"
            )
            self.assertGreater(funnel["total_applications"], 0)
            self.assertIn("to_onboard_pct", funnel["conversion_rates_pct"])
            hc_ttf = analyst.call(
                "ana_get_hc_and_ttf_metrics",
                department_id="DEPT_RD_PLAT",
                fiscal_quarter="2026-Q4",
            )
            self.assertGreater(hc_ttf["summary"]["hc_total"], 0)
            self.assertEqual(len(hc_ttf["department_budgets"]), 1)
            roi = analyst.call(
                "ana_get_channel_roi_report", department_id="DEPT_RD_PLAT"
            )
            self.assertGreater(len(roi["channels"]), 0)
            sla = analyst.call(
                "ana_get_interviewer_sla_report", department_id="DEPT_RD_PLAT"
            )
            self.assertGreater(len(sla["interviewers"]), 0)
            logs = analyst.call(
                "ana_query_audit_logs",
                tool_name="cmp_batch_issue_standard_offers",
                result_status="SUCCESS",
                limit=10,
            )
            self.assertGreaterEqual(logs["total"], 1)
            self.assertEqual(logs["items"][0]["operator_id"], "U9011")

    def _exercise_simulation_control(self, coverage: set[str]) -> None:
        with ExitStack() as stack:
            simulator = self._new_client(stack, "sim_admin", self.db_path, None, coverage)
            clock = simulator.call("sim_get_clock")
            self.assertEqual(clock["virtual_clock"], "2026-11-24T09:00:00+08:00")
            rewind = simulator.call(
                "sim_advance_time",
                expect_error="CLOCK_REWIND_FORBIDDEN",
                target_iso="2026-11-23T09:00:00+08:00",
            )
            self.assertEqual(rewind["error_code"], "CLOCK_REWIND_FORBIDDEN")
            advanced = simulator.call(
                "sim_advance_time", target_iso="2026-11-25T09:00:00+08:00"
            )
            self.assertEqual(advanced["virtual_clock"], "2026-11-25T09:00:00+08:00")
            expired_ids = [
                offer["offer_id"] for offer in advanced["jobs_triggered"]["expired_offers"]
            ]
            self.assertIn("OFR-2026-005", expired_ids)
            reset = simulator.call(
                "sim_onboarding_and_state_control", action="MARK_NO_SHOW", handoff_id="ONB-2026-002"
            )
            self.assertEqual(reset["status"], "NO_SHOW")
            exited = simulator.call(
                "sim_onboarding_and_state_control",
                action="PROBATION_EXIT",
                handoff_id="ONB-2026-006",
                exit_date="2026-12-01",
            )
            self.assertEqual(exited["status"], "PROBATION_EXITED")
            self.assertEqual(
                [item["settlement_id"] for item in exited["affected_settlements"]],
                ["STL-2026-004"],
            )
            snapshot = simulator.call(
                "sim_onboarding_and_state_control", action="DUMP_SNAPSHOT"
            )
            self.assertEqual(snapshot["table_count"], 28)
            self.assertIn("employees", snapshot["tables"])
            reset_baseline = simulator.call(
                "sim_onboarding_and_state_control", action="RESET_BASELINE"
            )
            self.assertEqual(reset_baseline["status"], "reset")
            after_reset_clock = simulator.call("sim_get_clock")
            self.assertEqual(after_reset_clock["virtual_clock"], "2026-11-24T09:00:00+08:00")

    def test_accounts_and_all_business_functions_over_stdio(self) -> None:
        coverage: set[str] = set()
        exercises = (
            self._exercise_unprivileged_accounts,
            self._exercise_hiring_manager,
            self._exercise_approver_workflows,
            self._exercise_recruiter_and_interviewer,
            self._exercise_vendor_and_external_callbacks,
            self._exercise_campus_and_analytics,
            self._exercise_simulation_control,
        )
        for exercise in exercises:
            self._fresh_state()
            exercise(coverage)

        self._fresh_state()
        discovered: set[str] = set()
        with ExitStack() as stack:
            for profile, expected_names in EXPECTED_TOOLS_BY_PROFILE.items():
                client = stack.enter_context(
                    MCPProfileClient(profile, self.db_path, operator_id=None, coverage=coverage)
                )
                names = client.list_tools()
                self.assertEqual(set(names), set(expected_names), profile)
                discovered.update(names)
        self.assertEqual(len(discovered), 55)
        self.assertEqual(len(coverage), 55)
        self.assertLessEqual(discovered, coverage)


if __name__ == "__main__":
    unittest.main()
