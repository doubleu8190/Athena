"""payroll_audit Profile 8 个只读工具的出参 JSON Schema 定义。"""

from __future__ import annotations

from typing import Any

TOOL_OUTPUT_SCHEMAS: dict[str, dict[str, Any]] = {
    "pay_list_runs_and_scopes": {
        "type": "object",
        "properties": {
            "baseline_date": {"type": "string"},
            "pay_groups": {"type": "array"},
            "departments": {"type": "array"},
            "payroll_runs": {"type": "array"},
            "ambiguity_hints": {"type": "object"},
        },
        "required": ["baseline_date", "pay_groups", "departments", "payroll_runs", "ambiguity_hints"],
    },
    "pay_get_run_variance_summary": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "period": {"type": "string"},
            "run_type": {"type": "string"},
            "pay_group_id": {"type": "string"},
            "compare_run_id": {"anyOf": [{"type": "string"}, {"type": "null"}]},
            "has_baseline": {"type": "boolean"},
            "department_id": {"anyOf": [{"type": "string"}, {"type": "null"}]},
            "group_by": {"type": "string"},
            "summary": {"type": "object"},
            "breakdown": {"type": "array"},
        },
        "required": ["run_id", "period", "run_type", "pay_group_id", "has_baseline", "group_by", "summary", "breakdown"],
    },
    "pay_list_variance_alerts": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "severity_counts": {"type": "object"},
            "total": {"type": "integer"},
            "limit": {"type": "integer"},
            "offset": {"type": "integer"},
            "items": {"type": "array"},
        },
        "required": ["run_id", "severity_counts", "total", "limit", "offset", "items"],
    },
    "pay_get_employee_variance_ranking": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "compare_run_id": {"anyOf": [{"type": "string"}, {"type": "null"}]},
            "metric": {"type": "string"},
            "direction": {"type": "string"},
            "total": {"type": "integer"},
            "limit": {"type": "integer"},
            "offset": {"type": "integer"},
            "items": {"type": "array"},
        },
        "required": ["run_id", "metric", "direction", "total", "limit", "offset", "items"],
    },
    "pay_get_employee_pay_diff_detail": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "compare_run_id": {"anyOf": [{"type": "string"}, {"type": "null"}]},
            "employees": {"type": "array"},
        },
        "required": ["run_id", "employees"],
    },
    "pay_get_employee_change_evidence": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "period": {"type": "string"},
            "include_sections": {"type": "array"},
            "employees": {"type": "array"},
        },
        "required": ["run_id", "period", "include_sections", "employees"],
    },
    "pay_get_manual_adjustments_report": {
        "type": "object",
        "properties": {
            "run_id": {"type": "string"},
            "total_count": {"type": "integer"},
            "compliance_issue_count": {"type": "integer"},
            "total_amount_yuan": {"type": "number"},
            "items": {"type": "array"},
        },
        "required": ["run_id", "total_count", "compliance_issue_count", "total_amount_yuan", "items"],
    },
    "pay_query_audit_logs": {
        "type": "object",
        "properties": {
            "total": {"type": "integer"},
            "limit": {"type": "integer"},
            "offset": {"type": "integer"},
            "items": {"type": "array"},
        },
        "required": ["total", "limit", "offset", "items"],
    },
}
