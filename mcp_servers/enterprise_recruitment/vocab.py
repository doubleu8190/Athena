"""招聘领域工具参数的取值枚举定义（Schema 描述与业务校验共用）。"""

from __future__ import annotations

REQUISITION_STATUSES = (
    "DRAFT",
    "PENDING_APPROVAL",
    "OPEN",
    "FROZEN",
    "FILLED",
    "CLOSED",
    "CANCELLED",
)

RECRUITMENT_TYPES = ("SOCIAL", "CAMPUS", "EXECUTIVE")

HC_TYPES = ("PLANNED", "BACKFILL", "INCREMENTAL")

PRIORITIES = ("P0_URGENT", "P1_HIGH", "P2_NORMAL")

JOB_FAMILIES = ("TECH", "HARDWARE", "PRODUCT", "SALES", "GNA")

LEVELS = ("P5", "P6", "P7", "P8", "P9", "M1", "M2", "M3")

SOURCE_CHANNELS = ("DIRECT", "JOB_BOARD", "REFERRAL", "AGENCY", "CAMPUS", "TALENT_POOL")

APPLICATION_STAGES = (
    "APPLIED",
    "SCREENING",
    "ASSESSMENT",
    "INTERVIEWING",
    "OFFER_DRAFT",
    "OFFER_APPROVAL",
    "OFFER_EXTENDED",
    "NEGOTIATING",
    "OFFER_ACCEPTED",
    "PRE_ONBOARDING",
    "ONBOARDED",
    "REJECTED",
    "WITHDRAWN",
    "NO_SHOW",
    "TALENT_POOLED",
)

ADVANCE_TARGET_STAGES = ("SCREENING", "ASSESSMENT", "INTERVIEWING", "OFFER_DRAFT")

POOL_CATEGORIES = ("SILVER_MEDALIST", "HIGH_POTENTIAL", "FUTURE_FIT", "DECLINED_OFFER")

INTERVIEW_ROUND_TYPES = ("TECH_1", "TECH_2", "HM_FINAL", "HR_FINAL", "EXEC_PANEL", "CAMPUS_GROUP")

INTERVIEW_MODES = ("ONSITE", "VIDEO")

INTERVIEW_STATUSES = (
    "SCHEDULED",
    "CANDIDATE_CONFIRMED",
    "RESCHEDULE_REQUESTED",
    "COMPLETED",
    "CANCELLED",
    "CANDIDATE_NO_SHOW",
)

FEEDBACK_RECOMMENDATIONS = ("STRONG_HIRE", "HIRE", "LEAN_NO_HIRE", "NO_HIRE")

RESUME_SCREENING_DECISIONS = ("PASS", "REJECT", "TRANSFER_SUGGEST")

APPROVAL_DECISION_FILTERS = ("PENDING", "HISTORY")

APPROVAL_BIZ_TYPES = ("REQ_INCREMENTAL", "OFFER_APPROVAL", "BGC_YELLOW_WAIVER", "AGENCY_EXCEPTION")

BGC_PACKAGE_LEVELS = ("STANDARD", "EXECUTIVE")

BGC_RESULT_STATUSES = ("GREEN", "YELLOW", "RED", "APPEAL_CLEARED")

AGENCY_STATUSES = ("ACTIVE", "SUSPENDED")

AGENCY_SETTLEMENT_STATUSES = (
    "LOCKED_IN_GUARANTEE",
    "ELIGIBLE",
    "PENDING_APPROVAL",
    "APPROVED_FOR_PAYMENT",
    "PAID",
    "VOIDED_PROBATION_EXIT",
)

OFFER_STATUSES = (
    "DRAFT",
    "PENDING_APPROVAL",
    "APPROVED",
    "EXTENDED",
    "NEGOTIATING",
    "ACCEPTED",
    "DECLINED",
    "EXPIRED",
    "REVOKED",
    "SUPERSEDED",
)

ASSESSMENT_STATUSES = (
    "ASSIGNED",
    "IN_PROGRESS",
    "PASSED",
    "FAILED",
    "EXPIRED",
    "CHEATING_FLAGGED",
)

BGC_STATUSES = (
    "INITIATED",
    "IN_PROGRESS",
    "GREEN",
    "YELLOW",
    "RED",
    "YELLOW_WAIVED",
    "APPEAL_PENDING",
    "APPEAL_CLEARED",
)

ONBOARDING_STATUSES = (
    "PRE_ONBOARDING",
    "READY",
    "ONBOARDED",
    "NO_SHOW",
    "WITHDRAWN",
    "PROBATION_EXITED",
)

APPROVAL_WORKFLOW_STATUSES = (
    "PENDING",
    "APPROVED",
    "REJECTED",
    "CANCELLED",
)

APPROVAL_NODE_DECISIONS = (
    "PENDING",
    "APPROVED",
    "REJECTED",
    "DELEGATED",
    "SKIPPED",
)

CAMPUS_EVENT_STATUSES = (
    "OPEN",
    "IN_PROGRESS",
    "COMPLETED",
    "CANCELLED",
)

REFERRAL_BONUS_STATUSES = (
    "PENDING_ONBOARD",
    "WAITING_PROBATION",
    "ELIGIBLE",
    "APPROVED",
    "INELIGIBLE_POLICY",
    "VOIDED",
)

CAMPUS_EVENT_TYPES = ("CAREER_TALK", "GROUP_INTERVIEW", "ASSESSMENT_SESSION")

ATTENDANCE_STATUSES = ("REGISTERED", "CHECKED_IN", "ABSENT")

EVALUATION_RESULTS = ("PASS", "WAITLIST", "FAIL")

AUDIT_RESULT_STATUSES = ("SUCCESS", "DENIED", "ERROR")

ANALYTICS_FUNNEL_GROUP_BY = ("NONE", "DEPARTMENT", "REQUISITION")

ANALYTICS_HC_GROUP_BY = ("NONE", "DEPARTMENT")

CANDIDATE_INTERVIEW_REPLIES = ("CONFIRM", "REQUEST_RESCHEDULE", "WITHDRAW")

CANDIDATE_OFFER_REPLIES = ("ACCEPT", "COUNTER_OFFER", "DECLINE")

ONBOARDING_CONTROL_ACTIONS = (
    "SUBMIT_MEDICAL",
    "REPORT_ONBOARDED",
    "MARK_NO_SHOW",
    "PROBATION_EXIT",
    "RESET_BASELINE",
    "DUMP_SNAPSHOT",
)

REQUISITION_ACTIONS = ("CREATE", "UPDATE", "FREEZE", "UNFREEZE", "CLOSE")

APPLICATION_ADVANCE_ACTIONS = ("ADVANCE", "REJECT", "TALENT_POOL")

TALENT_POOL_ACTIONS = ("SEARCH", "REACTIVATE")

INTERVIEW_SCHEDULE_ACTIONS = ("FIND_SLOTS", "SCHEDULE", "RESCHEDULE", "CANCEL")

AVAILABILITY_SLOT_ACTIONS = ("LIST", "ADD", "BLOCK")

OFFER_DRAFT_ACTIONS = ("CREATE", "SUBMIT_APPROVAL", "REVISE", "REVOKE")

OFFER_HANDOFF_ACTIONS = (
    "EXTEND_OFFER",
    "INITIATE_ONBOARDING",
    "UPDATE_ONBOARDING",
    "MARK_NO_SHOW",
)

BGC_EXCEPTION_ACTIONS = ("GET_REPORT", "REQUEST_YELLOW_WAIVER", "FILE_RED_APPEAL")

AGENCY_SETTLEMENT_ACTIONS = ("LIST", "CONFIRM_PAYMENT", "REQUEST_EXCEPTION")

REFERRAL_BONUS_ACTIONS = ("LIST", "APPROVE_PAYOUT")

CAMPUS_EVENT_ACTIONS = ("CREATE", "UPDATE", "CLOSE", "LIST")

TOOL_NAMES = (
    "rec_list_requisitions",
    "rec_submit_application",
    "rec_list_applications",
    "rec_get_application_detail",
    "rec_advance_or_reject_application",
    "rec_manage_talent_pool",
    "rec_schedule_interview",
    "rec_manage_offer_draft",
    "rec_issue_offer_and_handoff",
    "hm_get_department_hc_overview",
    "hm_create_or_update_requisition",
    "hm_list_department_candidates",
    "hm_submit_resume_screening",
    "hm_configure_interviewer_pool",
    "hm_get_candidate_evaluation_summary",
    "hm_submit_level_and_comp_proposal",
    "iv_list_my_interviews",
    "iv_get_interview_brief",
    "iv_manage_availability_slots",
    "iv_submit_feedback",
    "iv_report_candidate_no_show",
    "apr_list_my_approvals",
    "apr_get_approval_detail",
    "apr_approve",
    "apr_reject",
    "apr_delegate_approval",
    "apr_get_budget_and_band_reference",
    "vop_assign_assessment",
    "vop_get_assessment_result",
    "vop_initiate_background_check",
    "vop_handle_bgc_exception",
    "vop_list_agencies",
    "vop_submit_agency_candidate",
    "vop_manage_agency_settlement",
    "vop_manage_referral_bonus",
    "cmp_manage_event",
    "cmp_batch_assign_participants",
    "cmp_record_group_results",
    "cmp_batch_issue_standard_offers",
    "cmp_get_event_dashboard",
    "cmp_convert_waitlist",
    "ana_get_hiring_funnel",
    "ana_get_hc_and_ttf_metrics",
    "ana_get_channel_roi_report",
    "ana_get_interviewer_sla_report",
    "ana_query_audit_logs",
    "ana_list_org_and_requisitions",
    "ana_get_bottleneck_and_loss_reasons",
    "sim_get_clock",
    "sim_advance_time",
    "sim_candidate_interview_reply",
    "sim_assessment_callback",
    "sim_bgc_callback",
    "sim_candidate_offer_reply",
    "sim_onboarding_and_state_control",
)
