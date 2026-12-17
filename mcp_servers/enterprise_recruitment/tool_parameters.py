"""53 个招聘 MCP 工具的参数级 Schema 覆盖（description / enum / 嵌套对象约束）。"""

from __future__ import annotations

from typing import Any

from mcp_servers.enterprise_recruitment.vocab import (
    ADVANCE_TARGET_STAGES,
    AGENCY_SETTLEMENT_ACTIONS,
    AGENCY_SETTLEMENT_STATUSES,
    AGENCY_STATUSES,
    APPLICATION_ADVANCE_ACTIONS,
    APPLICATION_STAGES,
    APPROVAL_BIZ_TYPES,
    APPROVAL_DECISION_FILTERS,
    ATTENDANCE_STATUSES,
    AUDIT_RESULT_STATUSES,
    AVAILABILITY_SLOT_ACTIONS,
    BGC_EXCEPTION_ACTIONS,
    BGC_PACKAGE_LEVELS,
    BGC_RESULT_STATUSES,
    CAMPUS_EVENT_ACTIONS,
    CAMPUS_EVENT_TYPES,
    CANDIDATE_INTERVIEW_REPLIES,
    CANDIDATE_OFFER_REPLIES,
    EVALUATION_RESULTS,
    FEEDBACK_RECOMMENDATIONS,
    HC_TYPES,
    INTERVIEW_MODES,
    INTERVIEW_ROUND_TYPES,
    INTERVIEW_SCHEDULE_ACTIONS,
    INTERVIEW_STATUSES,
    JOB_FAMILIES,
    LEVELS,
    OFFER_DRAFT_ACTIONS,
    OFFER_HANDOFF_ACTIONS,
    ONBOARDING_CONTROL_ACTIONS,
    POOL_CATEGORIES,
    PRIORITIES,
    RECRUITMENT_TYPES,
    REFERRAL_BONUS_ACTIONS,
    REFERRAL_BONUS_STATUSES,
    REQUISITION_ACTIONS,
    REQUISITION_STATUSES,
    RESUME_SCREENING_DECISIONS,
    SOURCE_CHANNELS,
    TALENT_POOL_ACTIONS,
    TOOL_NAMES,
)


def _text(description: str) -> dict[str, Any]:
    return {"description": description}


def _string_text(description: str) -> dict[str, Any]:
    return {"type": "string", "description": description}


def _enum(description: str, values: tuple[str, ...]) -> dict[str, Any]:
    return {"description": f"{description}。可选值：{' / '.join(values)}", "enum": list(values)}


def _strings(description: str) -> dict[str, Any]:
    return {"description": description, "items": {"type": "string"}}


def _rounds(description: str) -> dict[str, Any]:
    return {
        "description": f"{description}。可选值：{' / '.join(INTERVIEW_ROUND_TYPES)}",
        "items": {"type": "string", "enum": list(INTERVIEW_ROUND_TYPES)},
    }


def _fiscal_quarter(description: str) -> dict[str, Any]:
    return {"description": f"{description}，格式 YYYY-Qn（如 2026-Q4）", "pattern": "^\\d{4}-Q[1-4]$"}


def _date(description: str) -> dict[str, Any]:
    return {"description": f"{description}，格式 YYYY-MM-DD"}


def _datetime(description: str) -> dict[str, Any]:
    return {"description": f"{description}，ISO 8601 时间（如 2026-12-02T11:00:00+08:00）"}


def _candidate_payload() -> dict[str, Any]:
    return {
        "description": "候选人资料对象，必填 name、phone、email；其他资料按字段补充。",
        "type": "object",
        "properties": {
            "name": _string_text("候选人姓名"),
            "phone": _string_text("手机号"),
            "email": _string_text("邮箱"),
            "id_card_last4": _string_text("身份证号后四位"),
            "city": _string_text("所在城市（默认 上海）"),
            "years_experience": {
                "type": "number",
                "description": "工作年限（年）",
            },
            "education_degree": _string_text("学历，如 本科 / 硕士"),
            "school": _string_text("毕业院校"),
            "current_company": _string_text("当前公司"),
            "current_title": _string_text("当前职位"),
            "current_salary_monthly_cny": {"type": "number", "description": "当前月薪（元）"},
            "expected_salary_monthly_cny": {"type": "number", "description": "期望月薪（元）"},
            "skills": _strings("技能标签列表"),
            "resume_summary": _string_text("简历摘要"),
            "is_campus_grad": {"type": "boolean", "description": "是否校招应届生"},
            "graduation_year": {"type": "integer", "description": "毕业年份"},
            "bgc_consent_signed": {"type": "boolean", "description": "是否已签署背调书面授权"},
        },
        "required": ["name", "phone", "email"],
        "additionalProperties": False,
    }


def _group_results() -> dict[str, Any]:
    return {
        "description": "群面结果列表，每项包含 application_id、evaluation_result、attendance_status、score 与 note。",
        "items": {
            "type": "object",
            "properties": {
                "application_id": _string_text("投递记录 ID"),
                "attendance_status": _enum("签到状态，默认 CHECKED_IN", ATTENDANCE_STATUSES),
                "evaluation_result": _enum("群面结论", EVALUATION_RESULTS),
                "score": {"type": "number", "description": "群面得分"},
                "note": _string_text("备注"),
            },
            "required": ["application_id", "evaluation_result"],
            "additionalProperties": False,
        },
    }


def _dimension_scores() -> dict[str, Any]:
    return {
        "description": "四维面评得分对象：键为维度名（如 professional、system_design、communication、culture_fit），值为 1.0-5.0 的分数。",
        "additionalProperties": {"type": "number", "minimum": 1.0, "maximum": 5.0},
    }


TOOL_PARAMETERS: dict[str, dict[str, dict[str, Any]]] = {
    "rec_list_requisitions": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选（含下级部门）"),
        "status": _enum("需求状态筛选", REQUISITION_STATUSES),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "rec_submit_application": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("招聘需求 ID"),
        "candidate_payload": _candidate_payload(),
        "source_channel": _enum("来源渠道", SOURCE_CHANNELS),
        "referrer_employee_id": _text("内推人员工工号，仅 source_channel=REFERRAL 时使用"),
        "idempotency_key": _text("幂等键"),
    },
    "rec_list_applications": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("招聘需求 ID 筛选"),
        "stage": _enum("投递阶段筛选", APPLICATION_STAGES),
        "source_channel": _enum("来源渠道筛选", SOURCE_CHANNELS),
        "keyword": _text("按候选人姓名、技能或岗位名称模糊检索的关键词"),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "rec_get_application_detail": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
    },
    "rec_advance_or_reject_application": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
        "action": _enum("操作类型", APPLICATION_ADVANCE_ACTIONS),
        "target_stage": _enum("推进目标阶段，仅 action=ADVANCE 时使用；不传则按当前阶段自动取下一阶段", ADVANCE_TARGET_STAGES),
        "reason": _text("推进说明或淘汰原因"),
        "pool_category": _enum("人才库分类，action=TALENT_POOL 时写入", POOL_CATEGORIES),
        "idempotency_key": _text("幂等键"),
    },
    "rec_manage_talent_pool": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", TALENT_POOL_ACTIONS),
        "skills": _strings("技能关键词列表，action=SEARCH 时按任一技能模糊匹配"),
        "pool_category": _enum("人才库分类筛选（action=SEARCH 时使用）", POOL_CATEGORIES),
        "candidate_id": _text("候选人 ID，action=REACTIVATE 时必填"),
        "target_req_id": _text("目标招聘需求 ID，action=REACTIVATE 时必填"),
        "idempotency_key": _text("幂等键"),
    },
    "rec_schedule_interview": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", INTERVIEW_SCHEDULE_ACTIONS),
        "application_id": _text("投递记录 ID，SCHEDULE 时必填"),
        "round_type": _enum("面试轮次；SCHEDULE 时必填", INTERVIEW_ROUND_TYPES),
        "interviewer_ids": _strings("面试官员工工号列表；SCHEDULE 时必填"),
        "start_at": _datetime("面试开始时间"),
        "end_at": _datetime("面试结束时间"),
        "mode": _enum("面试方式（默认 VIDEO）", INTERVIEW_MODES),
        "room_id": _text("会议室 ID，mode=ONSITE 时使用"),
        "interview_id": _text("面试 ID，RESCHEDULE 与 CANCEL 时必填"),
        "idempotency_key": _text("幂等键"),
    },
    "rec_manage_offer_draft": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", OFFER_DRAFT_ACTIONS),
        "application_id": _text("投递记录 ID"),
        "offer_id": _text("Offer ID，省略时默认取该投递的最新版本"),
        "level": _enum("Offer 职级；CREATE 时必填，REVISE 时可覆盖", LEVELS),
        "monthly_salary_cny": {"type": "number", "description": "月薪（元）；CREATE 时必填"},
        "salary_months": {"type": "integer", "description": "年薪月数（默认 15）"},
        "sign_on_bonus_cny": {"type": "number", "description": "签约奖金（元，默认 0）"},
        "equity_shares": {"type": "integer", "description": "股票份额（默认 0）"},
        "probation_months": {"type": "integer", "description": "试用期月数（默认 6）"},
        "planned_start_date": _date("计划入职日期；CREATE 时必填"),
        "idempotency_key": _text("幂等键"),
    },
    "rec_issue_offer_and_handoff": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", OFFER_HANDOFF_ACTIONS),
        "application_id": _text("投递记录 ID"),
        "offer_id": _text("Offer ID，省略时默认取该投递的最新版本"),
        "mentor_employee_id": _text("入职导师员工工号"),
        "laptop_spec": _text("配发电脑型号"),
        "planned_start_date": _date("计划入职日期"),
        "documents_verified": {"type": "boolean", "description": "入职材料是否已核验"},
        "idempotency_key": _text("幂等键"),
    },
    "hm_get_department_hc_overview": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID，省略时取当前员工管辖的全部部门"),
        "fiscal_quarter": _fiscal_quarter("财季"),
    },
    "hm_create_or_update_requisition": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", REQUISITION_ACTIONS),
        "req_id": _text("招聘需求 ID，UPDATE/FREEZE/UNFREEZE/CLOSE 时必填"),
        "department_id": _text("部门 ID，CREATE 时必填"),
        "job_title": _text("岗位名称，CREATE 时必填"),
        "job_family": _enum("职族，CREATE 时必填", JOB_FAMILIES),
        "level": _enum("职级，CREATE 时必填", LEVELS),
        "hc_type": _enum("编制类型（默认 PLANNED）", HC_TYPES),
        "hc_total": {"type": "integer", "minimum": 1, "description": "编制总数（默认 1）"},
        "city": _text("工作城市（默认 上海）"),
        "recruitment_type": _enum("招聘类型（默认 SOCIAL）", RECRUITMENT_TYPES),
        "priority": _enum("优先级（默认 P1_HIGH）", PRIORITIES),
        "assessment_required": {"type": "boolean", "description": "是否要求通过在线笔试"},
        "assessment_pass_score": {"type": "number", "description": "笔试通过分数线"},
        "required_interview_rounds": _rounds("必面轮次列表"),
        "idempotency_key": _text("幂等键"),
    },
    "hm_list_department_candidates": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("招聘需求 ID 筛选"),
        "stage": _enum("投递阶段筛选", APPLICATION_STAGES),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "hm_submit_resume_screening": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
        "decision": _enum("初筛结论", RESUME_SCREENING_DECISIONS),
        "comment": _text("初筛意见"),
        "idempotency_key": _text("幂等键"),
    },
    "hm_configure_interviewer_pool": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("招聘需求 ID"),
        "interviewer_ids": _strings("面试官员工工号列表，须为在职且具备 INTERVIEWER 角色"),
        "required_interview_rounds": _rounds("必面轮次列表"),
        "idempotency_key": _text("幂等键"),
    },
    "hm_get_candidate_evaluation_summary": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
    },
    "hm_submit_level_and_comp_proposal": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
        "proposed_level": _enum("建议职级", LEVELS),
        "proposed_monthly_salary_cny": {"type": "number", "description": "建议月薪（元）"},
        "justification": _text("定级定薪理由"),
        "idempotency_key": _text("幂等键"),
    },
    "iv_list_my_interviews": {
        "operator_id": _text("操作人员工工号"),
        "status": _enum("面试状态筛选", INTERVIEW_STATUSES),
        "date_from": _datetime("开始时间下限"),
        "date_to": _datetime("开始时间上限"),
    },
    "iv_get_interview_brief": {
        "operator_id": _text("操作人员工工号"),
        "interview_id": _text("面试 ID"),
    },
    "iv_manage_availability_slots": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", AVAILABILITY_SLOT_ACTIONS),
        "start_at": _datetime("槽位开始时间，ADD 时必填"),
        "end_at": _datetime("槽位结束时间，ADD 时必填"),
        "slot_id": _text("槽位 ID，BLOCK 时必填"),
        "idempotency_key": _text("幂等键"),
    },
    "iv_submit_feedback": {
        "operator_id": _text("操作人员工工号"),
        "interview_id": _text("面试 ID"),
        "recommendation": _enum("录用建议", FEEDBACK_RECOMMENDATIONS),
        "overall_score": {"type": "number", "minimum": 1.0, "maximum": 5.0, "description": "综合评分（1.0-5.0）"},
        "dimension_scores": _dimension_scores(),
        "strengths": _text("优势评价"),
        "concerns": _text("顾虑与风险"),
        "idempotency_key": _text("幂等键"),
    },
    "iv_report_candidate_no_show": {
        "operator_id": _text("操作人员工工号"),
        "interview_id": _text("面试 ID"),
        "note": _text("爽约情况说明"),
        "idempotency_key": _text("幂等键"),
    },
    "apr_list_my_approvals": {
        "operator_id": _text("操作人员工工号"),
        "decision_filter": _enum("待办/历史筛选（默认 PENDING）", APPROVAL_DECISION_FILTERS),
        "biz_type": _enum("审批业务类型筛选", APPROVAL_BIZ_TYPES),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "apr_get_approval_detail": {
        "operator_id": _text("操作人员工工号"),
        "approval_id": _text("审批单 ID"),
    },
    "apr_approve": {
        "operator_id": _text("操作人员工工号"),
        "approval_id": _text("审批单 ID"),
        "comment": _text("审批意见"),
        "idempotency_key": _text("幂等键"),
    },
    "apr_reject": {
        "operator_id": _text("操作人员工工号"),
        "approval_id": _text("审批单 ID"),
        "reason": _text("驳回原因"),
        "idempotency_key": _text("幂等键"),
    },
    "apr_delegate_approval": {
        "operator_id": _text("操作人员工工号"),
        "approval_id": _text("审批单 ID"),
        "delegate_to_employee_id": _text("受托审批人 employee_id"),
        "reason": _text("转签原因"),
        "idempotency_key": _text("幂等键"),
    },
    "apr_get_budget_and_band_reference": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选"),
        "job_family": _enum("职族筛选", JOB_FAMILIES),
        "level": _enum("职级筛选", LEVELS),
    },
    "vop_assign_assessment": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
        "test_template": _text("在线笔试/测评试卷模板标识（如 JAVA_ALGO_L2）"),
        "valid_hours": {"type": "number", "description": "作答有效时长（小时，默认 96）"},
        "idempotency_key": _text("幂等键"),
    },
    "vop_get_assessment_result": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID 筛选"),
        "assessment_id": _text("测评记录 ID 筛选"),
    },
    "vop_initiate_background_check": {
        "operator_id": _text("操作人员工工号"),
        "application_id": _text("投递记录 ID"),
        "vendor_name": _text("背调机构名称"),
        "package_level": _enum("背调套餐级别（默认 STANDARD）", BGC_PACKAGE_LEVELS),
        "idempotency_key": _text("幂等键"),
    },
    "vop_handle_bgc_exception": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", BGC_EXCEPTION_ACTIONS),
        "bgc_id": _text("背景调查记录 ID"),
        "justification": _text("黄灯特批或红灯申诉的说明"),
        "idempotency_key": _text("幂等键"),
    },
    "vop_list_agencies": {
        "operator_id": _text("操作人员工工号"),
        "status": _enum("猎头供应商状态筛选", AGENCY_STATUSES),
    },
    "vop_submit_agency_candidate": {
        "operator_id": _text("操作人员工工号"),
        "agency_id": _text("猎头供应商 ID"),
        "req_id": _text("招聘需求 ID"),
        "candidate_payload": _candidate_payload(),
        "idempotency_key": _text("幂等键"),
    },
    "vop_manage_agency_settlement": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", AGENCY_SETTLEMENT_ACTIONS),
        "settlement_id": _text("结算单 ID，非 LIST 操作时必填"),
        "agency_id": _text("猎头供应商 ID 筛选（LIST 时使用）"),
        "status": _enum("结算单状态筛选（LIST 时使用）", AGENCY_SETTLEMENT_STATUSES),
        "note": _text("备注或异常说明"),
        "idempotency_key": _text("幂等键"),
    },
    "vop_manage_referral_bonus": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", REFERRAL_BONUS_ACTIONS),
        "bonus_id": _text("内推奖金记录 ID，APPROVE_PAYOUT 时必填"),
        "status": _enum("内推奖金状态筛选（LIST 时使用）", REFERRAL_BONUS_STATUSES),
        "idempotency_key": _text("幂等键"),
    },
    "cmp_manage_event": {
        "operator_id": _text("操作人员工工号"),
        "action": _enum("操作类型", CAMPUS_EVENT_ACTIONS),
        "event_id": _text("校招场次 ID，UPDATE/CLOSE 时必填"),
        "event_name": _text("场次名称，CREATE 时必填"),
        "school": _text("场次所在学校，CREATE 时必填"),
        "city": _text("场次所在城市，CREATE 时必填"),
        "event_type": _enum("活动类型（默认 GROUP_INTERVIEW）", CAMPUS_EVENT_TYPES),
        "req_id": _text("关联校招岗位 ID，CREATE 时必填"),
        "start_at": _datetime("场次开始时间"),
        "end_at": _datetime("场次结束时间"),
        "capacity": {"type": "integer", "description": "场次容量（默认 12）"},
        "interviewer_ids": _strings("场次面试官员工工号列表"),
        "idempotency_key": _text("幂等键"),
    },
    "cmp_batch_assign_participants": {
        "operator_id": _text("操作人员工工号"),
        "event_id": _text("校招场次 ID"),
        "application_ids": _strings("待分配的投递记录 ID 列表"),
        "batch_group": _text("场次内分组标识（默认 GROUP-A）"),
        "idempotency_key": _text("幂等键"),
    },
    "cmp_record_group_results": {
        "operator_id": _text("操作人员工工号"),
        "event_id": _text("校招场次 ID"),
        "results": _group_results(),
        "idempotency_key": _text("幂等键"),
    },
    "cmp_batch_issue_standard_offers": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("校招招聘需求 ID"),
        "application_ids": _strings("待批量签发 Offer 的投递记录 ID 列表"),
        "planned_start_date": _date("计划入职日期"),
        "idempotency_key": _text("幂等键"),
    },
    "cmp_get_event_dashboard": {
        "operator_id": _text("操作人员工工号"),
        "event_id": _text("校招场次 ID"),
    },
    "cmp_convert_waitlist": {
        "operator_id": _text("操作人员工工号"),
        "req_id": _text("校招招聘需求 ID"),
        "count": {"type": "integer", "description": "递补人数（默认 1）"},
        "idempotency_key": _text("幂等键"),
    },
    "ana_get_hiring_funnel": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选"),
        "req_id": _text("招聘需求 ID 筛选"),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
    },
    "ana_get_hc_and_ttf_metrics": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选"),
        "fiscal_quarter": _fiscal_quarter("财季筛选"),
    },
    "ana_get_channel_roi_report": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选"),
    },
    "ana_get_interviewer_sla_report": {
        "operator_id": _text("操作人员工工号"),
        "department_id": _text("部门 ID 筛选"),
    },
    "ana_query_audit_logs": {
        "operator_id": _text("操作人员工工号"),
        "entity_id": _text("业务实体 ID 筛选"),
        "target_operator_id": _text("被审计操作人的员工工号筛选"),
        "result_status": _enum("审计结果状态筛选", AUDIT_RESULT_STATUSES),
        "tool_name": _enum("工具名称筛选", TOOL_NAMES),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "sim_get_clock": {},
    "sim_advance_time": {
        "delta_hours": {"type": "number", "description": "相对当前虚拟时钟推进的小时数"},
        "delta_days": {"type": "number", "description": "相对当前虚拟时钟推进的天数"},
        "target_iso": _datetime("目标虚拟时间（禁止早于当前虚拟时钟）"),
    },
    "sim_candidate_interview_reply": {
        "interview_id": _text("面试 ID"),
        "reply": _enum("候选人回复", CANDIDATE_INTERVIEW_REPLIES),
        "note": _text("备注"),
    },
    "sim_assessment_callback": {
        "assessment_id": _text("测评记录 ID"),
        "score": {"type": "number", "description": "测评得分"},
        "cheating_flagged": {"type": "boolean", "description": "是否标记作弊"},
        "report_summary": _text("测评报告摘要"),
    },
    "sim_bgc_callback": {
        "bgc_id": _text("背景调查记录 ID"),
        "result": _enum("背调结论", BGC_RESULT_STATUSES),
        "items_json": _text("背调分项结果对象或 JSON 字符串"),
        "risk_summary": _text("风险摘要"),
    },
    "sim_candidate_offer_reply": {
        "offer_id": _text("Offer ID"),
        "reply": _enum("候选人回复", CANDIDATE_OFFER_REPLIES),
        "counter_salary_cny": {"type": "number", "description": "候选人期望月薪（元），仅 COUNTER_OFFER 时使用"},
        "note": _text("备注"),
    },
    "sim_onboarding_and_state_control": {
        "action": _enum("操作类型", ONBOARDING_CONTROL_ACTIONS),
        "handoff_id": _text("待入职交接单 ID，除 RESET_BASELINE/DUMP_SNAPSHOT 外必填"),
        "medical_passed": {"type": "boolean", "description": "体检是否通过（默认 true）"},
        "exit_date": _date("试用期离职日期"),
    },
}
