"""企业薪酬只读核查系统枚举常量定义。"""

from __future__ import annotations

ROLES: tuple[str, ...] = (
    "PAYROLL_SPECIALIST",
    "PAYROLL_AUDITOR",
    "FINANCE_REVIEWER",
    "INTERNAL_AUDITOR",
    "CFO",
    "HRD",
    "HRBP",
    "DEPT_MANAGER",
    "EMPLOYEE",
)

AUDIT_ALLOWED_ROLES: frozenset[str] = frozenset(
    {
        "PAYROLL_SPECIALIST",
        "PAYROLL_AUDITOR",
        "FINANCE_REVIEWER",
        "INTERNAL_AUDITOR",
    }
)

DETAIL_ALLOWED_ROLES: frozenset[str] = frozenset(
    {
        "PAYROLL_SPECIALIST",
        "PAYROLL_AUDITOR",
        "INTERNAL_AUDITOR",
    }
)

COMP_ANALYTICS_ALLOWED_ROLES: frozenset[str] = frozenset(
    {
        "CFO",
        "HRD",
        "HRBP",
        "INTERNAL_AUDITOR",
        "PAYROLL_AUDITOR",
    }
)

COMP_AUDIT_SENSITIVE_ROLES: frozenset[str] = frozenset(
    {
        "CFO",
        "HRD",
        "INTERNAL_AUDITOR",
        "PAYROLL_AUDITOR",
    }
)

RUN_TYPES: tuple[str, ...] = ("REGULAR", "OFF_CYCLE", "BONUS")

RUN_STATUSES: tuple[str, ...] = (
    "DRAFT",
    "CALCULATED",
    "AUDITED",
    "APPROVED",
    "LOCKED",
    "PAID",
    "ARCHIVED",
)

ITEM_CATEGORIES: tuple[str, ...] = (
    "EARNING",
    "DEDUCTION",
    "TAX",
    "BENEFIT",
    "EMPLOYER_CONTRIBUTION",
)

SOURCE_TYPES: tuple[str, ...] = (
    "BASE_CONTRACT",
    "ATTENDANCE",
    "PERFORMANCE",
    "MANUAL_ADJUSTMENT",
    "STATUTORY_ENGINE",
)

NET_PAY_STATUSES: tuple[str, ...] = ("NORMAL", "ZERO", "NEGATIVE", "HELD")

ALERT_SEVERITIES: tuple[str, ...] = ("HIGH", "MEDIUM", "LOW")

ALERT_SCOPE_TYPES: tuple[str, ...] = ("RUN", "DEPARTMENT", "EMPLOYEE")

ALERT_STATUSES: tuple[str, ...] = ("OPEN", "EXPLAINED", "RESOLVED")

ALERT_RULE_CODES: tuple[str, ...] = (
    "NEGATIVE_NET_PAY",
    "TERMINATED_STILL_PAID",
    "NET_PAY_DROP_GT_20PCT",
    "GROSS_SPIKE_GT_20PCT",
    "UNAPPROVED_MANUAL_ADJ",
    "BANK_CHANGE_BEFORE_PAY",
    "DUPLICATE_PAYEE_BANK",
    "SOD_VIOLATION",
)

APPROVAL_STATUSES: tuple[str, ...] = ("PENDING", "APPROVED", "REJECTED")

SUMMARY_GROUP_BY: tuple[str, ...] = (
    "NONE",
    "DEPARTMENT",
    "ITEM_CATEGORY",
    "ITEM_CODE",
)

RANKING_METRICS: tuple[str, ...] = (
    "NET_PAY",
    "GROSS_PAY",
    "INCOME_TAX",
    "DEDUCTION",
)

RANKING_DIRECTIONS: tuple[str, ...] = ("INCREASE", "DECREASE", "BOTH")

EVIDENCE_SECTIONS: tuple[str, ...] = (
    "HR_EVENTS",
    "ATTENDANCE",
    "MANUAL_ADJ",
    "TAX_SOCIAL",
)

AUDIT_OUTCOMES: tuple[str, ...] = ("SUCCESS", "DENIED", "ERROR")

TOOL_NAMES: tuple[str, ...] = (
    "pay_list_runs_and_scopes",
    "pay_get_run_variance_summary",
    "pay_list_variance_alerts",
    "pay_get_employee_variance_ranking",
    "pay_get_employee_pay_diff_detail",
    "pay_get_employee_change_evidence",
    "pay_get_manual_adjustments_report",
    "pay_query_audit_logs",
)

MANUAL_ADJ_DOC_THRESHOLD_CENTS = 1_000_000
CONFIDENTIAL_SMALL_SAMPLE_THRESHOLD = 3
CONFIDENTIAL_POOL_CODE = "CONFIDENTIAL_POOL"
SMALL_SAMPLE_MASKED_CODE = "SMALL_SAMPLE_MASKED"

COMP_COST_GROUP_BY: tuple[str, ...] = (
    "NONE",
    "DEPARTMENT",
    "PERIOD",
    "COST_COMPONENT",
)

COMP_OT_SEV_GROUP_BY: tuple[str, ...] = ("DEPARTMENT", "PERIOD")

EXCEPTION_TYPES: tuple[str, ...] = (
    "BAND_OVERRIDE",
    "OFF_CYCLE_RAISE",
    "SEVERANCE_PACKAGE",
    "LARGE_MANUAL_ADJ",
    "RETENTION_BONUS",
)

COST_COMPONENTS: tuple[str, ...] = (
    "BASE",
    "OVERTIME",
    "BONUS",
    "SEVERANCE",
    "EMPLOYER_CONTRIBUTION",
)

COMP_TOOL_NAMES: tuple[str, ...] = (
    "comp_list_org_and_periods",
    "comp_get_labor_cost_vs_budget",
    "comp_get_cost_trend_and_drivers",
    "comp_get_pay_band_compliance",
    "comp_get_exception_and_manual_adj_audit",
    "comp_get_overtime_and_severance_analysis",
    "comp_query_compliance_audit_logs",
)
