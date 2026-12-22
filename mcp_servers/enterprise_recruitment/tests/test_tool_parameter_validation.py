"""工具参数描述与枚举校验的集成测试（真实 SQLite + 真实 stdio 子进程）。"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from typing import Any

from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services.analytics_service import AnalyticsService
from mcp_servers.enterprise_recruitment.services.candidate_service import CandidateService
from mcp_servers.enterprise_recruitment.services.interview_service import InterviewService
from mcp_servers.enterprise_recruitment.services.offer_bgc_service import OfferBgcService
from mcp_servers.enterprise_recruitment.services.requisition_service import RequisitionService
from mcp_servers.enterprise_recruitment.services.simulation_service import SimulationService
from mcp_servers.enterprise_recruitment.services.vendor_campus_service import VendorCampusService
from mcp_servers.enterprise_recruitment.tests.test_stdio_protocol import (
    EXPECTED_PROFILE_COUNTS,
    _run_stdio_session,
)


def _enum_values(node: Any) -> list[Any]:
    if isinstance(node, dict):
        values = list(node.get("enum", []))
        for child in node.values():
            values.extend(_enum_values(child))
        return values
    if isinstance(node, list):
        values: list[Any] = []
        for child in node:
            values.extend(_enum_values(child))
        return values
    return []


def _descriptions(node: Any) -> list[str]:
    if isinstance(node, dict):
        texts = [node["description"]] if isinstance(node.get("description"), str) else []
        for child in node.values():
            texts.extend(_descriptions(child))
        return texts
    if isinstance(node, list):
        texts: list[str] = []
        for child in node:
            texts.extend(_descriptions(child))
        return texts
    return []


class ToolParameterSchemaTest(unittest.TestCase):
    def test_every_parameter_has_description_and_documented_enum_values(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "schema_state.db"
            total_tools = 0
            enum_count = 0
            for profile, expected_count in EXPECTED_PROFILE_COUNTS.items():
                responses, _ = _run_stdio_session(
                    profile,
                    db_path,
                    [
                        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                        {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                    ],
                )
                tools = responses[1]["result"]["tools"]
                self.assertEqual(len(tools), expected_count)
                total_tools += len(tools)
                for tool in tools:
                    description = tool.get("description", "")
                    self.assertIn("使用场景：", description, f"{tool['name']} 缺少使用场景")
                    self.assertIn("禁止使用场景：", description, f"{tool['name']} 缺少禁止使用场景")
                    schema = tool["inputSchema"]
                    self.assertIs(
                        schema.get("additionalProperties"),
                        False,
                        f"{tool['name']} inputSchema 缺少 additionalProperties=False",
                    )
                    for name, prop in schema["properties"].items():
                        self.assertTrue(
                            isinstance(prop.get("description"), str) and prop["description"].strip(),
                            f"{tool['name']}.{name} 缺少参数描述",
                        )
                        values = _enum_values(prop)
                        enum_count += len(values)
                        descriptions = " ".join(_descriptions(prop))
                        for value in values:
                            self.assertIn(
                                str(value),
                                descriptions,
                                f"{tool['name']}.{name} 的枚举值 {value!r} 未写入参数描述",
                            )
            self.assertEqual(total_tools, 55)
            self.assertGreater(enum_count, 200)

    def test_representative_nested_enum_schemas(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            responses, _ = _run_stdio_session(
                "recruiter",
                Path(tmpdir) / "nested_state.db",
                [
                    {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                    {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                ],
            )
            tools = {tool["name"]: tool for tool in responses[1]["result"]["tools"]}
            schema = tools["rec_advance_or_reject_application"]["inputSchema"]
            self.assertEqual(
                schema["properties"]["action"]["enum"],
                ["ADVANCE", "REJECT", "TALENT_POOL"],
            )
            self.assertIn("INTERVIEWING", schema["properties"]["target_stage"]["anyOf"][0]["enum"])
            self.assertNotIn("INTERVIEW", schema["properties"]["target_stage"]["anyOf"][0]["enum"])
            payload = tools["rec_submit_application"]["inputSchema"]["properties"]["candidate_payload"]
            self.assertEqual(set(payload["required"]), {"name", "phone", "email"})
            self.assertIn("years_experience", payload["properties"])
            self.assertFalse(payload["additionalProperties"])

            responses, _ = _run_stdio_session(
                "campus_ops",
                Path(tmpdir) / "nested_state.db",
                [
                    {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}},
                    {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
                ],
            )
            campus = {tool["name"]: tool for tool in responses[1]["result"]["tools"]}
            results = campus["cmp_record_group_results"]["inputSchema"]["properties"]["results"]
            evaluation = results["items"]["properties"]["evaluation_result"]
            self.assertEqual(evaluation["enum"], ["PASS", "WAITLIST", "FAIL"])


class ToolParameterValidationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.db = RecruitmentDB(Path(self._tmpdir.name) / "validation_state.db")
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

    def _assert_invalid(self, fn, *args, **kwargs) -> RecruitmentError:
        with self.assertRaises(RecruitmentError) as ctx:
            fn(*args, **kwargs)
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)
        return ctx.exception

    def test_application_stage_and_action_enum_validation(self) -> None:
        self._assert_invalid(
            self.cand.rec_advance_or_reject_application,
            operator_id="QL0604",
            application_id="APP-2026-002",
            action="ADVANCE",
            target_stage="INTERVIEW",
        )
        self._assert_invalid(
            self.cand.rec_advance_or_reject_application,
            operator_id="QL0604",
            application_id="APP-2026-002",
            action="WITHDRAW",
        )
        self._assert_invalid(
            self.cand.rec_manage_talent_pool,
            operator_id="QL0604",
            action="TO_POOL",
        )
        self._assert_invalid(
            self.cand.hm_submit_resume_screening,
            operator_id="QL0102",
            application_id="APP-2026-001",
            decision="TRANSFER",
        )

    def test_requisition_and_interview_enum_validation(self) -> None:
        self._assert_invalid(
            self.req.hm_create_or_update_requisition,
            operator_id="QL0102",
            action="CREATE",
            department_id="DEPT_RD_PLAT",
            job_title="测试岗位",
            job_family="技术族",
            level="P6",
            hc_total=1,
        )
        self._assert_invalid(
            self.req.hm_create_or_update_requisition,
            operator_id="QL0102",
            action="CREATE",
            department_id="DEPT_RD_PLAT",
            job_title="测试岗位",
            job_family="TECH",
            level="P10",
            hc_total=1,
        )
        self._assert_invalid(
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            round_type="TECH_99",
        )
        self._assert_invalid(
            self.iv.rec_schedule_interview,
            operator_id="QL0604",
            action="SCHEDULE",
            mode="HYBRID",
        )
        self._assert_invalid(
            self.iv.iv_manage_availability_slots,
            operator_id="QL0102",
            action="RELEASE",
        )
        self._assert_invalid(
            self.iv.iv_submit_feedback,
            operator_id="QL0106",
            interview_id="IV-2026-001",
            recommendation="MAYBE",
            overall_score=4.0,
            dimension_scores={"coding": 4.0},
            strengths="",
            concerns="",
        )
        self._assert_invalid(
            self.iv.hm_submit_level_and_comp_proposal,
            operator_id="QL0102",
            application_id="APP-2026-005",
            proposed_level="P10",
            proposed_monthly_salary_cny=30000,
        )

    def test_offer_bgc_campus_and_simulation_enum_validation(self) -> None:
        self._assert_invalid(
            self.offer.rec_manage_offer_draft,
            operator_id="QL0604",
            action="CREATE",
            application_id="APP-2026-006",
            level="P10",
            monthly_salary_cny=30000,
            planned_start_date="2027-01-01",
        )
        self._assert_invalid(
            self.offer.vop_handle_bgc_exception,
            operator_id="QL0606",
            action="REVOKE",
            bgc_id="BGC-2026-002",
        )
        self._assert_invalid(
            self.vc.cmp_manage_event,
            operator_id="QL0607",
            action="LIST",
            event_type="WEBINAR",
        )
        self._assert_invalid(
            self.sim.sim_candidate_interview_reply,
            interview_id="IV-2026-001",
            reply="RESCHEDULE_REQUEST",
        )
        self._assert_invalid(
            self.sim.sim_candidate_offer_reply,
            offer_id="OFR-2026-005",
            reply="MAYBE",
        )
        error = self._assert_invalid(
            self.sim.sim_onboarding_and_state_control,
            action="RESET",
        )
        self.assertIn("SUBMIT_MEDICAL", error.message)
        self.assertIn("可选值", error.message)

    def test_candidate_payload_rejects_unknown_and_missing_fields(self) -> None:
        with self.assertRaises(RecruitmentError) as ctx:
            self.cand.rec_submit_application(
                operator_id="QL0604",
                req_id="REQ-2026-001",
                candidate_payload={
                    "name": "参数校验候选人",
                    "phone": "13900009991",
                    "email": "validation-unknown@example.com",
                    "education": "硕士",
                },
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)
        self.assertIn("education", ctx.exception.message)

        with self.assertRaises(RecruitmentError) as ctx:
            self.cand.rec_submit_application(
                operator_id="QL0604",
                req_id="REQ-2026-001",
                candidate_payload={
                    "name": "参数校验候选人",
                    "phone": "13900009992",
                },
            )
        self.assertEqual(ctx.exception.error_code, ErrorCode.INVALID_PARAMETER)
        self.assertIn("email", ctx.exception.message)

        submitted = self.cand.rec_submit_application(
            operator_id="QL0604",
            req_id="REQ-2026-001",
            candidate_payload={
                "name": "参数校验候选人",
                "phone": "13900009993",
                "email": "validation-ok@example.com",
                "years_experience": 5.0,
                "education_degree": "硕士",
                "bgc_consent_signed": True,
            },
        )
        self.assertEqual(submitted["application"]["stage"], "APPLIED")

    def test_filter_enum_validation(self) -> None:
        self._assert_invalid(
            self.req.rec_list_requisitions, operator_id="QL0604", status="OPENING"
        )
        self._assert_invalid(
            self.ana.ana_query_audit_logs, operator_id="QL0601", result_status="OK"
        )
        self._assert_invalid(
            self.ana.ana_query_audit_logs, operator_id="QL0601", tool_name="not_a_tool"
        )
        self._assert_invalid(
            self.req.hm_get_department_hc_overview,
            operator_id="QL0102",
            fiscal_quarter="2026-Q5",
        )


if __name__ == "__main__":
    unittest.main()
