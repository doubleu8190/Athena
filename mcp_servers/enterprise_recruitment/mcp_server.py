"""中型企业完整招聘系统模拟 MCP Server（多 Profile 独立进程入口）。

支持 8 个独立职责 Profile（共 53 个工具），共享同一份 SQLite WAL 数据库，
所有诊断日志严格输出至 stderr，stdout 专供 JSON-RPC 2.0 协议流使用。

用法示例：
    python3 -m mcp_servers.enterprise_recruitment.mcp_server --profile recruiter --state-file /tmp/recruit.db
    python3 -m mcp_servers.enterprise_recruitment.mcp_server --reset-state --state-file /tmp/recruit.db
    python3 -m mcp_servers.enterprise_recruitment.mcp_server --advance-hours 24 --state-file /tmp/recruit.db
    python3 -m mcp_servers.enterprise_recruitment.mcp_server --dump-json /tmp/snap.json --state-file /tmp/recruit.db
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import tempfile
from pathlib import Path
from typing import Any

# 允许直接作为脚本执行（python3 mcp_servers/enterprise_recruitment/mcp_server.py）
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from mcp_servers.common import MCPServer, call_store, configure_stderr_logging
from mcp_servers.enterprise_recruitment.accounts import provision_role_accounts
from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.services.analytics_service import AnalyticsService
from mcp_servers.enterprise_recruitment.services.candidate_service import CandidateService
from mcp_servers.enterprise_recruitment.services.interview_service import InterviewService
from mcp_servers.enterprise_recruitment.services.offer_bgc_service import OfferBgcService
from mcp_servers.enterprise_recruitment.services.requisition_service import RequisitionService
from mcp_servers.enterprise_recruitment.services.simulation_service import SimulationService
from mcp_servers.enterprise_recruitment.tool_parameters import TOOL_PARAMETERS
from mcp_servers.enterprise_recruitment.services.vendor_campus_service import VendorCampusService

VALID_PROFILES = (
    "recruiter",
    "hiring_manager",
    "interviewer",
    "approver",
    "vendor_ops",
    "campus_ops",
    "analytics",
    "sim_admin",
)

ENV_DB_PATH = "ENTERPRISE_RECRUITMENT_DB_PATH"
DEFAULT_DB_DIR = "athena-enterprise-recruitment"
DEFAULT_DB_FILENAME = "state.db"


def resolve_db_path(cli_state_file: str | None) -> Path:
    """按 CLI --state-file > 环境变量 > 临时目录默认路径解析 SQLite 文件路径。"""
    if cli_state_file and cli_state_file.strip():
        return Path(cli_state_file.strip()).expanduser().resolve()
    env_value = os.environ.get(ENV_DB_PATH, "").strip()
    if env_value:
        return Path(env_value).expanduser().resolve()
    return (Path(tempfile.gettempdir()) / DEFAULT_DB_DIR / DEFAULT_DB_FILENAME).resolve()


def _register_recruiter_tools(
    server: MCPServer,
    req_svc: RequisitionService,
    cand_svc: CandidateService,
    iv_svc: InterviewService,
    offer_svc: OfferBgcService,
) -> None:
    """注册 recruiter Profile 的 9 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["rec_list_requisitions"])
    def rec_list_requisitions(
        operator_id: str,
        department_id: str | None = None,
        status: str | None = None,
        recruitment_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询招聘需求列表（支持按部门、status（DRAFT / PENDING_APPROVAL / OPEN / FROZEN / FILLED / CLOSED / CANCELLED）、recruitment_type（SOCIAL / CAMPUS / EXECUTIVE）筛选）。"""
        return call_store(
            lambda: req_svc.rec_list_requisitions(
                operator_id=operator_id,
                department_id=department_id,
                status=status,
                recruitment_type=recruitment_type,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_submit_application"])
    def rec_submit_application(
        operator_id: str,
        req_id: str,
        candidate_payload: dict,
        source_channel: str = "DIRECT",
        referrer_employee_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """录入候选人并创建投递记录（执行黑名单、查重、冷却期与归属期校验）。source_channel 可选 DIRECT / JOB_BOARD / REFERRAL / AGENCY / CAMPUS / TALENT_POOL；candidate_payload 至少包含 name、phone、email。"""
        return call_store(
            lambda: cand_svc.rec_submit_application(
                operator_id=operator_id,
                req_id=req_id,
                candidate_payload=candidate_payload,
                source_channel=source_channel,
                referrer_employee_id=referrer_employee_id,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_list_applications"])
    def rec_list_applications(
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        source_channel: str | None = None,
        keyword: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询投递列表（支持按需求、stage、source_channel 与关键词过滤）。"""
        return call_store(
            lambda: cand_svc.rec_list_applications(
                operator_id=operator_id,
                req_id=req_id,
                stage=stage,
                source_channel=source_channel,
                keyword=keyword,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_get_application_detail"])
    def rec_get_application_detail(operator_id: str, application_id: str) -> dict[str, Any]:
        """查看单个投递的全景详情（含简历、笔试、面试、Offer、背调与入职交接）。"""
        return call_store(
            lambda: cand_svc.rec_get_application_detail(
                operator_id=operator_id,
                application_id=application_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_advance_or_reject_application"])
    def rec_advance_or_reject_application(
        operator_id: str,
        application_id: str,
        action: str,
        target_stage: str | None = None,
        reason: str = "",
        pool_category: str = "SILVER_MEDALIST",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """推进投递阶段（ADVANCE）、淘汰（REJECT，写入 90 天冷却期）或转入人才库（TALENT_POOL）。

        action 可选：ADVANCE / REJECT / TALENT_POOL；target_stage 仅在 ADVANCE 时使用，可选 SCREENING / ASSESSMENT / INTERVIEWING / OFFER_DRAFT。
        pool_category 可选：SILVER_MEDALIST / HIGH_POTENTIAL / FUTURE_FIT / DECLINED_OFFER。
        """
        return call_store(
            lambda: cand_svc.rec_advance_or_reject_application(
                operator_id=operator_id,
                application_id=application_id,
                action=action,
                target_stage=target_stage,
                reason=reason,
                pool_category=pool_category,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_manage_talent_pool"])
    def rec_manage_talent_pool(
        operator_id: str,
        action: str,
        skills: list | None = None,
        pool_category: str | None = None,
        candidate_id: str | None = None,
        target_req_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """检索人才库（SEARCH）或从人才库激活候选人投递至新岗位（REACTIVATE，校验冷却期）。"""
        return call_store(
            lambda: cand_svc.rec_manage_talent_pool(
                operator_id=operator_id,
                action=action,
                skills=skills,
                pool_category=pool_category,
                candidate_id=candidate_id,
                target_req_id=target_req_id,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_schedule_interview"])
    def rec_schedule_interview(
        operator_id: str,
        action: str,
        application_id: str | None = None,
        round_type: str | None = None,
        interviewer_ids: list | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        mode: str = "VIDEO",
        room_id: str | None = None,
        interview_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询可约时段（FIND_SLOTS）、安排（SCHEDULE）、改期（RESCHEDULE）或取消（CANCEL）面试。

        round_type 可选：TECH_1 / TECH_2 / HM_FINAL / HR_FINAL / EXEC_PANEL / CAMPUS_GROUP；mode 可选：ONSITE / VIDEO。
        校验笔试门禁、利益冲突及排期冲突。
        """
        return call_store(
            lambda: iv_svc.rec_schedule_interview(
                operator_id=operator_id,
                action=action,
                application_id=application_id,
                round_type=round_type,
                interviewer_ids=interviewer_ids,
                start_at=start_at,
                end_at=end_at,
                mode=mode,
                room_id=room_id,
                interview_id=interview_id,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_manage_offer_draft"])
    def rec_manage_offer_draft(
        operator_id: str,
        action: str,
        application_id: str,
        offer_id: str | None = None,
        level: str | None = None,
        monthly_salary_cny: float | None = None,
        salary_months: int = 15,
        sign_on_bonus_cny: float = 0.0,
        equity_shares: int = 0,
        probation_months: int = 6,
        planned_start_date: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """创建（CREATE）/ 修订（REVISE）Offer 草案、提交审批（SUBMIT_APPROVAL）或撤回（REVOKE），按薪资带宽分位自动路由 2/3/4 级审批链。"""
        return call_store(
            lambda: offer_svc.rec_manage_offer_draft(
                operator_id=operator_id,
                action=action,
                application_id=application_id,
                offer_id=offer_id,
                level=level,
                monthly_salary_cny=monthly_salary_cny,
                salary_months=salary_months,
                sign_on_bonus_cny=sign_on_bonus_cny,
                equity_shares=equity_shares,
                probation_months=probation_months,
                planned_start_date=planned_start_date,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["rec_issue_offer_and_handoff"])
    def rec_issue_offer_and_handoff(
        operator_id: str,
        action: str,
        application_id: str,
        offer_id: str | None = None,
        mentor_employee_id: str | None = None,
        laptop_spec: str = "MacBook Pro 14 M4 32G",
        planned_start_date: str | None = None,
        documents_verified: bool | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """签发已批准 Offer（EXTEND_OFFER）、发起待入职交接（INITIATE_ONBOARDING）、
        更新交接（UPDATE_ONBOARDING）或登记爽约（MARK_NO_SHOW）。
        签发时预留编制，发起交接时校验 Offer 接受状态与背调结果。
        """
        return call_store(
            lambda: offer_svc.rec_issue_offer_and_handoff(
                operator_id=operator_id,
                action=action,
                application_id=application_id,
                offer_id=offer_id,
                mentor_employee_id=mentor_employee_id,
                laptop_spec=laptop_spec,
                planned_start_date=planned_start_date,
                documents_verified=documents_verified,
                idempotency_key=idempotency_key,
            )
        )


def _register_hiring_manager_tools(
    server: MCPServer,
    req_svc: RequisitionService,
    cand_svc: CandidateService,
    iv_svc: InterviewService,
) -> None:
    """注册 hiring_manager Profile 的 7 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["hm_get_department_hc_overview"])
    def hm_get_department_hc_overview(
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
    ) -> dict[str, Any]:
        """查询所辖部门的编制预算、已用/预占/剩余 HC 与冻结状态（受部门 ABAC 限制）。"""
        return call_store(
            lambda: req_svc.hm_get_department_hc_overview(
                operator_id=operator_id,
                department_id=department_id,
                fiscal_quarter=fiscal_quarter,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_create_or_update_requisition"])
    def hm_create_or_update_requisition(
        operator_id: str,
        action: str,
        req_id: str | None = None,
        department_id: str | None = None,
        job_title: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
        hc_type: str = "PLANNED",
        hc_total: int = 1,
        city: str = "上海",
        recruitment_type: str = "SOCIAL",
        priority: str = "P1_HIGH",
        assessment_required: bool = False,
        assessment_pass_score: float | None = None,
        required_interview_rounds: list | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """创建（CREATE）、编辑（UPDATE）、冻结（FREEZE）、解冻（UNFREEZE）或关闭（CLOSE）本部门招聘需求。

        CREATE 必须提供 department_id、job_title、job_family 和 level；job_family 可选 TECH / HARDWARE / PRODUCT / SALES / GNA，level 可选 P5–P9、M1–M3。
        hc_type 可选 PLANNED / BACKFILL / INCREMENTAL，recruitment_type 可选 SOCIAL / CAMPUS / EXECUTIVE，priority 可选 P0_URGENT / P1_HIGH / P2_NORMAL。
        创建与编辑时校验编制冻结与审批条件。
        """
        return call_store(
            lambda: req_svc.hm_create_or_update_requisition(
                operator_id=operator_id,
                action=action,
                req_id=req_id,
                department_id=department_id,
                job_title=job_title,
                job_family=job_family,
                level=level,
                hc_type=hc_type,
                hc_total=hc_total,
                city=city,
                recruitment_type=recruitment_type,
                priority=priority,
                assessment_required=assessment_required,
                assessment_pass_score=assessment_pass_score,
                required_interview_rounds=required_interview_rounds,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_list_department_candidates"])
    def hm_list_department_candidates(
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查看所辖部门岗位下的候选人投递列表（受部门 ABAC 限制）；stage 可选值同投递阶段枚举。"""
        return call_store(
            lambda: cand_svc.hm_list_department_candidates(
                operator_id=operator_id,
                req_id=req_id,
                stage=stage,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_submit_resume_screening"])
    def hm_submit_resume_screening(
        operator_id: str,
        application_id: str,
        decision: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """对本部门待筛选简历提交初筛决定（decision 可选：PASS / REJECT / TRANSFER_SUGGEST）。"""
        return call_store(
            lambda: cand_svc.hm_submit_resume_screening(
                operator_id=operator_id,
                application_id=application_id,
                decision=decision,
                comment=comment,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_configure_interviewer_pool"])
    def hm_configure_interviewer_pool(
        operator_id: str,
        req_id: str,
        interviewer_ids: list,
        required_interview_rounds: list | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """配置本部门招聘需求的默认面试官池与必面轮次。"""
        return call_store(
            lambda: req_svc.hm_configure_interviewer_pool(
                operator_id=operator_id,
                req_id=req_id,
                interviewer_ids=interviewer_ids,
                required_interview_rounds=required_interview_rounds,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_get_candidate_evaluation_summary"])
    def hm_get_candidate_evaluation_summary(
        operator_id: str,
        application_id: str,
    ) -> dict[str, Any]:
        """查看本部门候选人的笔试与多轮面试综合评估汇总（含各维度均分与推荐分布）。"""
        return call_store(
            lambda: iv_svc.hm_get_candidate_evaluation_summary(
                operator_id=operator_id,
                application_id=application_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["hm_submit_level_and_comp_proposal"])
    def hm_submit_level_and_comp_proposal(
        operator_id: str,
        application_id: str,
        proposed_level: str,
        proposed_monthly_salary_cny: float,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """提交候选人建议定级（proposed_level 可选 P5–P9、M1–M3）与薪资方案（校验必面轮次完整，供 HR 起草 Offer 参考）。"""
        return call_store(
            lambda: iv_svc.hm_submit_level_and_comp_proposal(
                operator_id=operator_id,
                application_id=application_id,
                proposed_level=proposed_level,
                proposed_monthly_salary_cny=proposed_monthly_salary_cny,
                justification=justification,
                idempotency_key=idempotency_key,
            )
        )


def _register_interviewer_tools(server: MCPServer, iv_svc: InterviewService) -> None:
    """注册 interviewer Profile 的 5 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["iv_list_my_interviews"])
    def iv_list_my_interviews(
        operator_id: str,
        status: str | None = None,
        date_from: str | None = None,
        date_to: str | None = None,
    ) -> dict[str, Any]:
        """查询指派给当前面试官的面试场次列表；status 可选 SCHEDULED / CANDIDATE_CONFIRMED / RESCHEDULE_REQUESTED / COMPLETED / CANCELLED / CANDIDATE_NO_SHOW。"""
        return call_store(
            lambda: iv_svc.iv_list_my_interviews(
                operator_id=operator_id,
                status=status,
                date_from=date_from,
                date_to=date_to,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["iv_get_interview_brief"])
    def iv_get_interview_brief(operator_id: str, interview_id: str) -> dict[str, Any]:
        """获取单场面试简报（强制脱敏期望薪资/猎头费用，未提交面评前屏蔽同场他人面评）。"""
        return call_store(
            lambda: iv_svc.iv_get_interview_brief(
                operator_id=operator_id,
                interview_id=interview_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["iv_manage_availability_slots"])
    def iv_manage_availability_slots(
        operator_id: str,
        action: str,
        start_at: str | None = None,
        end_at: str | None = None,
        slot_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询（LIST）、新增（ADD）或屏蔽（BLOCK）本人的面试官空闲时段。"""
        return call_store(
            lambda: iv_svc.iv_manage_availability_slots(
                operator_id=operator_id,
                action=action,
                start_at=start_at,
                end_at=end_at,
                slot_id=slot_id,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["iv_submit_feedback"])
    def iv_submit_feedback(
        operator_id: str,
        interview_id: str,
        recommendation: str,
        overall_score: float,
        dimension_scores: dict,
        strengths: str,
        concerns: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """提交结构化面评。recommendation 支持 STRONG_HIRE（强烈推荐）、HIRE（建议录用）、
        LEAN_NO_HIRE（倾向不录用）和 NO_HIRE（不录用）。
        校验逾期和重复提交，全员交齐后自动完结本场面试。
        """
        return call_store(
            lambda: iv_svc.iv_submit_feedback(
                operator_id=operator_id,
                interview_id=interview_id,
                recommendation=recommendation,
                overall_score=overall_score,
                dimension_scores=dimension_scores,
                strengths=strengths,
                concerns=concerns,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["iv_report_candidate_no_show"])
    def iv_report_candidate_no_show(
        operator_id: str,
        interview_id: str,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """上报候选人爽约并释放当前场次所占时段与会议室。"""
        return call_store(
            lambda: iv_svc.iv_report_candidate_no_show(
                operator_id=operator_id,
                interview_id=interview_id,
                note=note,
                idempotency_key=idempotency_key,
            )
        )


def _register_approver_tools(server: MCPServer, req_svc: RequisitionService) -> None:
    """注册 approver Profile 的 6 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["apr_list_my_approvals"])
    def apr_list_my_approvals(
        operator_id: str,
        decision_filter: str = "PENDING",
        biz_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询本人待审批或已处理的审批单列表（涵盖需求、Offer、背调例外、结算、内推）。decision_filter 可选 PENDING / HISTORY，biz_type 可选 REQ_INCREMENTAL / OFFER_APPROVAL / BGC_YELLOW_WAIVER / AGENCY_EXCEPTION。"""
        return call_store(
            lambda: req_svc.apr_list_my_approvals(
                operator_id=operator_id,
                decision_filter=decision_filter,
                biz_type=biz_type,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["apr_get_approval_detail"])
    def apr_get_approval_detail(operator_id: str, approval_id: str) -> dict[str, Any]:
        """查看审批单完整上下文（含业务对象快照与全链路节点审批记录）。"""
        return call_store(
            lambda: req_svc.apr_get_approval_detail(
                operator_id=operator_id,
                approval_id=approval_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["apr_approve"])
    def apr_approve(
        operator_id: str,
        approval_id: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批准当前待办审批节点（执行 SoD 禁止自批/重复审批，终审通过自动回调业务状态）。"""
        return call_store(
            lambda: req_svc.apr_approve(
                operator_id=operator_id,
                approval_id=approval_id,
                comment=comment,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["apr_reject"])
    def apr_reject(
        operator_id: str,
        approval_id: str,
        reason: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """驳回审批单并自动回调关联业务单据状态。"""
        return call_store(
            lambda: req_svc.apr_reject(
                operator_id=operator_id,
                approval_id=approval_id,
                reason=reason,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["apr_delegate_approval"])
    def apr_delegate_approval(
        operator_id: str,
        approval_id: str,
        delegate_to_employee_id: str,
        reason: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """将当前审批节点转签给具备对应审批资格的同事（禁止转签给自己或发起人）。"""
        return call_store(
            lambda: req_svc.apr_delegate_approval(
                operator_id=operator_id,
                approval_id=approval_id,
                delegate_to_employee_id=delegate_to_employee_id,
                reason=reason,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["apr_get_budget_and_band_reference"])
    def apr_get_budget_and_band_reference(
        operator_id: str,
        department_id: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
    ) -> dict[str, Any]:
        """查询部门编制预算与职级薪资带宽参考（辅助审批决策）。"""
        return call_store(
            lambda: req_svc.apr_get_budget_and_band_reference(
                operator_id=operator_id,
                department_id=department_id,
                job_family=job_family,
                level=level,
            )
        )


def _register_vendor_ops_tools(
    server: MCPServer,
    cand_svc: CandidateService,
    iv_svc: InterviewService,
    offer_svc: OfferBgcService,
    vc_svc: VendorCampusService,
) -> None:
    """注册 vendor_ops Profile 的 8 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["vop_assign_assessment"])
    def vop_assign_assessment(
        operator_id: str,
        application_id: str,
        test_template: str,
        valid_hours: float = 96.0,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """向候选人派发在线笔试/测评邀请并设定截止时间。"""
        return call_store(
            lambda: iv_svc.vop_assign_assessment(
                operator_id=operator_id,
                application_id=application_id,
                test_template=test_template,
                valid_hours=valid_hours,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_get_assessment_result"])
    def vop_get_assessment_result(
        operator_id: str,
        application_id: str | None = None,
        assessment_id: str | None = None,
    ) -> dict[str, Any]:
        """查询候选人笔试/测评成绩、作弊标记与报告摘要。"""
        return call_store(
            lambda: iv_svc.vop_get_assessment_result(
                operator_id=operator_id,
                application_id=application_id,
                assessment_id=assessment_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_initiate_background_check"])
    def vop_initiate_background_check(
        operator_id: str,
        application_id: str,
        vendor_name: str = "全景背调",
        package_level: str = "STANDARD",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """发起第三方背调（强制校验候选人已签署背调授权）。"""
        return call_store(
            lambda: offer_svc.vop_initiate_background_check(
                operator_id=operator_id,
                application_id=application_id,
                vendor_name=vendor_name,
                package_level=package_level,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_handle_bgc_exception"])
    def vop_handle_bgc_exception(
        operator_id: str,
        action: str,
        bgc_id: str,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查看背调分项报告（GET_REPORT）、对黄灯发起特批审批（REQUEST_YELLOW_WAIVER）或对红灯发起申诉复核（FILE_RED_APPEAL）。"""
        return call_store(
            lambda: offer_svc.vop_handle_bgc_exception(
                operator_id=operator_id,
                action=action,
                bgc_id=bgc_id,
                justification=justification,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_list_agencies"])
    def vop_list_agencies(
        operator_id: str,
        status: str | None = None,
    ) -> dict[str, Any]:
        """查询合作猎头供应商列表（含费率、归属期、保证期与当前合同状态；status 可选 ACTIVE / SUSPENDED）。"""
        return call_store(
            lambda: vc_svc.vop_list_agencies(
                operator_id=operator_id,
                status=status,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_submit_agency_candidate"])
    def vop_submit_agency_candidate(
        operator_id: str,
        agency_id: str,
        req_id: str,
        candidate_payload: dict,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """猎头推荐候选人入库并投递（校验供应商状态、黑名单、冷却期与归属期归属冲突）。"""
        return call_store(
            lambda: cand_svc.vop_submit_agency_candidate(
                operator_id=operator_id,
                agency_id=agency_id,
                req_id=req_id,
                candidate_payload=candidate_payload,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_manage_agency_settlement"])
    def vop_manage_agency_settlement(
        operator_id: str,
        action: str,
        settlement_id: str | None = None,
        agency_id: str | None = None,
        status: str | None = None,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询猎头结算单（LIST）、保证期届满后确认付款（CONFIRM_PAYMENT）或申请例外审批（REQUEST_EXCEPTION）。"""
        return call_store(
            lambda: vc_svc.vop_manage_agency_settlement(
                operator_id=operator_id,
                action=action,
                settlement_id=settlement_id,
                agency_id=agency_id,
                status=status,
                note=note,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["vop_manage_referral_bonus"])
    def vop_manage_referral_bonus(
        operator_id: str,
        action: str,
        bonus_id: str | None = None,
        status: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询内推奖金（LIST）或批准发放（APPROVE_PAYOUT）。批准时检查试用期与内推人资格。"""
        return call_store(
            lambda: vc_svc.vop_manage_referral_bonus(
                operator_id=operator_id,
                action=action,
                bonus_id=bonus_id,
                status=status,
                idempotency_key=idempotency_key,
            )
        )


def _register_campus_ops_tools(server: MCPServer, vc_svc: VendorCampusService) -> None:
    """注册 campus_ops Profile 的 6 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["cmp_manage_event"])
    def cmp_manage_event(
        operator_id: str,
        action: str,
        event_id: str | None = None,
        event_name: str | None = None,
        school: str | None = None,
        city: str | None = None,
        event_type: str = "GROUP_INTERVIEW",
        req_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        capacity: int = 12,
        interviewer_ids: list | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """创建（CREATE）、更新（UPDATE）、关闭（CLOSE）或列出（LIST）校园招聘场次；event_type 可选 CAREER_TALK / GROUP_INTERVIEW / ASSESSMENT_SESSION。"""
        return call_store(
            lambda: vc_svc.cmp_manage_event(
                operator_id=operator_id,
                action=action,
                event_id=event_id,
                event_name=event_name,
                school=school,
                city=city,
                event_type=event_type,
                req_id=req_id,
                start_at=start_at,
                end_at=end_at,
                capacity=capacity,
                interviewer_ids=interviewer_ids,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["cmp_batch_assign_participants"])
    def cmp_batch_assign_participants(
        operator_id: str,
        event_id: str,
        application_ids: list,
        batch_group: str = "GROUP-A",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批量将校招投递分配到指定校招场次（校验容量上限）。"""
        return call_store(
            lambda: vc_svc.cmp_batch_assign_participants(
                operator_id=operator_id,
                event_id=event_id,
                application_ids=application_ids,
                batch_group=batch_group,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["cmp_record_group_results"])
    def cmp_record_group_results(
        operator_id: str,
        event_id: str,
        results: list,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批量录入校招群面结果并推进投递阶段。results 每项包含 application_id、evaluation_result（PASS / WAITLIST / FAIL）、attendance_status（REGISTERED / CHECKED_IN / ABSENT）、score 和 note。"""
        return call_store(
            lambda: vc_svc.cmp_record_group_results(
                operator_id=operator_id,
                event_id=event_id,
                results=results,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["cmp_batch_issue_standard_offers"])
    def cmp_batch_issue_standard_offers(
        operator_id: str,
        req_id: str,
        application_ids: list,
        planned_start_date: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """按校招标准包批量发放 Offer 并原子扣减预占编制（HC 不足整体回滚）。"""
        return call_store(
            lambda: vc_svc.cmp_batch_issue_standard_offers(
                operator_id=operator_id,
                req_id=req_id,
                application_ids=application_ids,
                planned_start_date=planned_start_date,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["cmp_get_event_dashboard"])
    def cmp_get_event_dashboard(operator_id: str, event_id: str) -> dict[str, Any]:
        """查看校招场次看板（报名/到场/通过/候补/淘汰人数与关联需求 HC 余量）。"""
        return call_store(
            lambda: vc_svc.cmp_get_event_dashboard(
                operator_id=operator_id,
                event_id=event_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["cmp_convert_waitlist"])
    def cmp_convert_waitlist(
        operator_id: str,
        req_id: str,
        count: int = 1,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """从指定校招需求的候补池按排序递补转正。"""
        return call_store(
            lambda: vc_svc.cmp_convert_waitlist(
                operator_id=operator_id,
                req_id=req_id,
                count=count,
                idempotency_key=idempotency_key,
            )
        )


def _register_analytics_tools(server: MCPServer, ana_svc: AnalyticsService) -> None:
    """注册 analytics Profile 的 5 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["ana_get_hiring_funnel"])
    def ana_get_hiring_funnel(
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
    ) -> dict[str, Any]:
        """统计招聘全漏斗各阶段人数与转化率。"""
        return call_store(
            lambda: ana_svc.ana_get_hiring_funnel(
                operator_id=operator_id,
                department_id=department_id,
                req_id=req_id,
                recruitment_type=recruitment_type,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["ana_get_hc_and_ttf_metrics"])
    def ana_get_hc_and_ttf_metrics(
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
    ) -> dict[str, Any]:
        """统计编制达成率（HC Fill Rate）与平均招聘周期（TTF）。"""
        return call_store(
            lambda: ana_svc.ana_get_hc_and_ttf_metrics(
                operator_id=operator_id,
                department_id=department_id,
                fiscal_quarter=fiscal_quarter,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["ana_get_channel_roi_report"])
    def ana_get_channel_roi_report(
        operator_id: str,
        department_id: str | None = None,
    ) -> dict[str, Any]:
        """统计各招聘渠道投递量、录用量、转化率、总费用与单人获客成本（CPH）。"""
        return call_store(
            lambda: ana_svc.ana_get_channel_roi_report(
                operator_id=operator_id,
                department_id=department_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["ana_get_interviewer_sla_report"])
    def ana_get_interviewer_sla_report(
        operator_id: str,
        department_id: str | None = None,
    ) -> dict[str, Any]:
        """统计面试官面评提交及时率、超期率与平均提交时长（SLA 报表）。"""
        return call_store(
            lambda: ana_svc.ana_get_interviewer_sla_report(
                operator_id=operator_id,
                department_id=department_id,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["ana_query_audit_logs"])
    def ana_query_audit_logs(
        operator_id: str,
        entity_id: str | None = None,
        target_operator_id: str | None = None,
        result_status: str | None = None,
        tool_name: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询不可变操作审计日志（支持按实体、操作人、结果状态 SUCCESS / DENIED / ERROR、工具名过滤）。"""
        return call_store(
            lambda: ana_svc.ana_query_audit_logs(
                operator_id=operator_id,
                entity_id=entity_id,
                target_operator_id=target_operator_id,
                result_status=result_status,
                tool_name=tool_name,
                limit=limit,
                offset=offset,
            )
        )


def _register_sim_admin_tools(server: MCPServer, sim_svc: SimulationService) -> None:
    """注册 sim_admin Profile 的 7 个工具。"""

    @server.tool(parameters=TOOL_PARAMETERS["sim_get_clock"])
    def sim_get_clock() -> dict[str, Any]:
        """获取当前仿真虚拟时钟时间。"""
        return call_store(sim_svc.sim_get_clock)

    @server.tool(parameters=TOOL_PARAMETERS["sim_advance_time"])
    def sim_advance_time(
        delta_hours: float | None = None,
        delta_days: float | None = None,
        target_iso: str | None = None,
    ) -> dict[str, Any]:
        """推进虚拟时钟并自动触发定时事件（Offer 过期释放 HC、笔试超时、保证期/试用期达标）。"""
        return call_store(
            lambda: sim_svc.sim_advance_time(
                delta_hours=delta_hours,
                delta_days=delta_days,
                target_iso=target_iso,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["sim_candidate_interview_reply"])
    def sim_candidate_interview_reply(
        interview_id: str,
        reply: str,
        note: str = "",
    ) -> dict[str, Any]:
        """模拟候选人对面试邀请的回复（CONFIRM / REQUEST_RESCHEDULE / WITHDRAW）。"""
        return call_store(
            lambda: sim_svc.sim_candidate_interview_reply(
                interview_id=interview_id,
                reply=reply,
                note=note,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["sim_assessment_callback"])
    def sim_assessment_callback(
        assessment_id: str,
        score: float,
        cheating_flagged: bool = False,
        report_summary: str = "",
    ) -> dict[str, Any]:
        """模拟第三方笔试平台成绩回调（自动判定通过/失败/作弊并推进投递状态）。"""
        return call_store(
            lambda: sim_svc.sim_assessment_callback(
                assessment_id=assessment_id,
                score=score,
                cheating_flagged=cheating_flagged,
                report_summary=report_summary,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["sim_bgc_callback"])
    def sim_bgc_callback(
        bgc_id: str,
        result: str,
        items_json: dict | str,
        risk_summary: str = "",
    ) -> dict[str, Any]:
        """模拟第三方背调机构报告回传（GREEN / YELLOW / RED / APPEAL_CLEARED）。"""
        return call_store(
            lambda: sim_svc.sim_bgc_callback(
                bgc_id=bgc_id,
                result=result,
                items_json=items_json,
                risk_summary=risk_summary,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["sim_candidate_offer_reply"])
    def sim_candidate_offer_reply(
        offer_id: str,
        reply: str,
        counter_salary_cny: float | None = None,
        note: str = "",
    ) -> dict[str, Any]:
        """模拟候选人对 Offer 的回复（ACCEPT / DECLINE / COUNTER_OFFER）。"""
        return call_store(
            lambda: sim_svc.sim_candidate_offer_reply(
                offer_id=offer_id,
                reply=reply,
                counter_salary_cny=counter_salary_cny,
                note=note,
            )
        )

    @server.tool(parameters=TOOL_PARAMETERS["sim_onboarding_and_state_control"])
    def sim_onboarding_and_state_control(
        action: str,
        handoff_id: str | None = None,
        medical_passed: bool | None = None,
        exit_date: str | None = None,
    ) -> dict[str, Any]:
        """模拟体检回调、入职报到（转正式员工+生成猎头结算/内推奖金单）、入职爽约、试用期离职与全库重置/快照。action 可选：SUBMIT_MEDICAL / REPORT_ONBOARDED / MARK_NO_SHOW / PROBATION_EXIT / RESET_BASELINE / DUMP_SNAPSHOT。"""
        return call_store(
            lambda: sim_svc.sim_onboarding_and_state_control(
                action=action,
                handoff_id=handoff_id,
                medical_passed=medical_passed,
                exit_date=exit_date,
            )
        )


def build_server(
    profile: str,
    db: RecruitmentDB,
    *,
    bound_operator: str | None = None,
) -> MCPServer:
    """按指定 Profile 构建独立 MCPServer 实例并仅注册该 Profile 的工具子集。"""
    if profile not in VALID_PROFILES:
        raise ValueError(f"Unsupported profile: {profile!r}. Must be one of {VALID_PROFILES}.")

    server = MCPServer(f"enterprise_recruitment_{profile}")
    req_svc = RequisitionService(db, bound_operator=bound_operator)
    cand_svc = CandidateService(db, bound_operator=bound_operator)
    iv_svc = InterviewService(db, bound_operator=bound_operator)
    offer_svc = OfferBgcService(db, bound_operator=bound_operator)
    vc_svc = VendorCampusService(db, bound_operator=bound_operator)
    ana_svc = AnalyticsService(db, bound_operator=bound_operator)
    sim_svc = SimulationService(db)

    if profile == "recruiter":
        _register_recruiter_tools(server, req_svc, cand_svc, iv_svc, offer_svc)
    elif profile == "hiring_manager":
        _register_hiring_manager_tools(server, req_svc, cand_svc, iv_svc)
    elif profile == "interviewer":
        _register_interviewer_tools(server, iv_svc)
    elif profile == "approver":
        _register_approver_tools(server, req_svc)
    elif profile == "vendor_ops":
        _register_vendor_ops_tools(server, cand_svc, iv_svc, offer_svc, vc_svc)
    elif profile == "campus_ops":
        _register_campus_ops_tools(server, vc_svc)
    elif profile == "analytics":
        _register_analytics_tools(server, ana_svc)
    elif profile == "sim_admin":
        _register_sim_admin_tools(server, sim_svc)

    return server


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    """解析 CLI 参数。"""
    parser = argparse.ArgumentParser(
        description="中型企业完整招聘系统模拟 MCP Server（多 Profile 独立进程）"
    )
    parser.add_argument(
        "--profile",
        choices=list(VALID_PROFILES),
        default=None,
        help="要启动的 MCP Server Profile（启动 stdio 服务时必填）",
    )
    parser.add_argument(
        "--state-file",
        default=None,
        help=f"SQLite 状态文件路径（默认读取环境变量 {ENV_DB_PATH} 或临时目录）",
    )
    parser.add_argument(
        "--bound-operator",
        default=None,
        help="可选：将当前进程强绑定至指定员工工号（调用时 operator_id 不一致将触发 OPERATOR_MISMATCH）",
    )
    parser.add_argument(
        "--reset-state",
        action="store_true",
        help="将 SQLite 数据库重置为基线种子快照",
    )
    parser.add_argument(
        "--advance-hours",
        type=float,
        default=None,
        help="将虚拟时钟向前推进指定小时数并触发到期定时事件",
    )
    parser.add_argument(
        "--dump-json",
        default=None,
        help="将当前数据库全量快照导出到指定 JSON 文件路径",
    )
    parser.add_argument(
        "--provision-role-accounts",
        action="store_true",
        help="为每个 RBAC 角色创建或恢复一个独立测试账号",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    """CLI 主入口。"""
    args = parse_args(argv)
    logger = configure_stderr_logging(
        "athena.mcp.enterprise_recruitment",
        f"enterprise_recruitment:{args.profile or 'cli'}",
    )
    db_path = resolve_db_path(args.state_file)
    db = RecruitmentDB(db_path)

    has_cli_action = bool(
        args.reset_state
        or args.provision_role_accounts
        or args.advance_hours is not None
        or args.dump_json
    )
    cli_output: dict[str, Any] = {"ok": True, "state_file": str(db_path)}

    if args.reset_state:
        reset_res = db.reset_to_baseline()
        cli_output["reset"] = reset_res
        logger.info("database_reset state_file=%s", db_path)

    if args.provision_role_accounts:
        cli_output["role_accounts"] = provision_role_accounts(db)
        logger.info("role_accounts_provisioned state_file=%s", db_path)

    if args.advance_hours is not None:
        sim_svc = SimulationService(db)
        adv_res = sim_svc.sim_advance_time(delta_hours=args.advance_hours)
        cli_output["advance_time"] = adv_res
        logger.info("clock_advanced delta_hours=%s new_clock=%s", args.advance_hours, adv_res.get("virtual_clock"))

    if args.dump_json:
        out_path = Path(args.dump_json).expanduser().resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        snap = db.dump_snapshot()
        out_path.write_text(json.dumps(snap, ensure_ascii=False, indent=2), encoding="utf-8")
        cli_output["dump_json"] = str(out_path)
        logger.info("snapshot_dumped path=%s", out_path)

    if args.profile is None:
        if has_cli_action:
            sys.stdout.write(json.dumps(cli_output, ensure_ascii=False, indent=2) + "\n")
            sys.stdout.flush()
            return 0
        sys.stderr.write(
            "error: 必须指定 --profile 启动 MCP 服务，或使用 --reset-state / --provision-role-accounts / --advance-hours / --dump-json。\n"
        )
        return 2

    server = build_server(args.profile, db, bound_operator=args.bound_operator)
    logger.info(
        "starting_stdio_server profile=%s state_file=%s bound_operator=%s",
        args.profile,
        db_path,
        args.bound_operator,
    )
    asyncio.run(server.run_stdio_async())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
