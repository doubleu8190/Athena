"""55 个招聘 MCP 工具的参数级 Schema 覆盖（description / enum / 嵌套对象约束）。"""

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
    ANALYTICS_FUNNEL_GROUP_BY,
    ANALYTICS_HC_GROUP_BY,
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
        "description": "候选人资料对象，必填 name、phone、email；可提供下方声明的资料字段，未声明的字段会被拒绝。",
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
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text('部门 ID 筛选，包含该部门及其下级部门；省略时不按部门过滤'),
        "status": _enum("需求状态筛选", REQUISITION_STATUSES),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
        "limit": _text('每页返回条数，默认 50'),
        "offset": _text('分页偏移量，默认 0'),
    },
    "rec_submit_application": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text('目标招聘需求 ID，需求必须存在且状态为 OPEN'),
        "candidate_payload": _candidate_payload(),
        "source_channel": _enum('来源渠道（默认 DIRECT）', SOURCE_CHANNELS),
        "referrer_employee_id": _text('内推人员工工号；仅 source_channel=REFERRAL 时用于创建内推奖金记录，须为在职员工'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "rec_list_applications": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text('招聘需求 ID 筛选；省略时不按需求过滤'),
        "stage": _enum("投递阶段筛选", APPLICATION_STAGES),
        "source_channel": _enum("来源渠道筛选", SOURCE_CHANNELS),
        "keyword": _text("按候选人姓名、技能或岗位名称模糊检索的关键词"),
        "limit": _text('每页返回条数，默认 50'),
        "offset": _text('分页偏移量，默认 0'),
    },
    "rec_get_application_detail": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text('投递记录 ID，必须存在'),
    },
    "rec_advance_or_reject_application": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text("投递记录 ID"),
        "action": _enum("操作类型", APPLICATION_ADVANCE_ACTIONS),
        "target_stage": _enum('推进目标阶段，仅 action=ADVANCE 时使用；省略时按当前阶段自动推进（APPLIED→SCREENING；SCREENING→ASSESSMENT 或 INTERVIEWING；ASSESSMENT→INTERVIEWING；INTERVIEWING→OFFER_DRAFT）', ADVANCE_TARGET_STAGES),
        "reason": _text('推进说明（ADVANCE 写入 screening_note）或淘汰原因（REJECT 写入 rejection_reason）；空字符串时保留原说明或使用默认淘汰原因'),
        "pool_category": _enum('人才库分类，仅 action=TALENT_POOL 时写入，其他 action 忽略', POOL_CATEGORIES),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "rec_manage_talent_pool": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", TALENT_POOL_ACTIONS),
        "skills": _strings('技能关键词列表，action=SEARCH 时按任一关键词与候选人技能或人才库标签的包含关系过滤'),
        "pool_category": _enum("人才库分类筛选（action=SEARCH 时使用）", POOL_CATEGORIES),
        "candidate_id": _text('候选人 ID，action=REACTIVATE 时必填，须已存在'),
        "target_req_id": _text('目标招聘需求 ID，action=REACTIVATE 时必填，须为 OPEN'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "rec_schedule_interview": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", INTERVIEW_SCHEDULE_ACTIONS),
        "application_id": _text('投递记录 ID；SCHEDULE 时必填，其他 action 不使用'),
        "round_type": _enum('面试轮次；SCHEDULE 时必填，其他 action 不使用', INTERVIEW_ROUND_TYPES),
        "interviewer_ids": _strings('面试官员工工号列表；SCHEDULE 时必填，RESCHEDULE 时省略则沿用原面试官，FIND_SLOTS 时作为可选筛选条件'),
        "start_at": _datetime('面试开始时间；SCHEDULE 与 RESCHEDULE 时必填，FIND_SLOTS 时作为槽位开始时间下限'),
        "end_at": _datetime('面试结束时间；SCHEDULE 与 RESCHEDULE 时必填，FIND_SLOTS 时作为槽位结束时间上限'),
        "mode": _enum("面试方式（默认 VIDEO）", INTERVIEW_MODES),
        "room_id": _text('会议室 ID；mode=ONSITE 时可选传入且必须存在，mode=VIDEO 时会被忽略'),
        "interview_id": _text('面试 ID；RESCHEDULE 与 CANCEL 时必填'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "rec_manage_offer_draft": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", OFFER_DRAFT_ACTIONS),
        "application_id": _text('投递记录 ID，必须存在'),
        "offer_id": _text("Offer ID，省略时默认取该投递的最新版本"),
        "level": _enum('Offer 职级；CREATE 时必填，REVISE 时可覆盖，省略沿用旧值', LEVELS),
        "monthly_salary_cny": {"type": "number", "description": '月薪（元）；CREATE 时必填，REVISE 时可覆盖'},
        "salary_months": {"type": "integer", "description": '年薪月数（默认 15；REVISE 时省略沿用旧值）'},
        "sign_on_bonus_cny": {"type": "number", "description": '签约奖金（元，默认 0；REVISE 时省略沿用旧值）'},
        "equity_shares": {"type": "integer", "description": '股票份额（默认 0；REVISE 时省略沿用旧值）'},
        "probation_months": {"type": "integer", "description": '试用期月数（默认 6；REVISE 时省略沿用旧值）'},
        "planned_start_date": _date('计划入职日期；CREATE 时必填，REVISE 时省略沿用旧值'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "rec_issue_offer_and_handoff": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", OFFER_HANDOFF_ACTIONS),
        "application_id": _text("投递记录 ID"),
        "offer_id": _text('Offer ID；EXTEND_OFFER 时省略则取该投递的最新版本'),
        "mentor_employee_id": _text('入职导师员工工号；INITIATE_ONBOARDING 省略时默认用人部门负责人，UPDATE_ONBOARDING 省略时沿用原导师'),
        "laptop_spec": _text('配发电脑型号（默认 MacBook Pro 14 M4 32G；UPDATE_ONBOARDING 省略时沿用原值）'),
        "planned_start_date": _date('计划入职日期；INITIATE_ONBOARDING 省略时取已接受 Offer 的计划日期，UPDATE_ONBOARDING 省略时沿用原值'),
        "documents_verified": {"type": "boolean", "description": '入职材料是否核验；UPDATE_ONBOARDING 时写入，体检通过且核验为 true 时交接单转 READY'},
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "hm_get_department_hc_overview": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text('部门 ID；省略时取当前员工管辖的全部部门，HR_LEAD/HRD/CFO 未配置管辖部门时须显式指定'),
        "fiscal_quarter": _fiscal_quarter('财季筛选（如 2026-Q4）；省略返回全部财季'),
    },
    "hm_create_or_update_requisition": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", REQUISITION_ACTIONS),
        "req_id": _text("招聘需求 ID，UPDATE/FREEZE/UNFREEZE/CLOSE 时必填"),
        "department_id": _text("部门 ID，CREATE 时必填"),
        "job_title": _text('岗位名称；CREATE 时必填，UPDATE 时提供则覆盖'),
        "job_family": _enum('职族；CREATE 时必填，UPDATE 不支持修改', JOB_FAMILIES),
        "level": _enum('职级；CREATE 时必填，UPDATE 不支持修改', LEVELS),
        "hc_type": _enum('编制类型，CREATE 时生效（默认 PLANNED）', HC_TYPES),
        "hc_total": {"type": "integer", "minimum": 1, "description": '编制总数；CREATE 默认 1，UPDATE 时提供则覆盖，须大于等于 1'},
        "city": _text('工作城市，CREATE 时生效（默认 上海）'),
        "recruitment_type": _enum('招聘类型，CREATE 时生效（默认 SOCIAL）', RECRUITMENT_TYPES),
        "priority": _enum('优先级，CREATE 时生效（默认 P1_HIGH）', PRIORITIES),
        "assessment_required": {"type": "boolean", "description": '是否要求在线笔试，CREATE 时生效（默认 false）'},
        "assessment_pass_score": {"type": "number", "description": '笔试通过分数线，CREATE 时生效；assessment_required=true 且省略时默认 75.0'},
        "required_interview_rounds": _rounds('必面轮次列表；CREATE 时省略按职族默认（TECH/HARDWARE 为 TECH_1/HM_FINAL/HR_FINAL，其余为 HM_FINAL/HR_FINAL），UPDATE 时提供则覆盖'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "hm_list_department_candidates": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text('招聘需求 ID 筛选，须存在且属于可访问部门'),
        "stage": _enum("投递阶段筛选", APPLICATION_STAGES),
        "limit": _text('每页返回条数，默认 50'),
        "offset": _text('分页偏移量，默认 0'),
    },
    "hm_submit_resume_screening": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text("投递记录 ID"),
        "decision": _enum("初筛结论", RESUME_SCREENING_DECISIONS),
        "comment": _text('初筛意见；PASS 与 TRANSFER_SUGGEST 写入 screening_note，REJECT 作为 rejection_reason 使用'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "hm_configure_interviewer_pool": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text("招聘需求 ID"),
        "interviewer_ids": _strings("面试官员工工号列表，须为在职且具备 INTERVIEWER 角色"),
        "required_interview_rounds": _rounds('必面轮次列表；省略时保留需求原配置'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "hm_get_candidate_evaluation_summary": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text("投递记录 ID"),
    },
    "hm_submit_level_and_comp_proposal": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text("投递记录 ID"),
        "proposed_level": _enum("建议职级", LEVELS),
        "proposed_monthly_salary_cny": {"type": "number", "description": "建议月薪（元）"},
        "justification": _text('定级定薪理由，写入投递 screening_note 的 [HM定薪建议:...] 后缀'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "iv_list_my_interviews": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "status": _enum("面试状态筛选", INTERVIEW_STATUSES),
        "date_from": _datetime('按 start_at 过滤的开始时间下限'),
        "date_to": _datetime('按 start_at 过滤的开始时间上限'),
    },
    "iv_get_interview_brief": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "interview_id": _text('面试 ID，必须存在且当前操作人为指派面试官'),
    },
    "iv_manage_availability_slots": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", AVAILABILITY_SLOT_ACTIONS),
        "start_at": _datetime("槽位开始时间，ADD 时必填"),
        "end_at": _datetime("槽位结束时间，ADD 时必填"),
        "slot_id": _text('槽位 ID，BLOCK 时必填，须属于当前操作人'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "iv_submit_feedback": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "interview_id": _text("面试 ID"),
        "recommendation": _enum("录用建议", FEEDBACK_RECOMMENDATIONS),
        "overall_score": {"type": "number", "minimum": 1.0, "maximum": 5.0, "description": "综合评分（1.0-5.0）"},
        "dimension_scores": _dimension_scores(),
        "strengths": _text('优势评价（必填，可为空字符串）'),
        "concerns": _text('顾虑与风险（必填，可为空字符串）'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "iv_report_candidate_no_show": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "interview_id": _text("面试 ID"),
        "note": _text('爽约情况说明，写入返回结果与审计明细'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "apr_list_my_approvals": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "decision_filter": _enum("待办/历史筛选（默认 PENDING）", APPROVAL_DECISION_FILTERS),
        "biz_type": _enum("审批业务类型筛选", APPROVAL_BIZ_TYPES),
        "limit": _text("返回条数上限（默认 50）"),
        "offset": _text("偏移量（默认 0）"),
    },
    "apr_get_approval_detail": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "approval_id": _text('审批单 ID，必须存在'),
    },
    "apr_approve": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "approval_id": _text("审批单 ID"),
        "comment": _text('审批意见，可选（默认空字符串）'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "apr_reject": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "approval_id": _text("审批单 ID"),
        "reason": _text('驳回原因，必填'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "apr_delegate_approval": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "approval_id": _text("审批单 ID"),
        "delegate_to_employee_id": _text("受托审批人 employee_id"),
        "reason": _text('转签原因，可选（默认空字符串）'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "apr_get_budget_and_band_reference": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text('部门 ID 筛选，省略返回全部部门预算'),
        "job_family": _enum('职族筛选，可选', JOB_FAMILIES),
        "level": _enum('职级筛选，可选', LEVELS),
    },
    "vop_assign_assessment": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text('投递记录 ID，须存在且处于 APPLIED / SCREENING / ASSESSMENT 阶段'),
        "test_template": _text('在线笔试/测评试卷模板标识（如 JAVA_ALGO_L2），必填'),
        "valid_hours": {"type": "number", "description": '作答有效时长（小时，默认 96.0）'},
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "vop_get_assessment_result": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text('投递记录 ID 筛选；assessment_id 存在时忽略本参数'),
        "assessment_id": _text('测评记录 ID；提供时优先按该 ID 精确查询；与 application_id 同时省略时返回最近 50 条'),
    },
    "vop_initiate_background_check": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "application_id": _text('投递记录 ID，必须存在'),
        "vendor_name": _text('背调机构名称（默认 全景背调）'),
        "package_level": _enum("背调套餐级别（默认 STANDARD）", BGC_PACKAGE_LEVELS),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "vop_handle_bgc_exception": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", BGC_EXCEPTION_ACTIONS),
        "bgc_id": _text('背景调查记录 ID，必须存在'),
        "justification": _text('黄灯特批（REQUEST_YELLOW_WAIVER）或红灯申诉（FILE_RED_APPEAL）的说明'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "vop_list_agencies": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "status": _enum("猎头供应商状态筛选", AGENCY_STATUSES),
    },
    "vop_submit_agency_candidate": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "agency_id": _text('猎头供应商 ID，须为 ACTIVE'),
        "req_id": _text('招聘需求 ID，须为 OPEN'),
        "candidate_payload": _candidate_payload(),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "vop_manage_agency_settlement": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", AGENCY_SETTLEMENT_ACTIONS),
        "settlement_id": _text("结算单 ID，非 LIST 操作时必填"),
        "agency_id": _text("猎头供应商 ID 筛选（LIST 时使用）"),
        "status": _enum("结算单状态筛选（LIST 时使用）", AGENCY_SETTLEMENT_STATUSES),
        "note": _text('异常说明；REQUEST_EXCEPTION 时写入审批 payload'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "vop_manage_referral_bonus": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", REFERRAL_BONUS_ACTIONS),
        "bonus_id": _text("内推奖金记录 ID，APPROVE_PAYOUT 时必填"),
        "status": _enum("内推奖金状态筛选（LIST 时使用）", REFERRAL_BONUS_STATUSES),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "cmp_manage_event": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "action": _enum("操作类型", CAMPUS_EVENT_ACTIONS),
        "event_id": _text('校招场次 ID，UPDATE/CLOSE 时必填'),
        "event_name": _text('场次名称；CREATE 时必填，UPDATE 时提供则覆盖'),
        "school": _text('场次所在学校；CREATE 时必填，UPDATE 不支持修改'),
        "city": _text('场次所在城市；CREATE 时必填，UPDATE 不支持修改'),
        "event_type": _enum('活动类型，CREATE 时生效（默认 GROUP_INTERVIEW）', CAMPUS_EVENT_TYPES),
        "req_id": _text('关联校招岗位 ID；CREATE 时必填，须为 CAMPUS 招聘类型岗位'),
        "start_at": _datetime('场次开始时间；CREATE 时必填'),
        "end_at": _datetime('场次结束时间；CREATE 时必填'),
        "capacity": {"type": "integer", "description": '场次容量（默认 12；UPDATE 时提供则覆盖）'},
        "interviewer_ids": _strings('场次面试官员工工号列表；CREATE 省略时默认 [QL0607]，UPDATE 省略时保留原值'),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "cmp_batch_assign_participants": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "event_id": _text("校招场次 ID"),
        "application_ids": _strings('待分配的投递记录 ID 列表；每个投递须属于场次关联岗位，且总人数不得超过剩余容量'),
        "batch_group": _text("场次内分组标识（默认 GROUP-A）"),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "cmp_record_group_results": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "event_id": _text("校招场次 ID"),
        "results": _group_results(),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "cmp_batch_issue_standard_offers": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text("校招招聘需求 ID"),
        "application_ids": _strings('待批量签发 Offer 的投递记录 ID 列表（非空）；每个投递须属于 req_id'),
        "planned_start_date": _date("计划入职日期"),
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "cmp_get_event_dashboard": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "event_id": _text("校招场次 ID"),
    },
    "cmp_convert_waitlist": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "req_id": _text("校招招聘需求 ID"),
        "count": {"type": "integer", "description": '递补人数（默认 1），须不超过剩余 HC'},
        "idempotency_key": _text('写操作幂等键（可选）。同一操作人对同一工具以相同键、相同参数重复提交时返回首次结果；参数不同返回 IDEMPOTENCY_CONFLICT。'),
    },
    "ana_list_org_and_requisitions": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "status": _enum("需求状态筛选", REQUISITION_STATUSES),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
        "keyword": _text("按部门 ID/名称或需求 ID/岗位名称模糊匹配"),
        "limit": {"type": "integer", "description": "每页返回需求条数，默认 50"},
        "offset": {"type": "integer", "description": "需求分页偏移量，默认 0"},
    },
    "ana_get_bottleneck_and_loss_reasons": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "req_id": _text("招聘需求 ID 筛选"),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
        "start_at": _datetime("投递时间窗起点（过滤 applied_at）"),
        "end_at": _datetime("投递时间窗终点（过滤 applied_at）"),
    },
    "ana_get_hiring_funnel": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "req_id": _text("招聘需求 ID 筛选"),
        "recruitment_type": _enum("招聘类型筛选", RECRUITMENT_TYPES),
        "start_at": _datetime("投递时间窗起点（过滤 applied_at）"),
        "end_at": _datetime("投递时间窗终点（过滤 applied_at）"),
        "group_by": _enum("分组下钻维度（默认 NONE）", ANALYTICS_FUNNEL_GROUP_BY),
    },
    "ana_get_hc_and_ttf_metrics": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "fiscal_quarter": _fiscal_quarter('财季筛选（如 2026-Q4），仅用于筛选 department_budgets；省略返回全部财季'),
        "start_at": _datetime("需求开启时间窗起点（过滤 opened_at）"),
        "end_at": _datetime("需求开启时间窗终点（过滤 opened_at）"),
        "group_by": _enum("分组汇总维度（默认 NONE）", ANALYTICS_HC_GROUP_BY),
    },
    "ana_get_channel_roi_report": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "req_id": _text("招聘需求 ID 筛选"),
        "start_at": _datetime("投递时间窗起点（过滤 applied_at）"),
        "end_at": _datetime("投递时间窗终点（过滤 applied_at）"),
    },
    "ana_get_interviewer_sla_report": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "department_id": _text("部门 ID 筛选（自动展开子部门树）"),
        "start_at": _datetime("面试开始时间窗起点（过滤 start_at）"),
        "end_at": _datetime("面试开始时间窗终点（过滤 start_at）"),
        "only_overdue": {"type": "boolean", "description": "是否仅返回存在超时未交面评的面试官，默认 false"},
    },
    "ana_query_audit_logs": {
        "operator_id": _text('调用人的员工工号，用于 RBAC 角色权限与部门数据范围校验。'),
        "entity_id": _text('业务实体 ID 精确筛选'),
        "target_operator_id": _text('被审计操作人的员工工号精确筛选'),
        "result_status": _enum("审计结果状态筛选", AUDIT_RESULT_STATUSES),
        "tool_name": _enum("工具名称筛选", TOOL_NAMES),
        "start_at": _datetime("审计事件时间窗起点（过滤 occurred_at）"),
        "end_at": _datetime("审计事件时间窗终点（过滤 occurred_at）"),
        "error_code": _text("错误码精确筛选（如 PERMISSION_DENIED / SOD_VIOLATION）"),
        "profile": _text("来源 Profile 精确筛选（如 recruiter / hiring_manager）"),
        "action": _text("操作动作精确筛选（如 READ / CREATE / APPROVE）"),
        "limit": _text('每页返回条数，默认 50'),
        "offset": _text('分页偏移量，默认 0'),
    },
    "sim_get_clock": {
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_advance_time": {
        "delta_hours": {"type": "number", "description": '相对当前虚拟时钟推进的小时数，可为小数；与 delta_days 叠加，总时长不得为负'},
        "delta_days": {"type": "number", "description": '相对当前虚拟时钟推进的天数，可为小数；与 delta_hours 叠加，总时长不得为负'},
        "target_iso": _datetime('绝对目标虚拟时间；提供时忽略 delta_hours 与 delta_days，且不得早于当前虚拟时钟'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_candidate_interview_reply": {
        "interview_id": _text("面试 ID"),
        "reply": _enum("候选人回复", CANDIDATE_INTERVIEW_REPLIES),
        "note": _text('备注，写入返回结果与审计明细'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_assessment_callback": {
        "assessment_id": _text("测评记录 ID"),
        "score": {"type": "number", "description": "测评得分"},
        "cheating_flagged": {"type": "boolean", "description": '是否标记作弊（默认 false）'},
        "report_summary": _text('测评报告摘要（默认空字符串）'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_bgc_callback": {
        "bgc_id": _text("背景调查记录 ID"),
        "result": _enum("背调结论", BGC_RESULT_STATUSES),
        "items_json": _text('背调分项结果对象或 JSON 字符串，原样写入 items_json'),
        "risk_summary": _text('风险摘要（默认空字符串）'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_candidate_offer_reply": {
        "offer_id": _text("Offer ID"),
        "reply": _enum("候选人回复", CANDIDATE_OFFER_REPLIES),
        "counter_salary_cny": {"type": "number", "description": "候选人期望月薪（元），仅 COUNTER_OFFER 时使用"},
        "note": _text('备注；COUNTER_OFFER 时作为谈薪说明，其他回复写入审计明细'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
    "sim_onboarding_and_state_control": {
        "action": _enum("操作类型", ONBOARDING_CONTROL_ACTIONS),
        "handoff_id": _text("待入职交接单 ID，除 RESET_BASELINE/DUMP_SNAPSHOT 外必填"),
        "medical_passed": {"type": "boolean", "description": "体检是否通过（默认 true）"},
        "exit_date": _date('试用期离职日期；PROBATION_EXIT 时省略取当前虚拟日期'),
        "operator_id": _text("当前操作员工号（由平台自动绑定，用于 RBAC 权限校验）"),
    },
}
