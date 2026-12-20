"""sim_admin 仿真控制面服务：虚拟时钟推进、外部回调注入、入职/离职事件与基线复位。"""

from __future__ import annotations

import json
from datetime import date, timedelta
from typing import Any

from mcp_servers.enterprise_recruitment.auth import authenticate_operator
from mcp_servers.enterprise_recruitment.clock import (
    advance_virtual_clock,
    get_clock_date,
    get_clock_iso,
)
from mcp_servers.enterprise_recruitment.db import RecruitmentDB, next_entity_id
from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError
from mcp_servers.enterprise_recruitment.services import require_enum
from mcp_servers.enterprise_recruitment.vocab import (
    BGC_RESULT_STATUSES,
    CANDIDATE_INTERVIEW_REPLIES,
    CANDIDATE_OFFER_REPLIES,
    ONBOARDING_CONTROL_ACTIONS,
)


SIM_ADMIN_ALLOWED_ROLES = frozenset(
    {"HR_RECRUITER", "HR_LEAD", "HRD", "VENDOR_OPS", "CAMPUS_OPS"}
)


class SimulationService:
    """仅供测试脚手架与 sim_admin Profile 调用的仿真事件驱动服务。"""

    def __init__(self, db: RecruitmentDB) -> None:
        self._db = db

    def _authorize(self, conn: Any, operator_id: str | None) -> str:
        if operator_id is None:
            return "SIM_ADMIN"
        ctx = authenticate_operator(
            conn,
            operator_id=operator_id,
            allowed_roles=SIM_ADMIN_ALLOWED_ROLES,
        )
        return ctx.employee_id

    def sim_get_clock(self, *, operator_id: str | None = None) -> dict[str, Any]:
        with self._db.read_connection() as conn:
            self._authorize(conn, operator_id)
            clock_iso = get_clock_iso(conn)
            last_job_row = conn.execute(
                "SELECT value FROM system_meta WHERE key = 'last_job_run_iso'"
            ).fetchone()
            return {
                "ok": True,
                "virtual_clock": clock_iso,
                "last_job_run_iso": str(last_job_row[0]) if last_job_row else clock_iso,
            }

    def sim_advance_time(
        self,
        *,
        delta_hours: float | None = None,
        delta_days: float | None = None,
        target_iso: str | None = None,
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        with self._db.write_transaction() as conn:
            actor_id = self._authorize(conn, operator_id)
            res = advance_virtual_clock(
                conn,
                delta_hours=delta_hours,
                delta_days=delta_days,
                target_iso=target_iso,
            )
            self._db.append_audit_log(
                conn,
                profile="sim_admin",
                operator_id=actor_id,
                tool_name="sim_advance_time",
                entity_type="virtual_clock",
                entity_id="CLOCK",
                action="ADVANCE_TIME",
                before_state=res["previous_clock"],
                after_state=res["virtual_clock"],
                detail=res["jobs_triggered"],
            )
            return {"ok": True, **res}

    def sim_candidate_interview_reply(
        self,
        *,
        interview_id: str,
        reply: str,
        note: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        rep = require_enum(reply, CANDIDATE_INTERVIEW_REPLIES, "reply")
        with self._db.write_transaction() as conn:
            actor_id = self._authorize(conn, operator_id)
            clock = get_clock_iso(conn)
            iv = conn.execute(
                "SELECT * FROM interviews WHERE interview_id = ?", (interview_id,)
            ).fetchone()
            if iv is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"面试 {interview_id} 不存在。"
                )
            old_status = str(iv["status"])
            if rep == "CONFIRM":
                new_status = "CANDIDATE_CONFIRMED"
                conn.execute(
                    "UPDATE interviews SET status = ? WHERE interview_id = ?",
                    (new_status, interview_id),
                )
            elif rep == "REQUEST_RESCHEDULE":
                new_status = "RESCHEDULE_REQUESTED"
                conn.execute(
                    "UPDATE interviews SET status = ? WHERE interview_id = ?",
                    (new_status, interview_id),
                )
            elif rep == "WITHDRAW":
                new_status = "CANCELLED"
                conn.execute(
                    "UPDATE interviews SET status = 'CANCELLED' WHERE interview_id = ?",
                    (interview_id,),
                )
                conn.execute(
                    "UPDATE interviewer_slots SET status = 'AVAILABLE', booked_interview_id = NULL WHERE booked_interview_id = ?",
                    (interview_id,),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'WITHDRAWN', rejection_reason = ?, updated_at = ? WHERE application_id = ?",
                    (note or "候选人主动放弃面试", clock, iv["application_id"]),
                )
            self._db.append_audit_log(
                conn,
                profile="sim_admin",
                operator_id=actor_id,
                tool_name="sim_candidate_interview_reply",
                entity_type="interview",
                entity_id=interview_id,
                action=f"CANDIDATE_{rep}",
                before_state=old_status,
                after_state=new_status,
                detail={"note": note},
            )
            return {
                "ok": True,
                "virtual_clock": clock,
                "interview_id": interview_id,
                "status": new_status,
                "note": note,
            }

    def sim_assessment_callback(
        self,
        *,
        assessment_id: str,
        score: float,
        cheating_flagged: bool = False,
        report_summary: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        with self._db.write_transaction() as conn:
            actor_id = self._authorize(conn, operator_id)
            clock = get_clock_iso(conn)
            asm = conn.execute(
                "SELECT * FROM assessments WHERE assessment_id = ?", (assessment_id,)
            ).fetchone()
            if asm is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"测评记录 {assessment_id} 不存在。"
                )
            old_status = str(asm["status"])
            if cheating_flagged:
                new_status = "CHEATING_FLAGGED"
            elif float(score) >= float(asm["pass_score"]):
                new_status = "PASSED"
            else:
                new_status = "FAILED"
            conn.execute(
                "UPDATE assessments SET status = ?, score = ?, completed_at = ?, report_summary = ? "
                "WHERE assessment_id = ?",
                (
                    new_status,
                    float(score),
                    clock,
                    report_summary or f"测评得分 {score}",
                    assessment_id,
                ),
            )
            if new_status == "PASSED":
                conn.execute(
                    "UPDATE applications SET stage = 'INTERVIEWING', updated_at = ? "
                    "WHERE application_id = ? AND stage = 'ASSESSMENT'",
                    (clock, asm["application_id"]),
                )
            self._db.append_audit_log(
                conn,
                profile="sim_admin",
                operator_id=actor_id,
                tool_name="sim_assessment_callback",
                entity_type="assessment",
                entity_id=assessment_id,
                action="ASSESSMENT_CALLBACK",
                before_state=old_status,
                after_state=new_status,
                detail={"score": score, "cheating_flagged": cheating_flagged},
            )
            updated = dict(
                conn.execute(
                    "SELECT * FROM assessments WHERE assessment_id = ?",
                    (assessment_id,),
                ).fetchone()
            )
            return {"ok": True, "virtual_clock": clock, "assessment": updated}

    def sim_bgc_callback(
        self,
        *,
        bgc_id: str,
        result: str,
        items_json: dict[str, Any] | str,
        risk_summary: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        res_u = require_enum(result, BGC_RESULT_STATUSES, "result")
        items_str = (
            items_json
            if isinstance(items_json, str)
            else json.dumps(items_json, ensure_ascii=False)
        )
        with self._db.write_transaction() as conn:
            actor_id = self._authorize(conn, operator_id)
            clock = get_clock_iso(conn)
            bgc = conn.execute(
                "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
            ).fetchone()
            if bgc is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"背调记录 {bgc_id} 不存在。"
                )
            old_status = str(bgc["status"])
            conn.execute(
                "UPDATE background_checks SET status = ?, items_json = ?, risk_summary = ?, completed_at = ? "
                "WHERE bgc_id = ?",
                (res_u, items_str, risk_summary, clock, bgc_id),
            )
            self._db.append_audit_log(
                conn,
                profile="sim_admin",
                operator_id=actor_id,
                tool_name="sim_bgc_callback",
                entity_type="background_check",
                entity_id=bgc_id,
                action="BGC_CALLBACK",
                before_state=old_status,
                after_state=res_u,
                detail={"risk_summary": risk_summary},
            )
            updated = dict(
                conn.execute(
                    "SELECT * FROM background_checks WHERE bgc_id = ?", (bgc_id,)
                ).fetchone()
            )
            updated["items"] = json.loads(updated.pop("items_json"))
            return {"ok": True, "virtual_clock": clock, "background_check": updated}

    def sim_candidate_offer_reply(
        self,
        *,
        offer_id: str,
        reply: str,
        counter_salary_cny: float | None = None,
        note: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        rep = require_enum(reply, CANDIDATE_OFFER_REPLIES, "reply")
        with self._db.write_transaction() as conn:
            actor_id = self._authorize(conn, operator_id)
            clock = get_clock_iso(conn)
            ofr = conn.execute(
                "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
            ).fetchone()
            if ofr is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"Offer {offer_id} 不存在。"
                )
            if ofr["status"] != "EXTENDED":
                raise RecruitmentError(
                    ErrorCode.INVALID_STATE_TRANSITION,
                    f"Offer {offer_id} 当前状态为 {ofr['status']}，仅 EXTENDED 状态可接收候选人回复。",
                )
            if rep == "ACCEPT":
                conn.execute(
                    "UPDATE offers SET status = 'ACCEPTED', responded_at = ? WHERE offer_id = ?",
                    (clock, offer_id),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'OFFER_ACCEPTED', updated_at = ? WHERE application_id = ?",
                    (clock, ofr["application_id"]),
                )
                new_status = "ACCEPTED"
            elif rep == "COUNTER_OFFER":
                counter_note = note or (
                    f"候选人期望月薪调整至 {counter_salary_cny} 元"
                    if counter_salary_cny
                    else "候选人发起谈薪"
                )
                conn.execute(
                    "UPDATE offers SET status = 'NEGOTIATING', responded_at = ?, candidate_counter_note = ? WHERE offer_id = ?",
                    (clock, counter_note, offer_id),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'NEGOTIATING', updated_at = ? WHERE application_id = ?",
                    (clock, ofr["application_id"]),
                )
                new_status = "NEGOTIATING"
            elif rep == "DECLINE":
                conn.execute(
                    "UPDATE offers SET status = 'DECLINED', responded_at = ?, decline_reason = ? WHERE offer_id = ?",
                    (clock, note or "候选人拒签", offer_id),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'WITHDRAWN', updated_at = ? WHERE application_id = ?",
                    (clock, ofr["application_id"]),
                )
                conn.execute(
                    "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? WHERE req_id = ?",
                    (clock, ofr["req_id"]),
                )
                new_status = "DECLINED"

            self._db.append_audit_log(
                conn,
                profile="sim_admin",
                operator_id=actor_id,
                tool_name="sim_candidate_offer_reply",
                entity_type="offer",
                entity_id=offer_id,
                action=f"OFFER_{rep}",
                before_state="EXTENDED",
                after_state=new_status,
                detail={"counter_salary_cny": counter_salary_cny, "note": note},
            )
            updated = dict(
                conn.execute(
                    "SELECT * FROM offers WHERE offer_id = ?", (offer_id,)
                ).fetchone()
            )
            return {"ok": True, "virtual_clock": clock, "offer": updated}

    def sim_onboarding_and_state_control(
        self,
        *,
        action: str,
        handoff_id: str | None = None,
        medical_passed: bool = True,
        exit_date: str | None = None,
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        act = require_enum(action, ONBOARDING_CONTROL_ACTIONS, "action")
        if operator_id is not None:
            with self._db.read_connection() as conn:
                actor_id = self._authorize(conn, operator_id)
        else:
            actor_id = "SIM_ADMIN"
        if act == "RESET_BASELINE":
            return self._db.reset_to_baseline()
        if act == "DUMP_SNAPSHOT":
            return self._db.dump_snapshot()

        if not handoff_id:
            raise RecruitmentError(
                ErrorCode.INVALID_PARAMETER, f"action={act} 必须提供 handoff_id。"
            )

        with self._db.write_transaction() as conn:
            clock = get_clock_iso(conn)
            clock_date = get_clock_date(conn)
            ho = conn.execute(
                "SELECT * FROM onboarding_handoffs WHERE handoff_id = ?", (handoff_id,)
            ).fetchone()
            if ho is None:
                raise RecruitmentError(
                    ErrorCode.NOT_FOUND, f"待入职交接单 {handoff_id} 不存在。"
                )
            old_status = str(ho["status"])

            if act == "SUBMIT_MEDICAL":
                med_status = "PASSED" if medical_passed else "FAILED"
                docs = 1 if medical_passed else int(ho["documents_verified"])
                new_status = "READY" if medical_passed else "PRE_ONBOARDING"
                conn.execute(
                    "UPDATE onboarding_handoffs SET medical_check_status = ?, documents_verified = ?, status = ?, updated_at = ? "
                    "WHERE handoff_id = ?",
                    (med_status, docs, new_status, clock, handoff_id),
                )
                updated = dict(
                    conn.execute(
                        "SELECT * FROM onboarding_handoffs WHERE handoff_id = ?",
                        (handoff_id,),
                    ).fetchone()
                )
                return {
                    "ok": True,
                    "virtual_clock": clock,
                    "onboarding_handoff": updated,
                }

            if act == "REPORT_ONBOARDED":
                if old_status not in ("PRE_ONBOARDING", "READY"):
                    raise RecruitmentError(
                        ErrorCode.INVALID_STATE_TRANSITION,
                        f"交接单状态为 {old_status}，不可办理入职。",
                    )
                actual_date_str = clock_date.isoformat()
                conn.execute(
                    "UPDATE onboarding_handoffs SET actual_start_date = ?, status = 'ONBOARDED', updated_at = ? "
                    "WHERE handoff_id = ?",
                    (actual_date_str, clock, handoff_id),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'ONBOARDED', updated_at = ? WHERE application_id = ?",
                    (clock, ho["application_id"]),
                )
                # R01：hc_reserved -= 1, hc_filled += 1；若满编自动置为 FILLED
                conn.execute(
                    "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), hc_filled = hc_filled + 1, "
                    "updated_at = ? WHERE req_id = ?",
                    (clock, ho["req_id"]),
                )
                req = conn.execute(
                    "SELECT * FROM requisitions WHERE req_id = ?", (ho["req_id"],)
                ).fetchone()
                if int(req["hc_filled"]) >= int(req["hc_total"]):
                    conn.execute(
                        "UPDATE requisitions SET status = 'FILLED', closed_at = ?, updated_at = ? WHERE req_id = ?",
                        (clock, clock, ho["req_id"]),
                    )

                app = conn.execute(
                    "SELECT * FROM applications WHERE application_id = ?",
                    (ho["application_id"],),
                ).fetchone()
                ofr = conn.execute(
                    "SELECT * FROM offers WHERE offer_id = ?", (ho["offer_id"],)
                ).fetchone()

                # R17：若为猎头渠道，生成 LOCKED_IN_GUARANTEE 结算单
                settlement_created = None
                if app["source_channel"] == "AGENCY" and app["agency_id"]:
                    agy = conn.execute(
                        "SELECT * FROM agencies WHERE agency_id = ?",
                        (app["agency_id"],),
                    ).fetchone()
                    if agy is not None:
                        annual_pkg = float(ofr["monthly_salary_cny"]) * int(
                            ofr["salary_months"]
                        )
                        fee_rate = float(agy["fee_rate_pct"])
                        fee_amt = round(annual_pkg * fee_rate / 100.0, 2)
                        guar_end = (
                            clock_date + timedelta(days=int(agy["guarantee_days"]))
                        ).isoformat()
                        stl_id = next_entity_id(
                            conn,
                            "agency_settlements",
                            "settlement_id",
                            "STL-2026-",
                            width=3,
                        )
                        conn.execute(
                            "INSERT INTO agency_settlements "
                            "(settlement_id, agency_id, application_id, handoff_id, annual_package_cny, fee_rate_pct, "
                            "fee_amount_cny, guarantee_end_date, status, approval_id, updated_at) "
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'LOCKED_IN_GUARANTEE', NULL, ?)",
                            (
                                stl_id,
                                agy["agency_id"],
                                app["application_id"],
                                handoff_id,
                                annual_pkg,
                                fee_rate,
                                fee_amt,
                                guar_end,
                                clock,
                            ),
                        )
                        settlement_created = {
                            "settlement_id": stl_id,
                            "guarantee_end_date": guar_end,
                            "fee_amount_cny": fee_amt,
                        }

                # R18：若为内推渠道，更新内推奖金进入 90 天过保等待期
                eligible_dt_str = (clock_date + timedelta(days=90)).isoformat()
                conn.execute(
                    "UPDATE referral_bonuses SET status = 'WAITING_PROBATION', eligible_date = ? "
                    "WHERE application_id = ? AND status = 'PENDING_ONBOARD'",
                    (eligible_dt_str, ho["application_id"]),
                )

                self._db.append_audit_log(
                    conn,
                    profile="sim_admin",
                    operator_id=actor_id,
                    tool_name="sim_onboarding_and_state_control",
                    entity_type="onboarding_handoff",
                    entity_id=handoff_id,
                    action="REPORT_ONBOARDED",
                    before_state=old_status,
                    after_state="ONBOARDED",
                    detail={"actual_start_date": actual_date_str},
                )
                updated_ho = dict(
                    conn.execute(
                        "SELECT * FROM onboarding_handoffs WHERE handoff_id = ?",
                        (handoff_id,),
                    ).fetchone()
                )
                updated_req = dict(
                    conn.execute(
                        "SELECT req_id, hc_total, hc_reserved, hc_filled, status FROM requisitions WHERE req_id = ?",
                        (ho["req_id"],),
                    ).fetchone()
                )
                return {
                    "ok": True,
                    "virtual_clock": clock,
                    "onboarding_handoff": updated_ho,
                    "requisition_hc": updated_req,
                    "agency_settlement": settlement_created,
                }

            if act == "MARK_NO_SHOW":
                if old_status not in ("PRE_ONBOARDING", "READY"):
                    raise RecruitmentError(
                        ErrorCode.INVALID_STATE_TRANSITION,
                        f"交接单状态为 {old_status}，不可标记爽约。",
                    )
                conn.execute(
                    "UPDATE onboarding_handoffs SET status = 'NO_SHOW', updated_at = ? WHERE handoff_id = ?",
                    (clock, handoff_id),
                )
                conn.execute(
                    "UPDATE applications SET stage = 'NO_SHOW', updated_at = ? WHERE application_id = ?",
                    (clock, ho["application_id"]),
                )
                conn.execute(
                    "UPDATE requisitions SET hc_reserved = MAX(0, hc_reserved - 1), updated_at = ? WHERE req_id = ?",
                    (clock, ho["req_id"]),
                )
                self._db.append_audit_log(
                    conn,
                    profile="sim_admin",
                    operator_id=actor_id,
                    tool_name="sim_onboarding_and_state_control",
                    entity_type="onboarding_handoff",
                    entity_id=handoff_id,
                    action="MARK_NO_SHOW",
                    before_state=old_status,
                    after_state="NO_SHOW",
                )
                updated_req = dict(
                    conn.execute(
                        "SELECT req_id, hc_total, hc_reserved, hc_filled, status FROM requisitions WHERE req_id = ?",
                        (ho["req_id"],),
                    ).fetchone()
                )
                return {
                    "ok": True,
                    "virtual_clock": clock,
                    "handoff_id": handoff_id,
                    "status": "NO_SHOW",
                    "requisition_hc": updated_req,
                }

            if act == "PROBATION_EXIT":
                if old_status != "ONBOARDED":
                    raise RecruitmentError(
                        ErrorCode.INVALID_STATE_TRANSITION,
                        f"仅 ONBOARDED 记录可触发试用期离职，当前为 {old_status}。",
                    )
                ex_date = exit_date or date.isoformat(clock_date)
                conn.execute(
                    "UPDATE onboarding_handoffs SET status = 'PROBATION_EXITED', probation_exit_date = ?, updated_at = ? "
                    "WHERE handoff_id = ?",
                    (ex_date, clock, handoff_id),
                )
                # 自动冲红尚未付款的猎头结算与内推奖金
                conn.execute(
                    "UPDATE agency_settlements SET status = 'VOIDED_PROBATION_EXIT', updated_at = ? "
                    "WHERE handoff_id = ? AND status IN ('LOCKED_IN_GUARANTEE', 'ELIGIBLE', 'PENDING_APPROVAL')",
                    (clock, handoff_id),
                )
                conn.execute(
                    "UPDATE referral_bonuses SET status = 'VOIDED' "
                    "WHERE application_id = ? AND status IN ('WAITING_PROBATION', 'ELIGIBLE')",
                    (ho["application_id"],),
                )
                self._db.append_audit_log(
                    conn,
                    profile="sim_admin",
                    operator_id=actor_id,
                    tool_name="sim_onboarding_and_state_control",
                    entity_type="onboarding_handoff",
                    entity_id=handoff_id,
                    action="PROBATION_EXIT",
                    before_state=old_status,
                    after_state="PROBATION_EXITED",
                    detail={"exit_date": ex_date},
                )
                voided_stls = [
                    dict(r)
                    for r in conn.execute(
                        "SELECT settlement_id, status FROM agency_settlements WHERE handoff_id = ?",
                        (handoff_id,),
                    ).fetchall()
                ]
                return {
                    "ok": True,
                    "virtual_clock": clock,
                    "handoff_id": handoff_id,
                    "status": "PROBATION_EXITED",
                    "probation_exit_date": ex_date,
                    "affected_settlements": voided_stls,
                }
