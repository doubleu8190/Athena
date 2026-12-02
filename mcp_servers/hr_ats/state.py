"""星辰智联招聘、背调与 Offer 审批模拟 MCP Server 状态仓储。"""

from __future__ import annotations

import math
import re
from copy import deepcopy
from pathlib import Path
from typing import cast

from mcp_servers.common import LockedOverlayStore, now_iso, parse_iso_date
from mcp_servers.hr_ats.data import (
    ACTIVE_OPERATORS,
    BACKGROUND_CHECK_OUTCOMES,
    BASELINE_DATE,
    COMPANY_NAME,
    DEPARTMENT_NAMES,
    Record,
    baseline_snapshot,
)

EXCEPTION_CODE_PATTERN = re.compile(r"^COMP-EXC-[0-9]{4}-[0-9]{4}$")
VALID_PACKAGE_LEVELS = frozenset({"standard", "executive"})
VALID_PROBATION_MONTHS = frozenset({1, 2, 3, 6})


def _empty_overlay() -> dict[str, object]:
    return {
        "schema_version": 1,
        "next_bgc_seq": 3001,
        "next_offer_seq": 3001,
        "requisition_overrides": {},
        "candidate_overrides": {},
        "issued_offers": [],
    }


def _as_dict(value: object) -> dict[str, object]:
    return cast(dict[str, object], value) if isinstance(value, dict) else {}


def _as_list(value: object) -> list[dict[str, object]]:
    if isinstance(value, list):
        return [cast(dict[str, object], item) for item in value if isinstance(item, dict)]
    return []


def _as_float(value: object, default: float = 0.0) -> float:
    if isinstance(value, bool):
        return default
    if isinstance(value, (int, float)):
        return float(value)
    return default


def _as_int(value: object, default: int = 0) -> int:
    if isinstance(value, bool):
        return default
    if isinstance(value, int):
        return value
    return default


class HrAtsStateStore(LockedOverlayStore):
    """招聘、背调与 Offer 并发安全状态仓储。"""

    def __init__(self, state_path: Path) -> None:
        super().__init__(state_path, _empty_overlay, "hr_ats_state_corrupted")

    def reset(self) -> dict[str, object]:
        return super().reset_state(baseline_date=BASELINE_DATE)

    def _build_merged_state_unlocked(
        self, overlay: dict[str, object]
    ) -> tuple[dict[str, Record], dict[str, Record], list[Record]]:
        snapshot = baseline_snapshot()
        requisitions = cast(dict[str, Record], snapshot["requisitions"])
        candidates = cast(dict[str, Record], snapshot["candidates"])

        for req_id, patch in _as_dict(overlay.get("requisition_overrides")).items():
            if req_id in requisitions and isinstance(patch, dict):
                requisitions[req_id].update(deepcopy(cast(Record, patch)))

        for cand_id, patch in _as_dict(overlay.get("candidate_overrides")).items():
            if cand_id in candidates and isinstance(patch, dict):
                candidates[cand_id].update(deepcopy(cast(Record, patch)))

        issued_offers = deepcopy(_as_list(overlay.get("issued_offers")))
        return requisitions, candidates, issued_offers

    def list_open_requisitions(
        self, *, department_id: str = "ALL", status: str = "open"
    ) -> dict[str, object]:
        """查询在招或全部岗位需求、薪资带宽与剩余编制 HC。"""
        norm_dept = department_id.strip() or "ALL"
        if norm_dept != "ALL" and norm_dept not in DEPARTMENT_NAMES:
            raise ValueError(f"department_not_found: 部门编号 {norm_dept!r} 不存在。")
        norm_status = status.strip().lower() if status and status.strip() else "open"

        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            requisitions, _, _ = self._build_merged_state_unlocked(overlay)

        matched: list[Record] = []
        for req in requisitions.values():
            if norm_dept != "ALL" and str(req.get("department_id")) != norm_dept:
                continue
            if norm_status != "all" and str(req.get("status", "")).lower() != norm_status:
                continue
            matched.append(req)

        return {
            "company_name": COMPANY_NAME,
            "baseline_date": BASELINE_DATE,
            "department_id": norm_dept,
            "status_filter": norm_status,
            "count": len(matched),
            "requisitions": matched,
        }

    def list_candidates(
        self,
        *,
        req_id: str | None = None,
        department_id: str | None = None,
        stage: str | None = None,
    ) -> dict[str, object]:
        """查询候选人清单（支持按岗位编号、部门与招聘阶段筛选）。"""
        norm_req = req_id.strip().upper() if req_id and req_id.strip() else None
        norm_dept = department_id.strip() if department_id and department_id.strip() else None
        norm_stage = stage.strip().lower() if stage and stage.strip() else None
        if norm_dept is not None and norm_dept not in DEPARTMENT_NAMES:
            raise ValueError(f"department_not_found: 部门编号 {norm_dept!r} 不存在。")

        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            _, candidates, _ = self._build_merged_state_unlocked(overlay)

        matched: list[Record] = []
        for cand in candidates.values():
            if norm_req is not None and str(cand.get("req_id", "")).upper() != norm_req:
                continue
            if norm_dept is not None and str(cand.get("department_id")) != norm_dept:
                continue
            if norm_stage is not None and str(cand.get("stage", "")).lower() != norm_stage:
                continue
            matched.append(cand)

        return {
            "company_name": COMPANY_NAME,
            "baseline_date": BASELINE_DATE,
            "count": len(matched),
            "candidates": matched,
        }

    def get_candidate_detail(self, *, candidate_id: str) -> dict[str, object]:
        """获取指定候选人的面试评语、期望薪资、背调报告与 Offer 状态详情。"""
        norm_id = candidate_id.strip().upper()
        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            requisitions, candidates, _ = self._build_merged_state_unlocked(overlay)

        cand = candidates.get(norm_id)
        if cand is None:
            raise ValueError(f"candidate_not_found: 未找到候选人 {norm_id!r}。")
        req = requisitions.get(str(cand.get("req_id")))
        return {
            "company_name": COMPANY_NAME,
            "baseline_date": BASELINE_DATE,
            "candidate": cand,
            "requisition": req,
        }

    def trigger_background_check(
        self, *, candidate_id: str, package_level: str, operator_no: str
    ) -> dict[str, object]:
        """HR 专属：对已签背调授权的候选人发起第三方背调，并落盘核验结果（红灯/绿灯）。"""
        norm_id = candidate_id.strip().upper()
        norm_pkg = package_level.strip().lower()
        norm_op = operator_no.strip().upper()
        if norm_pkg not in VALID_PACKAGE_LEVELS:
            raise ValueError(
                f"background_check_package_invalid: 不支持的背调套餐 {package_level!r}，"
                "仅支持 standard / executive。"
            )
        if norm_op not in ACTIVE_OPERATORS:
            raise ValueError(f"operator_invalid: 操作人 {norm_op!r} 不存在或无操作资格。")

        with self.locked(exclusive=True):
            overlay = self.read_overlay_unlocked()
            _, candidates, _ = self._build_merged_state_unlocked(overlay)

            cand = candidates.get(norm_id)
            if cand is None:
                raise ValueError(f"candidate_not_found: 未找到候选人 {norm_id!r}。")
            if not bool(cand.get("candidate_consent")):
                raise ValueError(
                    f"consent_required: 候选人 {cand['name']}（{norm_id}）尚未签署书面背调授权同意书，"
                    "依据个人信息保护合规要求禁止发起第三方背调。"
                )

            existing_status = str(cand.get("background_check_status", "not_started"))
            if existing_status in {"passed", "red_flag"}:
                return {
                    "candidate_id": norm_id,
                    "candidate_name": cand["name"],
                    "already_completed": True,
                    "background_check_status": existing_status,
                    "report": cand.get("background_check_report"),
                }

            seq = _as_int(overlay.get("next_bgc_seq"), 3001)
            overlay["next_bgc_seq"] = seq + 1
            report_id = f"BGC-2026-{seq}"
            fixture = BACKGROUND_CHECK_OUTCOMES.get(
                norm_id,
                {
                    "status": "passed",
                    "findings": [],
                    "summary": "学历、工作履历及竞业限制核验全部通过（绿灯）",
                },
            )
            bgc_status = str(fixture["status"])
            now_ts = now_iso()
            report: Record = {
                "report_id": report_id,
                "package_level": norm_pkg,
                "status": bgc_status,
                "findings": deepcopy(fixture["findings"]),
                "summary": fixture["summary"],
                "operator_no": norm_op,
                "operator_name": ACTIVE_OPERATORS[norm_op],
                "completed_at": now_ts,
            }

            cand_overrides = _as_dict(overlay.get("candidate_overrides"))
            patch = _as_dict(cand_overrides.get(norm_id))
            patch["background_check_status"] = bgc_status
            patch["background_check_report"] = report
            cand_overrides[norm_id] = patch
            overlay["candidate_overrides"] = cand_overrides
            self.write_overlay_unlocked(overlay)

        return {
            "candidate_id": norm_id,
            "candidate_name": cand["name"],
            "already_completed": False,
            "background_check_status": bgc_status,
            "report": report,
        }

    def issue_offer(
        self,
        *,
        candidate_id: str,
        req_id: str,
        monthly_salary_cny: float,
        probation_months: int,
        start_date: str,
        operator_no: str,
        exception_approval_code: str = "",
    ) -> dict[str, object]:
        """HR 专属：校验编制 HC、背调结论与薪资带宽/特批码后签发正式 Offer，并原子扣减 HC。"""
        norm_cand = candidate_id.strip().upper()
        norm_req = req_id.strip().upper()
        norm_op = operator_no.strip().upper()
        norm_exc = exception_approval_code.strip().upper()
        parsed_start = parse_iso_date(start_date, "start_date")

        if isinstance(monthly_salary_cny, bool) or not math.isfinite(monthly_salary_cny) or monthly_salary_cny <= 0:
            raise ValueError(f"offer_salary_invalid: 月薪须大于 0（收到 {monthly_salary_cny}）。")
        if isinstance(probation_months, bool) or probation_months not in VALID_PROBATION_MONTHS:
            raise ValueError(
                f"probation_months_invalid: 试用期仅允许 1/2/3/6 个月（收到 {probation_months}）。"
            )
        if norm_op not in ACTIVE_OPERATORS:
            raise ValueError(f"operator_invalid: 操作人 {norm_op!r} 不存在或无操作资格。")

        salary = round(float(monthly_salary_cny), 2)

        with self.locked(exclusive=True):
            overlay = self.read_overlay_unlocked()
            requisitions, candidates, issued_offers = self._build_merged_state_unlocked(overlay)

            cand = candidates.get(norm_cand)
            if cand is None:
                raise ValueError(f"candidate_not_found: 未找到候选人 {norm_cand!r}。")
            req = requisitions.get(norm_req)
            if req is None:
                raise ValueError(f"requisition_not_found: 未找到招聘需求 {norm_req!r}。")
            if str(cand.get("req_id", "")).upper() != norm_req:
                raise ValueError(
                    f"requisition_candidate_mismatch: 候选人 {norm_cand} 应聘岗位为 {cand.get('req_id')}，"
                    f"与传入 {norm_req} 不一致。"
                )

            stage = str(cand.get("stage", ""))
            if stage == "offer_declined":
                raise ValueError(
                    f"offer_already_declined: 候选人 {cand['name']}（{norm_cand}）已拒绝历史 Offer，"
                    "禁止重复签发。"
                )
            if stage == "offer_issued" or cand.get("offer_code"):
                raise ValueError(
                    f"offer_already_issued: 候选人 {cand['name']}（{norm_cand}）已持有有效 Offer "
                    f"({cand.get('offer_code')})。"
                )

            rem_hc = _as_int(req.get("headcount_remaining"), 0)
            if rem_hc <= 0 or str(req.get("status")) != "open":
                raise ValueError(
                    f"headcount_exhausted: 岗位 {norm_req}（{req['job_title']}）剩余编制 HC 为 0，"
                    "禁止超编签发 Offer。"
                )

            bgc_status = str(cand.get("background_check_status", "not_started"))
            if bgc_status == "red_flag":
                raise ValueError(
                    f"background_check_red_flag_blocked: 候选人 {cand['name']}（{norm_cand}）"
                    "背调命中红灯风险项，依据 XC-HR-2026-010 严禁签发 Offer。"
                )
            if bgc_status != "passed":
                raise ValueError(
                    f"background_check_not_passed: 候选人 {cand['name']}（{norm_cand}）"
                    f"当前背调状态为 {bgc_status}，须完成背调且为绿灯 passed 后方可签发 Offer。"
                )

            band_min = _as_float(req.get("salary_band_min_cny"))
            band_max = _as_float(req.get("salary_band_max_cny"))
            if salary < band_min:
                raise ValueError(
                    f"salary_below_band: 拟定月薪 {salary:,.2f} 元低于岗位 {norm_req} 带宽下限 {band_min:,.2f} 元。"
                )
            if salary > band_max:
                if not norm_exc or EXCEPTION_CODE_PATTERN.fullmatch(norm_exc) is None:
                    raise ValueError(
                        f"salary_above_band_requires_exception: 拟定月薪 {salary:,.2f} 元超出岗位 {norm_req} "
                        f"带宽上限 {band_max:,.2f} 元，须提供有效薪酬特批码（格式 COMP-EXC-YYYY-NNNN）。"
                    )

            seq = _as_int(overlay.get("next_offer_seq"), 3001)
            overlay["next_offer_seq"] = seq + 1
            offer_code = f"OFFER-2026-{seq}"
            now_ts = now_iso()

            new_hc = rem_hc - 1
            req_overrides = _as_dict(overlay.get("requisition_overrides"))
            req_patch = _as_dict(req_overrides.get(norm_req))
            req_patch["headcount_remaining"] = new_hc
            if new_hc == 0:
                req_patch["status"] = "filled"
            req_overrides[norm_req] = req_patch
            overlay["requisition_overrides"] = req_overrides

            cand_overrides = _as_dict(overlay.get("candidate_overrides"))
            cand_patch = _as_dict(cand_overrides.get(norm_cand))
            cand_patch["stage"] = "offer_issued"
            cand_patch["offer_code"] = offer_code
            cand_overrides[norm_cand] = cand_patch
            overlay["candidate_overrides"] = cand_overrides

            offer_record: Record = {
                "offer_code": offer_code,
                "candidate_id": norm_cand,
                "candidate_name": cand["name"],
                "req_id": norm_req,
                "department_id": req["department_id"],
                "department_name": req["department_name"],
                "job_title": req["job_title"],
                "level": req["level"],
                "monthly_salary_cny": salary,
                "probation_months": probation_months,
                "start_date": parsed_start.isoformat(),
                "mentor_no": req["default_mentor_no"],
                "laptop_model": req["default_laptop_model"],
                "exception_approval_code": norm_exc or None,
                "operator_no": norm_op,
                "operator_name": ACTIVE_OPERATORS[norm_op],
                "issued_at": now_ts,
                "status": "issued",
            }
            issued_offers.append(offer_record)
            overlay["issued_offers"] = issued_offers
            self.write_overlay_unlocked(overlay)

        return {
            **offer_record,
            "headcount_remaining_after": new_hc,
            "requisition_status_after": "filled" if new_hc == 0 else "open",
            "next_step_hint": "可直接使用此 offer_code 调用 hroa_initiate_onboarding 发起入职建档。",
        }
