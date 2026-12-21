"""payroll_audit Profile 8 个只读工具的入参 JSON Schema 约束。"""

from __future__ import annotations

from typing import Any

from mcp_servers.enterprise_payroll.vocab import (
    ALERT_RULE_CODES,
    ALERT_SCOPE_TYPES,
    ALERT_SEVERITIES,
    ALERT_STATUSES,
    APPROVAL_STATUSES,
    AUDIT_OUTCOMES,
    EVIDENCE_SECTIONS,
    RANKING_DIRECTIONS,
    RANKING_METRICS,
    RUN_STATUSES,
    RUN_TYPES,
    SUMMARY_GROUP_BY,
)

TOOL_PARAMETERS: dict[str, dict[str, dict[str, Any]]] = {
    "pay_list_runs_and_scopes": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "period": {"description": "计薪月份过滤，格式 YYYY-MM。"},
        "pay_group_keyword": {"description": "薪资组名称或 ID 关键词。"},
        "department_keyword": {"description": "部门名称或 ID 关键词，用于组织消歧。"},
        "run_type": {"description": "算薪批次类型。", "enum": list(RUN_TYPES)},
        "status": {"description": "算薪批次状态。", "enum": list(RUN_STATUSES)},
    },
    "pay_get_run_variance_summary": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "本期算薪批次 ID。"},
        "compare_run_id": {"description": "对比基线批次 ID，缺省使用本期 prev_run_id。"},
        "group_by": {"description": "聚合维度。", "enum": list(SUMMARY_GROUP_BY)},
        "department_id": {"description": "可选部门 ID（自动展开其子部门树）。"},
    },
    "pay_list_variance_alerts": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "算薪批次 ID。"},
        "severity": {"description": "预警严重级别。", "enum": list(ALERT_SEVERITIES)},
        "rule_code": {"description": "预警规则码。", "enum": list(ALERT_RULE_CODES)},
        "scope_type": {"description": "预警对象类型。", "enum": list(ALERT_SCOPE_TYPES)},
        "department_id": {"description": "可选部门 ID（展开子部门树）。"},
        "status": {"description": "预警处理状态。", "enum": list(ALERT_STATUSES)},
        "limit": {"description": "分页大小（1..100）。", "minimum": 1, "maximum": 100},
        "offset": {"description": "分页偏移（>=0）。", "minimum": 0},
    },
    "pay_get_employee_variance_ranking": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "算薪批次 ID。"},
        "department_id": {"description": "可选部门 ID（展开子部门树）。"},
        "metric": {"description": "波动排序指标。", "enum": list(RANKING_METRICS)},
        "direction": {"description": "波动方向过滤。", "enum": list(RANKING_DIRECTIONS)},
        "min_abs_diff_yuan": {"description": "最小绝对差额阈值（元）。"},
        "min_pct_diff": {"description": "最小环比波动百分比阈值。"},
        "limit": {"description": "分页大小（1..50）。", "minimum": 1, "maximum": 50},
        "offset": {"description": "分页偏移（>=0）。", "minimum": 0},
    },
    "pay_get_employee_pay_diff_detail": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "算薪批次 ID。"},
        "employee_ids": {
            "description": "待核查员工工号列表（1..10 个）。",
            "items": {"type": "string"},
            "minItems": 1,
            "maxItems": 10,
        },
        "only_changed": {"description": "仅返回发生变化的薪资项。"},
    },
    "pay_get_employee_change_evidence": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "算薪批次 ID。"},
        "employee_ids": {
            "description": "待核查员工工号列表（1..10 个）。",
            "items": {"type": "string"},
            "minItems": 1,
            "maxItems": 10,
        },
        "include_sections": {
            "description": "需返回的上游证据板块列表。",
            "items": {"type": "string", "enum": list(EVIDENCE_SECTIONS)},
        },
    },
    "pay_get_manual_adjustments_report": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "run_id": {"description": "算薪批次 ID。"},
        "department_id": {"description": "可选部门 ID（展开子部门树）。"},
        "approval_status": {"description": "审批状态过滤。", "enum": list(APPROVAL_STATUSES)},
        "min_abs_amount_yuan": {"description": "最小绝对金额阈值（元）。"},
        "only_compliance_issues": {"description": "仅返回存在合规标记的记录。"},
    },
    "pay_query_audit_logs": {
        "operator_id": {"description": "调用方在职员工工号。"},
        "start_at": {"description": "起始 ISO-8601 时间。"},
        "end_at": {"description": "截止 ISO-8601 时间。"},
        "entity_id": {"description": "目标实体 ID。"},
        "target_operator_id": {"description": "目标操作人工号。"},
        "outcome": {"description": "调用结果过滤。", "enum": list(AUDIT_OUTCOMES)},
        "error_code": {"description": "错误码过滤。"},
        "limit": {"description": "分页大小（1..100）。", "minimum": 1, "maximum": 100},
        "offset": {"description": "分页偏移（>=0）。", "minimum": 0},
    },
}
