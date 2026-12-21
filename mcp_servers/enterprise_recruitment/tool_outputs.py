"""55 个招聘 MCP 工具的输出 Schema（MCP outputSchema，type=object）。"""

from __future__ import annotations

from typing import Any


def _obj(
    properties: dict[str, dict[str, Any]],
    *,
    required: list[str] | None = None,
    extra_required: list[str] | None = None,
) -> dict[str, Any]:
    """构造带公共 ok / virtual_clock 字段的对象输出 Schema。"""
    merged_props: dict[str, dict[str, Any]] = {
        "ok": {"type": "boolean", "description": "工具调用是否成功"},
        "virtual_clock": {"type": "string", "description": "当前仿真虚拟时钟 ISO 时间"},
        **properties,
    }
    req = list(required) if required is not None else ["ok", "virtual_clock", *(extra_required or [])]
    return {
        "type": "object",
        "properties": merged_props,
        "required": req,
    }


def _prop_obj(description: str) -> dict[str, Any]:
    return {"type": "object", "description": description}


def _prop_nullable_obj(description: str) -> dict[str, Any]:
    return {"type": ["object", "null"], "description": description}


def _prop_arr(description: str, item_type: str = "object") -> dict[str, Any]:
    return {"type": "array", "items": {"type": item_type}, "description": description}


def _prop_str(description: str) -> dict[str, Any]:
    return {"type": "string", "description": description}


def _prop_nullable_str(description: str) -> dict[str, Any]:
    return {"type": ["string", "null"], "description": description}


def _prop_int(description: str) -> dict[str, Any]:
    return {"type": "integer", "description": description}


def _prop_bool(description: str) -> dict[str, Any]:
    return {"type": "boolean", "description": description}


TOOL_OUTPUT_SCHEMAS: dict[str, dict[str, Any]] = {
    # ---------------- recruiter (9) ----------------
    "rec_list_requisitions": _obj(
        {
            "items": _prop_arr("招聘需求列表"),
            "total": _prop_int("满足条件的总条数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["items", "total", "limit", "offset"],
    ),
    "rec_submit_application": _obj(
        {
            "application": _prop_obj("新建的投递记录"),
            "candidate": _prop_obj("候选人主档"),
            "ownership": _prop_obj("候选人归属保护期记录"),
            "referral_bonus": _prop_nullable_obj("若为内推渠道，返回内推奖金记录"),
        },
        extra_required=["application", "candidate", "ownership", "referral_bonus"],
    ),
    "rec_list_applications": _obj(
        {
            "items": _prop_arr("投递记录列表"),
            "total": _prop_int("总条数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["items", "total", "limit", "offset"],
    ),
    "rec_get_application_detail": _obj(
        {
            "application": _prop_obj("投递详情"),
            "candidate": _prop_obj("候选人详情"),
            "requisition": _prop_obj("关联招聘需求"),
            "assessments": _prop_arr("测评记录列表"),
            "interviews": _prop_arr("面试排期列表"),
            "feedbacks": _prop_arr("面试评估列表"),
            "offers": _prop_arr("Offer 历史列表"),
            "background_check": _prop_nullable_obj("背调记录"),
            "onboarding_handoff": _prop_nullable_obj("入职交接单"),
        },
        extra_required=[
            "application",
            "candidate",
            "requisition",
            "assessments",
            "interviews",
            "feedbacks",
            "offers",
            "background_check",
            "onboarding_handoff",
        ],
    ),
    "rec_advance_or_reject_application": _obj(
        {
            "application": _prop_obj("更新后的投递记录"),
            "pool_id": _prop_str("转入人才库时生成的入库 ID"),
        },
        extra_required=["application"],
    ),
    "rec_manage_talent_pool": _obj(
        {
            "items": _prop_arr("人才库记录列表"),
            "total": _prop_int("匹配总数"),
            "application": _prop_obj("重新激活后生成的投递记录"),
            "cooldown_exempted": _prop_bool("是否豁免冷却期"),
        },
    ),
    "rec_schedule_interview": _obj(
        {
            "available_slots": _prop_arr("可用面试时段列表"),
            "meeting_rooms": _prop_arr("可用会议室列表"),
            "interview": _prop_obj("面试排期详情"),
            "interview_id": _prop_str("被取消的面试 ID"),
            "status": _prop_str("更新后的面试状态"),
        },
    ),
    "rec_manage_offer_draft": _obj(
        {
            "offer": _prop_obj("Offer 草案或正式单据"),
            "band_meta": _prop_obj("职级薪资带宽参考信息"),
            "planned_approval_chain": _prop_arr("预计审批链节点列表"),
            "approval": _prop_obj("关联审批单"),
            "superseded_offer_id": _prop_str("修订时被替代的原 Offer ID"),
            "offer_id": _prop_str("撤销时的 Offer ID"),
            "status": _prop_str("撤销后的状态"),
        },
    ),
    "rec_issue_offer_and_handoff": _obj(
        {
            "offer": _prop_obj("已发放的 Offer 记录"),
            "requisition_hc": _prop_obj("需求 HC 统计快照"),
            "onboarding_handoff": _prop_obj("入职交接单"),
            "handoff_id": _prop_str("标记爽约的交接单 ID"),
            "status": _prop_str("更新后的交接单状态"),
        },
    ),
    # ---------------- hiring_manager (7) ----------------
    "hm_get_department_hc_overview": _obj(
        {
            "items": _prop_arr("部门招聘需求与 HC 占用明细"),
            "total": _prop_int("需求数量"),
        },
        extra_required=["items", "total"],
    ),
    "hm_create_or_update_requisition": _obj(
        {
            "requisition": _prop_obj("招聘需求详情"),
            "approval": _prop_nullable_obj("触发预算/新增 HC 审批时生成的审批单"),
        },
        extra_required=["requisition"],
    ),
    "hm_list_department_candidates": _obj(
        {
            "items": _prop_arr("部门待筛选或流程中候选人列表"),
            "total": _prop_int("总条数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["items", "total", "limit", "offset"],
    ),
    "hm_submit_resume_screening": _obj(
        {
            "application": _prop_obj("初筛后的投递记录"),
        },
        extra_required=["application"],
    ),
    "hm_configure_interviewer_pool": _obj(
        {
            "requisition": _prop_obj("更新后的招聘需求（含面评团配置）"),
        },
        extra_required=["requisition"],
    ),
    "hm_get_candidate_evaluation_summary": _obj(
        {
            "application": _prop_obj("投递记录"),
            "candidate": _prop_obj("候选人信息"),
            "assessments": _prop_arr("测评结果列表"),
            "feedbacks": _prop_arr("已收集的面评列表"),
            "rounds_complete": _prop_bool("必需面试轮次是否全部完成"),
            "rounds_detail": _prop_arr("各轮次完成状态明细"),
            "background_check": _prop_nullable_obj("背调状态"),
        },
        extra_required=[
            "application",
            "candidate",
            "assessments",
            "feedbacks",
            "rounds_complete",
            "rounds_detail",
            "background_check",
        ],
    ),
    "hm_submit_level_and_comp_proposal": _obj(
        {
            "application": _prop_obj("写入定级与定薪建议后的投递记录"),
        },
        extra_required=["application"],
    ),
    # ---------------- interviewer (5) ----------------
    "iv_list_my_interviews": _obj(
        {
            "items": _prop_arr("我的面试排期列表"),
            "total": _prop_int("总条数"),
        },
        extra_required=["items", "total"],
    ),
    "iv_get_interview_brief": _obj(
        {
            "interview": _prop_obj("当前面试场次信息"),
            "requisition": _prop_obj("招聘需求摘要"),
            "candidate": _prop_obj("候选人信息（受盲评脱敏控制）"),
            "assessments": _prop_arr("候选人测评结果"),
            "blind_masked": _prop_bool("是否受盲评规则屏蔽同事面评"),
            "peer_feedbacks": _prop_arr("同行面评列表（未解锁前为空）"),
        },
        extra_required=[
            "interview",
            "requisition",
            "candidate",
            "assessments",
            "blind_masked",
            "peer_feedbacks",
        ],
    ),
    "iv_manage_availability_slots": _obj(
        {
            "items": _prop_arr("面试官空闲时段列表"),
            "total": _prop_int("时段总数"),
            "slot": _prop_obj("新增或锁定的时段记录"),
        },
    ),
    "iv_submit_feedback": _obj(
        {
            "feedback_id": _prop_str("提交的面评 ID"),
            "blind_unlocked": _prop_bool("提交后是否已解锁同轮盲评"),
            "application_feedbacks": _prop_arr("该投递下当前可见的面评列表"),
        },
        extra_required=["feedback_id", "blind_unlocked", "application_feedbacks"],
    ),
    "iv_report_candidate_no_show": _obj(
        {
            "interview_id": _prop_str("面试 ID"),
            "status": _prop_str("更新后的状态"),
            "note": _prop_str("缺席备注"),
        },
        extra_required=["interview_id", "status", "note"],
    ),
    # ---------------- approver (6) ----------------
    "apr_list_my_approvals": _obj(
        {
            "items": _prop_arr("审批单列表"),
            "total": _prop_int("总条数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["items", "total", "limit", "offset"],
    ),
    "apr_get_approval_detail": _obj(
        {
            "approval": _prop_obj("审批主单"),
            "nodes": _prop_arr("审批节点列表"),
            "business_context": _prop_obj("关联业务实体上下文"),
        },
        extra_required=["approval", "nodes", "business_context"],
    ),
    "apr_approve": _obj(
        {
            "approval": _prop_obj("审批主单最新状态"),
            "nodes": _prop_arr("审批节点列表"),
            "outcome": _prop_str("本次审批后流转结果"),
        },
        extra_required=["approval", "nodes", "outcome"],
    ),
    "apr_reject": _obj(
        {
            "approval": _prop_obj("审批主单最新状态"),
            "outcome": _prop_str("驳回后的业务结果"),
        },
        extra_required=["approval", "outcome"],
    ),
    "apr_delegate_approval": _obj(
        {
            "approval_id": _prop_str("审批单 ID"),
            "delegated_node": _prop_obj("转审后的节点记录"),
        },
        extra_required=["approval_id", "delegated_node"],
    ),
    "apr_get_budget_and_band_reference": _obj(
        {
            "budgets": _prop_arr("部门编制与预算使用明细"),
            "salary_bands": _prop_arr("职级薪资带宽参考表"),
        },
        extra_required=["budgets", "salary_bands"],
    ),
    # ---------------- vendor_ops (8) ----------------
    "vop_assign_assessment": _obj(
        {
            "assessment": _prop_obj("已派发的测评记录"),
        },
        extra_required=["assessment"],
    ),
    "vop_get_assessment_result": _obj(
        {
            "items": _prop_arr("测评结果列表"),
            "total": _prop_int("总条数"),
        },
        extra_required=["items", "total"],
    ),
    "vop_initiate_background_check": _obj(
        {
            "background_check": _prop_obj("发起的背调单"),
        },
        extra_required=["background_check"],
    ),
    "vop_handle_bgc_exception": _obj(
        {
            "background_check": _prop_obj("背调单详情"),
            "approval": _prop_obj("黄灯豁免审批单"),
        },
        extra_required=["background_check"],
    ),
    "vop_list_agencies": _obj(
        {
            "items": _prop_arr("猎头供应商列表"),
            "total": _prop_int("总条数"),
        },
        extra_required=["items", "total"],
    ),
    "vop_submit_agency_candidate": _obj(
        {
            "application": _prop_obj("新建投递记录"),
            "candidate": _prop_obj("候选人主档"),
            "ownership": _prop_obj("猎头归属保护期记录"),
        },
        extra_required=["application", "candidate", "ownership"],
    ),
    "vop_manage_agency_settlement": _obj(
        {
            "items": _prop_arr("猎头结算单列表"),
            "total": _prop_int("总条数"),
            "settlement": _prop_obj("更新后的猎头结算单"),
            "approval": _prop_obj("结算例外审批单"),
        },
    ),
    "vop_manage_referral_bonus": _obj(
        {
            "items": _prop_arr("内推奖金台账列表"),
            "total": _prop_int("总条数"),
            "referral_bonus": _prop_obj("批准发放后的内推奖金记录"),
        },
    ),
    # ---------------- campus_ops (6) ----------------
    "cmp_manage_event": _obj(
        {
            "items": _prop_arr("校招活动列表"),
            "total": _prop_int("总条数"),
            "event": _prop_obj("校招活动详情"),
            "event_id": _prop_str("关闭的活动 ID"),
            "status": _prop_str("活动最新状态"),
        },
    ),
    "cmp_batch_assign_participants": _obj(
        {
            "event_id": _prop_str("校招活动 ID"),
            "assigned": _prop_arr("本次分配成功的参会名单"),
            "count": _prop_int("分配成功人数"),
        },
        extra_required=["event_id", "assigned", "count"],
    ),
    "cmp_record_group_results": _obj(
        {
            "event_id": _prop_str("校招活动 ID"),
            "recorded_count": _prop_int("记录评审结果人数"),
            "summary": _prop_obj("各结论人数统计"),
        },
        extra_required=["event_id", "recorded_count", "summary"],
    ),
    "cmp_batch_issue_standard_offers": _obj(
        {
            "req_id": _prop_str("校招需求 ID"),
            "issued_count": _prop_int("批量发放 Offer 数量"),
            "offers": _prop_arr("生成的标准校招 Offer 列表"),
            "requisition_hc": _prop_obj("需求最新 HC 快照"),
        },
        extra_required=["req_id", "issued_count", "offers", "requisition_hc"],
    ),
    "cmp_get_event_dashboard": _obj(
        {
            "event": _prop_obj("校招活动详情"),
            "metrics": _prop_obj("签到率、通过率与转换率看板指标"),
        },
        extra_required=["event", "metrics"],
    ),
    "cmp_convert_waitlist": _obj(
        {
            "req_id": _prop_str("校招需求 ID"),
            "converted": _prop_arr("成功转正的候补候选人列表"),
            "count": _prop_int("成功转正人数"),
        },
        extra_required=["req_id", "converted", "count"],
    ),
    # ---------------- analytics (7) ----------------
    "ana_list_org_and_requisitions": _obj(
        {
            "departments": _prop_arr("匹配的部门树列表"),
            "requisitions": _prop_arr("匹配的招聘需求摘要列表"),
            "total_requisitions": _prop_int("匹配的需求总数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["departments", "requisitions", "total_requisitions", "limit", "offset"],
    ),
    "ana_get_bottleneck_and_loss_reasons": _obj(
        {
            "stage_dwell_days": _prop_obj("各阶段投递数量与平均停留天数"),
            "rejection_reasons": _prop_arr("淘汰原因分布列表"),
            "offer_loss_summary": _prop_obj("Offer 拒签、过期与超带宽统计"),
            "bgc_risk_summary": _prop_obj("背调各状态数量统计"),
        },
        extra_required=["stage_dwell_days", "rejection_reasons", "offer_loss_summary", "bgc_risk_summary"],
    ),
    "ana_get_hiring_funnel": _obj(
        {
            "total_applications": _prop_int("统计范围内总投递量"),
            "stage_counts": _prop_obj("各阶段人数分布"),
            "conversion_rates_pct": _prop_obj("各阶段转化率（百分比）"),
            "breakdown": _prop_arr("按部门或需求分组的漏斗明细"),
        },
        extra_required=["total_applications", "stage_counts", "conversion_rates_pct", "breakdown"],
    ),
    "ana_get_hc_and_ttf_metrics": _obj(
        {
            "summary": _prop_obj("HC 汇总与平均 TTF 指标"),
            "overdue_open_requisitions": _prop_arr("超时未关闭的需求列表"),
            "department_budgets": _prop_arr("各部门编制预算对照表"),
            "breakdown": _prop_arr("按部门分组的 HC 与 TTF 汇总明细"),
        },
        extra_required=["summary", "overdue_open_requisitions", "department_budgets", "breakdown"],
    ),
    "ana_get_channel_roi_report": _obj(
        {
            "channels": _prop_arr("各渠道转化与单人招聘成本明细"),
        },
        extra_required=["channels"],
    ),
    "ana_get_interviewer_sla_report": _obj(
        {
            "interviewers": _prop_arr("面试官反馈时效与通过率统计"),
            "overdue_items": _prop_arr("超时未提交的面评列表"),
        },
        extra_required=["interviewers", "overdue_items"],
    ),
    "ana_query_audit_logs": _obj(
        {
            "items": _prop_arr("审计日志列表"),
            "total": _prop_int("总条数"),
            "limit": _prop_int("分页大小"),
            "offset": _prop_int("分页偏移量"),
        },
        extra_required=["items", "total", "limit", "offset"],
    ),
    # ---------------- sim_admin (7) ----------------
    "sim_get_clock": _obj(
        {
            "last_job_run_iso": _prop_str("最近一次后台任务运行时间"),
        },
        extra_required=["last_job_run_iso"],
    ),
    "sim_advance_time": _obj(
        {
            "previous_clock": _prop_str("推进前的虚拟时钟"),
            "jobs_triggered": _prop_obj("时间推进触发的过期/结算定时任务摘要"),
        },
        extra_required=["previous_clock", "jobs_triggered"],
    ),
    "sim_candidate_interview_reply": _obj(
        {
            "interview_id": _prop_str("面试 ID"),
            "status": _prop_str("更新后的面试状态"),
            "note": _prop_nullable_str("候选人回复备注"),
        },
        extra_required=["interview_id", "status", "note"],
    ),
    "sim_assessment_callback": _obj(
        {
            "assessment": _prop_obj("回调更新后的测评记录"),
        },
        extra_required=["assessment"],
    ),
    "sim_bgc_callback": _obj(
        {
            "background_check": _prop_obj("回调更新后的背调记录"),
        },
        extra_required=["background_check"],
    ),
    "sim_candidate_offer_reply": _obj(
        {
            "offer": _prop_obj("候选人响应后的 Offer 记录"),
        },
        extra_required=["offer"],
    ),
    "sim_onboarding_and_state_control": _obj(
        {
            "onboarding_handoff": _prop_obj("更新后的入职交接单"),
            "requisition_hc": _prop_obj("关联需求 HC 快照"),
            "agency_settlement": _prop_nullable_obj("入职触发的猎头结算单"),
            "handoff_id": _prop_str("爽约标记时的交接单 ID"),
            "status": _prop_str("状态"),
            "probation_exit_date": _prop_str("试用期离职日期"),
            "affected_settlements": _prop_arr("被作废的猎头结算单列表"),
            "snapshot": _prop_obj("状态快照数据"),
        },
        required=["ok"],
    ),
}
