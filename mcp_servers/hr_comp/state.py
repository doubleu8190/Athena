"""星辰智联薪酬、考勤与社保模拟 MCP Server 并发安全状态仓储。"""

from __future__ import annotations

import math
import re
from copy import deepcopy
from pathlib import Path
from typing import cast

from mcp_servers.common import LockedOverlayStore, now_iso, parse_iso_date
from mcp_servers.hr_comp.data import (
    ACTIVE_OPERATORS,
    BASELINE_DATE_BY_MONTH,
    CITY_ALIASES,
    CITY_INSURANCE_RULES,
    COMPANY_NAME,
    DEPARTMENT_NAMES,
    MONTHLY_PAYROLL_DAYS,
    SUPPORTED_MONTHS,
    Record,
    baseline_snapshot,
)

MONTH_PATTERN = re.compile(r"^[0-9]{4}-(0[1-9]|1[0-2])$")
VALID_SEPARATION_TYPES = frozenset(
    {"voluntary", "mutual_agreement", "employer_without_cause", "illegal_termination"}
)
VALID_SS_ACTIONS = frozenset({"enroll", "terminate"})


def _empty_overlay() -> dict[str, object]:
    return {
        "schema_version": 1,
        "next_batch_seq": 4001,
        "next_ss_seq": 4001,
        "social_security_overrides": {},
        "payroll_batches": [],
        "social_security_changes": [],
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


def _validate_month(month: str) -> str:
    norm = month.strip()
    if MONTH_PATTERN.fullmatch(norm) is None:
        raise ValueError(f"month_invalid: 月份格式须为 YYYY-MM（收到 {month!r}）。")
    if norm not in SUPPORTED_MONTHS:
        raise ValueError(
            f"month_unsupported: 当前仅支持查询 {', '.join(SUPPORTED_MONTHS)} 月份数据（收到 {norm!r}）。"
        )
    return norm


def _validate_department(department_id: str) -> str:
    norm = department_id.strip() or "ALL"
    if norm != "ALL" and norm not in DEPARTMENT_NAMES:
        raise ValueError(f"department_not_found: 部门编号 {norm!r} 不存在。")
    return norm


def _estimate_iit(taxable_income: float) -> float:
    """简化月度预扣个税试算（5000 元起征点 + 现行月度速算表）。"""
    taxable = max(0.0, taxable_income - 5000.0)
    if taxable <= 0:
        return 0.0
    brackets = (
        (3000.0, 0.03, 0.0),
        (12000.0, 0.10, 210.0),
        (25000.0, 0.20, 1410.0),
        (35000.0, 0.25, 2660.0),
        (55000.0, 0.30, 4410.0),
        (80000.0, 0.35, 7160.0),
        (float("inf"), 0.45, 15160.0),
    )
    for upper, rate, quick in brackets:
        if taxable <= upper:
            return round(taxable * rate - quick, 2)
    return 0.0


class HrCompStateStore(LockedOverlayStore):
    """薪酬、考勤与社保并发安全状态仓储。"""

    def __init__(self, state_path: Path) -> None:
        super().__init__(state_path, _empty_overlay, "hr_comp_state_corrupted")

    def reset(self) -> dict[str, object]:
        return super().reset_state(baseline_date=BASELINE_DATE_BY_MONTH["2026-12"])

    def _build_month_view_unlocked(
        self, overlay: dict[str, object], *, month: str
    ) -> tuple[dict[str, Record], dict[str, Record], dict[str, Record]]:
        snapshot = baseline_snapshot()
        employees = cast(dict[str, Record], snapshot["employees"])
        if month == "2026-12":
            dec_patches = _as_dict(snapshot.get("december_patches"))
            for emp_no, patch in dec_patches.items():
                if emp_no in employees and isinstance(patch, dict):
                    employees[emp_no].update(deepcopy(cast(Record, patch)))

        ss_overrides = _as_dict(overlay.get("social_security_overrides"))
        for emp_no, patch in ss_overrides.items():
            if emp_no in employees and isinstance(patch, dict):
                employees[emp_no].update(deepcopy(cast(Record, patch)))

        att_overrides = _as_dict(_as_dict(snapshot.get("attendance_overrides")).get(month))
        rules = cast(dict[str, Record], snapshot["city_insurance_rules"])
        return employees, att_overrides, rules

    def get_monthly_attendance(
        self,
        *,
        month: str = "2026-12",
        department_id: str = "ALL",
        employee_no: str | None = None,
    ) -> dict[str, object]:
        """查询月度考勤出勤、带薪/无薪休假及异常说明。"""
        norm_month = _validate_month(month)
        norm_dept = _validate_department(department_id)
        norm_emp = employee_no.strip().upper() if employee_no and employee_no.strip() else None

        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            employees, att_overrides, _ = self._build_month_view_unlocked(overlay, month=norm_month)

        if norm_emp is not None and norm_emp not in employees:
            raise ValueError(f"employee_not_found: 未找到工号 {norm_emp}。")

        default_workdays = 23.0 if norm_month == "2026-12" else 21.0
        records: list[Record] = []
        for emp_no, emp in employees.items():
            if norm_emp is not None and emp_no != norm_emp:
                continue
            if norm_dept != "ALL" and str(emp.get("department_id")) != norm_dept:
                continue
            ov = _as_dict(att_overrides.get(emp_no))
            scheduled = _as_float(ov.get("scheduled_workdays"), default_workdays)
            actual = _as_float(ov.get("actual_workdays"), scheduled)
            records.append(
                {
                    "employee_no": emp_no,
                    "name": emp["name"],
                    "department_id": emp["department_id"],
                    "department_name": emp["department_name"],
                    "employment_status": emp["employment_status"],
                    "work_city": emp["work_city"],
                    "scheduled_workdays": scheduled,
                    "actual_workdays": actual,
                    "paid_annual_leave_days": _as_float(ov.get("paid_annual_leave_days"), 0.0),
                    "paid_sick_leave_days": _as_float(ov.get("paid_sick_leave_days"), 0.0),
                    "comp_off_days": _as_float(ov.get("comp_off_days"), 0.0),
                    "unpaid_personal_leave_days": _as_float(
                        ov.get("unpaid_personal_leave_days"), 0.0
                    ),
                    "notes": ov.get("notes") or emp.get("notes") or "正常全勤",
                }
            )

        return {
            "company_name": COMPANY_NAME,
            "month": norm_month,
            "baseline_date": BASELINE_DATE_BY_MONTH[norm_month],
            "monthly_payroll_days": MONTHLY_PAYROLL_DAYS,
            "department_id": norm_dept,
            "count": len(records),
            "records": records,
        }

    def get_salary_structure(
        self,
        *,
        employee_no: str | None = None,
        department_id: str = "ALL",
        month: str = "2026-12",
    ) -> dict[str, object]:
        """查询员工薪酬结构、分段晋升计薪、三地社保公积金扣款与预估实发工资。"""
        norm_month = _validate_month(month)
        norm_dept = _validate_department(department_id)
        norm_emp = employee_no.strip().upper() if employee_no and employee_no.strip() else None

        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            employees, att_overrides, rules = self._build_month_view_unlocked(
                overlay, month=norm_month
            )

        if norm_emp is not None and norm_emp not in employees:
            raise ValueError(f"employee_not_found: 未找到工号 {norm_emp}。")

        items: list[Record] = []
        total_gross = 0.0
        total_net = 0.0
        for emp_no, emp in employees.items():
            if norm_emp is not None and emp_no != norm_emp:
                continue
            if norm_dept != "ALL" and str(emp.get("department_id")) != norm_dept:
                continue

            status = str(emp.get("employment_status"))
            full_base = _as_float(emp.get("full_base_salary"))
            ratio = _as_float(emp.get("probation_ratio"), 1.0)
            ov = _as_dict(att_overrides.get(emp_no))
            unpaid_days = _as_float(ov.get("unpaid_personal_leave_days"), 0.0)
            daily_rate = round(full_base * ratio / MONTHLY_PAYROLL_DAYS, 2)
            unpaid_deduction = round(unpaid_days * daily_rate, 2)

            if status in {"preboarding", "resigned"}:
                effective_base = 0.0
                meal = 0.0
                gross = 0.0
                ss_emp = 0.0
                hf_emp = 0.0
                iit = 0.0
                net = 0.0
            else:
                segments = emp.get("salary_segments")
                if bool(emp.get("is_mid_month_promotion")) and isinstance(segments, list):
                    effective_base = round(
                        sum(_as_float(_as_dict(seg).get("segment_pay_cny")) for seg in segments), 2
                    )
                elif status == "offboarding" and norm_month == "2026-12":
                    actual_days = _as_float(ov.get("actual_workdays"), 7.0)
                    effective_base = round(actual_days * daily_rate, 2)
                else:
                    effective_base = round(full_base * ratio, 2)

                meal = _as_float(emp.get("meal_allowance"))
                gross = round(max(0.0, effective_base + meal - unpaid_deduction), 2)
                city = str(emp.get("work_city", "上海张江"))
                rule = _as_dict(rules.get(city, CITY_INSURANCE_RULES["上海张江"]))
                ss_base = _as_float(emp.get("social_security_base"))
                hf_base = _as_float(emp.get("housing_fund_base"))
                ss_rate = (
                    _as_float(rule.get("pension_rate"))
                    + _as_float(rule.get("medical_rate"))
                    + _as_float(rule.get("unemployment_rate"))
                )
                ss_emp = round(ss_base * ss_rate + _as_float(rule.get("medical_fixed_cny")), 2)
                hf_emp = round(hf_base * _as_float(rule.get("housing_fund_rate")), 2)
                taxable_base = max(0.0, gross - ss_emp - hf_emp)
                iit = _estimate_iit(taxable_base)
                net = round(max(0.0, gross - ss_emp - hf_emp - iit), 2)

            total_gross = round(total_gross + gross, 2)
            total_net = round(total_net + net, 2)
            items.append(
                {
                    "employee_no": emp_no,
                    "name": emp["name"],
                    "department_id": emp["department_id"],
                    "department_name": emp["department_name"],
                    "level": emp["level"],
                    "employment_status": status,
                    "work_city": emp["work_city"],
                    "monthly_base_salary": full_base,
                    "probation_pay_ratio": ratio,
                    "effective_base_salary": effective_base,
                    "meal_allowance": meal,
                    "unpaid_leave_deduction_cny": unpaid_deduction,
                    "gross_salary_cny": gross,
                    "social_security_base": _as_float(emp.get("social_security_base")),
                    "housing_fund_base": _as_float(emp.get("housing_fund_base")),
                    "social_security_employee_deduction_cny": ss_emp,
                    "housing_fund_employee_deduction_cny": hf_emp,
                    "estimated_iit_cny": iit,
                    "net_salary_cny": net,
                    "social_security_status": emp.get("social_security_status"),
                    "is_mid_month_promotion": bool(emp.get("is_mid_month_promotion", False)),
                    "salary_segments": emp.get("salary_segments", []),
                    "notes": emp.get("notes", ""),
                }
            )

        return {
            "company_name": COMPANY_NAME,
            "month": norm_month,
            "baseline_date": BASELINE_DATE_BY_MONTH[norm_month],
            "department_id": norm_dept,
            "city_insurance_rules": CITY_INSURANCE_RULES,
            "count": len(items),
            "summary": {
                "total_gross_cny": total_gross,
                "total_net_cny": total_net,
            },
            "items": items,
        }

    def calculate_severance_and_final_pay(
        self,
        *,
        employee_no: str,
        separation_type: str,
        last_working_day: str,
        include_unused_annual_leave: bool = True,
    ) -> dict[str, object]:
        """精确核算离职当月出勤工资、未休法定年假 300% 折算、经济补偿金 N/N+1/2N 与备用金风险警示。"""
        norm_emp = employee_no.strip().upper()
        norm_sep = separation_type.strip().lower()
        parsed_lwd = parse_iso_date(last_working_day, "last_working_day")
        if norm_sep not in VALID_SEPARATION_TYPES:
            raise ValueError(
                f"separation_type_invalid: 不支持的离职结算类型 {separation_type!r}，"
                "仅支持 voluntary / mutual_agreement / employer_without_cause / illegal_termination。"
            )

        with self.locked(exclusive=False):
            overlay = self.read_overlay_unlocked()
            employees, att_overrides, _ = self._build_month_view_unlocked(overlay, month="2026-12")

        emp = employees.get(norm_emp)
        if emp is None:
            raise ValueError(f"employee_not_found: 未找到工号 {norm_emp}。")
        if str(emp.get("employment_status")) == "preboarding":
            raise ValueError(
                f"employee_not_onboarded: 员工 {norm_emp}（{emp['name']}）尚未入职，无法核算离职终算。"
            )

        hire_date = parse_iso_date(str(emp["hire_date"]), "hire_date")
        if parsed_lwd < hire_date:
            raise ValueError("last_working_day_before_hire_date: 最后工作日不得早于入职日期。")

        full_base = _as_float(emp.get("full_base_salary"))
        daily_wage = round(full_base / MONTHLY_PAYROLL_DAYS, 2)

        # 按《劳动合同法》第 47 条计算工龄折算月数 N（每满一年 1 个月，6个月以上不满1年按1年，不满6个月按0.5个月）
        total_days = (parsed_lwd - hire_date).days
        full_years = total_days // 365
        rem_days = total_days % 365
        tenure_n = float(full_years) + (1.0 if rem_days >= 183 else 0.5)

        multiplier_map = {
            "voluntary": 0.0,
            "mutual_agreement": tenure_n,
            "employer_without_cause": tenure_n + 1.0,
            "illegal_termination": tenure_n * 2.0,
        }
        severance_months = multiplier_map[norm_sep]
        severance_cny = round(severance_months * full_base, 2)

        ov = _as_dict(att_overrides.get(norm_emp))
        actual_workdays = _as_float(ov.get("actual_workdays"), 7.0 if norm_emp == "XC1003" else 10.0)
        attendance_pay = round(actual_workdays * daily_wage, 2)

        unused_days = _as_float(emp.get("unused_statutory_annual_days"))
        annual_comp = (
            round(unused_days * daily_wage * 3.0, 2) if include_unused_annual_leave else 0.0
        )

        advance_cny = _as_float(emp.get("unreconciled_advance_cny"))
        advance_id = emp.get("advance_id")
        total_gross = round(attendance_pay + annual_comp + severance_cny, 2)
        net_after_advance = round(total_gross - advance_cny, 2)

        warnings: list[str] = []
        if advance_cny > 0:
            warnings.append(
                f"存在未核销财务备用金 {advance_cny:,.2f} 元（{advance_id}），须核销冲账或退回后方可开具离职证明。"
            )
        if str(emp.get("social_security_status")) == "pending_termination":
            warnings.append("须同步发起 2026-12 社保停保减员申报（comp_submit_social_security_change）。")

        return {
            "employee_no": norm_emp,
            "employee_name": emp["name"],
            "department_id": emp["department_id"],
            "department_name": emp["department_name"],
            "separation_type": norm_sep,
            "hire_date": hire_date.isoformat(),
            "last_working_day": parsed_lwd.isoformat(),
            "monthly_base_salary": full_base,
            "daily_wage_cny": daily_wage,
            "actual_workdays_in_final_month": actual_workdays,
            "attendance_pay_cny": attendance_pay,
            "unused_statutory_annual_days": unused_days,
            "unused_annual_leave_compensation_cny": annual_comp,
            "severance_tenure_n": tenure_n,
            "severance_months": severance_months,
            "severance_cny": severance_cny,
            "total_final_pay_gross_cny": total_gross,
            "unreconciled_advance_id": advance_id,
            "unreconciled_advance_cny": advance_cny,
            "net_after_advance_offset_cny": net_after_advance,
            "warnings": warnings,
        }

    def submit_payroll_batch(
        self,
        *,
        month: str,
        department_id: str,
        employee_count: int,
        total_gross_cny: float,
        total_net_cny: float,
        audit_summary: str,
        operator_no: str,
    ) -> dict[str, object]:
        """HR 专属：校验审计摘要与汇总金额后提交月度发薪批次（防同月同部门重复提交）。"""
        norm_month = _validate_month(month)
        norm_dept = _validate_department(department_id)
        norm_op = operator_no.strip().upper()
        norm_summary = audit_summary.strip()

        if isinstance(employee_count, bool) or employee_count <= 0:
            raise ValueError(f"payroll_employee_count_invalid: 计薪人数须大于 0（收到 {employee_count}）。")
        if (
            isinstance(total_gross_cny, bool)
            or not math.isfinite(total_gross_cny)
            or total_gross_cny <= 0
            or isinstance(total_net_cny, bool)
            or not math.isfinite(total_net_cny)
            or total_net_cny <= 0
            or total_net_cny > total_gross_cny
        ):
            raise ValueError("payroll_amounts_invalid: 应发与实发总额须为正数且实发不得大于应发。")
        if not norm_summary:
            raise ValueError("audit_summary_required: 发薪前合规审计摘要不能为空。")
        if norm_op not in ACTIVE_OPERATORS:
            raise ValueError(f"operator_invalid: 操作人 {norm_op!r} 不存在或无操作资格。")

        with self.locked(exclusive=True):
            overlay = self.read_overlay_unlocked()
            batches = _as_list(overlay.get("payroll_batches"))
            for existing in batches:
                if (
                    str(existing.get("month")) == norm_month
                    and str(existing.get("department_id")) == norm_dept
                ):
                    raise ValueError(
                        f"payroll_batch_already_submitted: {norm_month} 部门 {norm_dept} "
                        f"发薪批次（{existing['batch_id']}）已提交，严禁重复发放。"
                    )

            seq = _as_int(overlay.get("next_batch_seq"), 4001)
            overlay["next_batch_seq"] = seq + 1
            batch_id = f"PAY-{norm_month}-{seq}"
            now_ts = now_iso()

            record: Record = {
                "batch_id": batch_id,
                "month": norm_month,
                "department_id": norm_dept,
                "department_name": "全公司" if norm_dept == "ALL" else DEPARTMENT_NAMES[norm_dept],
                "employee_count": employee_count,
                "total_gross_cny": round(float(total_gross_cny), 2),
                "total_net_cny": round(float(total_net_cny), 2),
                "audit_summary": norm_summary,
                "operator_no": norm_op,
                "operator_name": ACTIVE_OPERATORS[norm_op],
                "status": "submitted_for_bank_disbursement",
                "submitted_at": now_ts,
            }
            batches.append(record)
            overlay["payroll_batches"] = batches
            self.write_overlay_unlocked(overlay)

        return record

    def submit_social_security_change(
        self,
        *,
        employee_no: str,
        employee_name: str,
        action_type: str,
        effective_month: str,
        city: str,
        base_cny: float,
        operator_no: str,
    ) -> dict[str, object]:
        """HR 专属：提交社保公积金增员/减员申报（拦截已停保重复减员及未入职减员）。"""
        norm_emp = employee_no.strip().upper()
        norm_action = action_type.strip().lower()
        norm_month = effective_month.strip()
        norm_city = CITY_ALIASES.get(city.strip(), "")
        norm_op = operator_no.strip().upper()

        if norm_action not in VALID_SS_ACTIONS:
            raise ValueError(
                f"social_security_action_invalid: 不支持的社保申报动作 {action_type!r}，"
                "仅允许 enroll / terminate。"
            )
        if MONTH_PATTERN.fullmatch(norm_month) is None:
            raise ValueError(f"effective_month_invalid: 生效月份须为 YYYY-MM（收到 {effective_month!r}）。")
        if not norm_city:
            raise ValueError(
                f"city_unsupported: 暂不支持参保城市 {city!r}，仅支持 上海张江/北京/成都。"
            )
        if isinstance(base_cny, bool) or not math.isfinite(base_cny) or base_cny <= 0:
            raise ValueError(f"social_security_base_invalid: 社保基数须大于 0（收到 {base_cny}）。")
        if norm_op not in ACTIVE_OPERATORS:
            raise ValueError(f"operator_invalid: 操作人 {norm_op!r} 不存在或无操作资格。")

        normalized_base = round(float(base_cny), 2)

        with self.locked(exclusive=True):
            overlay = self.read_overlay_unlocked()
            employees, _, _ = self._build_month_view_unlocked(overlay, month="2026-12")
            emp = employees.get(norm_emp)
            if emp is None:
                raise ValueError(f"employee_not_found: 未找到工号 {norm_emp}。")

            emp_status = str(emp.get("employment_status"))
            ss_status = str(emp.get("social_security_status"))
            actual_name = str(emp.get("name"))

            if norm_action == "terminate":
                if emp_status == "resigned" or ss_status == "terminated":
                    raise ValueError(
                        f"social_security_already_terminated: 员工 {norm_emp}（{actual_name}）"
                        "已完成社保停保减员，禁止重复申报。"
                    )
                if emp_status == "preboarding":
                    raise ValueError(
                        f"employee_not_onboarded_cannot_terminate: 员工 {norm_emp}（{actual_name}）"
                        "尚未入职参保，禁止提交减员。"
                    )
                new_ss_status = "terminated"
            else:
                if emp_status == "resigned":
                    raise ValueError(
                        f"employee_already_resigned: 员工 {norm_emp}（{actual_name}）已离职停用，禁止增员。"
                    )
                if ss_status == "active":
                    raise ValueError(
                        f"social_security_already_enrolled: 员工 {norm_emp}（{actual_name}）"
                        "已在正常参保中，禁止重复增员。"
                    )
                new_ss_status = "active"

            seq = _as_int(overlay.get("next_ss_seq"), 4001)
            overlay["next_ss_seq"] = seq + 1
            ticket_id = f"SS-2026-{seq}"
            now_ts = now_iso()

            ss_overrides = _as_dict(overlay.get("social_security_overrides"))
            ss_overrides[norm_emp] = {
                "social_security_status": new_ss_status,
                "social_security_base": normalized_base,
                "work_city": norm_city,
            }
            overlay["social_security_overrides"] = ss_overrides

            record: Record = {
                "ticket_id": ticket_id,
                "employee_no": norm_emp,
                "employee_name": employee_name.strip() or actual_name,
                "action_type": norm_action,
                "effective_month": norm_month,
                "city": norm_city,
                "base_cny": normalized_base,
                "previous_ss_status": ss_status,
                "new_ss_status": new_ss_status,
                "operator_no": norm_op,
                "operator_name": ACTIVE_OPERATORS[norm_op],
                "status": "submitted",
                "submitted_at": now_ts,
            }
            changes = _as_list(overlay.get("social_security_changes"))
            changes.append(record)
            overlay["social_security_changes"] = changes
            self.write_overlay_unlocked(overlay)

        return record
