"""中型企业完整招聘系统模拟 MCP Server（多 Profile 独立进程入口）。

支持 8 个独立职责 Profile（共 55 个工具），共享同一份 SQLite WAL 数据库，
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
import logging
import os
import signal
import sys
import tempfile
import threading
from pathlib import Path
from typing import Any

# 允许直接作为脚本执行（python3 mcp_servers/enterprise_recruitment/mcp_server.py）
_REPO_ROOT = Path(__file__).resolve().parents[2]
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from mcp_servers.common import MCPServer, call_store, configure_stderr_logging
from mcp_servers.streamable_http import StreamableHttpMCPServer, normalize_route_path
from mcp_servers.enterprise_recruitment.accounts import provision_role_accounts
from mcp_servers.enterprise_recruitment.db import RecruitmentDB
from mcp_servers.enterprise_recruitment.services.analytics_service import (
    AnalyticsService,
)
from mcp_servers.enterprise_recruitment.services.candidate_service import (
    CandidateService,
)
from mcp_servers.enterprise_recruitment.services.interview_service import (
    InterviewService,
)
from mcp_servers.enterprise_recruitment.services.offer_bgc_service import (
    OfferBgcService,
)
from mcp_servers.enterprise_recruitment.services.requisition_service import (
    RequisitionService,
)
from mcp_servers.enterprise_recruitment.services.simulation_service import (
    SimulationService,
)
from mcp_servers.enterprise_recruitment.services.vendor_campus_service import (
    VendorCampusService,
)
from mcp_servers.enterprise_recruitment.tool_parameters import TOOL_PARAMETERS
from mcp_servers.enterprise_recruitment.tool_outputs import TOOL_OUTPUT_SCHEMAS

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
    return (
        Path(tempfile.gettempdir()) / DEFAULT_DB_DIR / DEFAULT_DB_FILENAME
    ).resolve()


def _register_recruiter_tools(
    server: MCPServer,
    req_svc: RequisitionService,
    cand_svc: CandidateService,
    iv_svc: InterviewService,
    offer_svc: OfferBgcService,
) -> None:
    """注册 recruiter Profile 的 9 个工具。"""

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_list_requisitions"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_list_requisitions"],
    )
    def rec_list_requisitions(
        operator_id: str,
        department_id: str | None = None,
        status: str | None = None,
        recruitment_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询招聘需求列表，支持按部门、需求状态与招聘类型筛选。

        使用场景：HR_RECRUITER / HR_LEAD / HRD 查询需求状态、优先级与剩余 HC，为投递、面试和 Offer 决策提供依据；可按 department_id、status、recruitment_type 过滤并分页。
        禁止使用场景：非上述 HR 角色不得调用；本工具只读，不能用于创建、修订、冻结、解冻或关闭需求（应使用 hm_create_or_update_requisition）。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_submit_application"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_submit_application"],
    )
    def rec_submit_application(
        operator_id: str,
        req_id: str,
        candidate_payload: dict,
        source_channel: str = "DIRECT",
        referrer_employee_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """录入候选人并创建投递记录，执行黑名单、查重、冷却期与归属期校验。

        使用场景：HR_RECRUITER / HR_LEAD / CAMPUS_OPS / VENDOR_OPS 为 OPEN 的在招需求录入候选人与投递；source_channel 默认 DIRECT，内推可传 referrer_employee_id，candidate_payload 至少包含 name、phone、email。
        禁止使用场景：需求非 OPEN、候选人命中黑名单、同岗位存在未完结投递或处于冷却期时会被拒绝；猎头推荐应使用 vop_submit_agency_candidate，以保留 agency_id 与归属权记录；candidate_payload 含未声明字段或缺少必填字段会被拒绝。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_list_applications"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_list_applications"],
    )
    def rec_list_applications(
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        source_channel: str | None = None,
        keyword: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询投递列表，支持按需求、投递阶段、来源渠道与关键词过滤。

        使用场景：HR_RECRUITER / HR_LEAD / HRD / CAMPUS_OPS / VENDOR_OPS 按 req_id、stage、source_channel 与 keyword 查看投递记录并定位候选人。
        禁止使用场景：非上述角色不得调用；本工具只读，不能用于修改投递阶段或其他投递信息（推进请使用 rec_advance_or_reject_application）。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_get_application_detail"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_get_application_detail"],
    )
    def rec_get_application_detail(
        operator_id: str, application_id: str
    ) -> dict[str, Any]:
        """查看单个投递的全景详情（含简历、笔试、面试、Offer、背调与入职交接）。

        使用场景：HR_RECRUITER / HR_LEAD / HRD 针对具体 application_id 查看投递时间线、候选人资料、测评、面试、Offer、背调与交接信息。
        禁止使用场景：非上述 HR 角色不得调用；仅支持按精确 application_id 查询，不能用于批量导出；结果按招聘视图脱敏，不得向无关人员披露候选人个人信息。"""
        return call_store(
            lambda: cand_svc.rec_get_application_detail(
                operator_id=operator_id,
                application_id=application_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_advance_or_reject_application"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_advance_or_reject_application"],
    )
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

        使用场景：HR_RECRUITER / HR_LEAD / HRD 进行投递流转。ADVANCE 的 target_stage 可选 SCREENING / ASSESSMENT / INTERVIEWING / OFFER_DRAFT，省略时按当前阶段自动取下一阶段；REJECT 将投递置为 REJECTED 并记录冷却期；TALENT_POOL 将投递置为 TALENT_POOLED 并写入 pool_category 人才库分类。
        禁止使用场景：要求笔试的岗位在缺少 PASSED 测评时禁止 ADVANCE 到 INTERVIEWING；已 ONBOARDED 的投递禁止 REJECT；仅 REJECTED / WITHDRAWN / INTERVIEWING / SCREENING 阶段可 TALENT_POOL；非上述角色、非法 action 或不在可选范围内的 target_stage 会被拒绝。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_manage_talent_pool"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_manage_talent_pool"],
    )
    def rec_manage_talent_pool(
        operator_id: str,
        action: str,
        skills: list | None = None,
        pool_category: str | None = None,
        candidate_id: str | None = None,
        target_req_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """检索人才库（SEARCH）或激活人才库候选人投递至新岗位（REACTIVATE）。

        使用场景：HR_RECRUITER / HR_LEAD / HRD 按 skills、pool_category 检索 ACTIVE 人才库条目；REACTIVATE 必须提供 candidate_id 与 target_req_id，将候选人激活到 OPEN 目标岗位的新投递，并豁免普通冷却期。
        禁止使用场景：非上述角色不得调用；目标岗位非 OPEN、候选人命中黑名单或同岗位存在未完结投递时禁止激活；SEARCH 为只读操作，不能用于修改人才库记录。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_schedule_interview"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_schedule_interview"],
    )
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

        使用场景：HR_RECRUITER / HR_LEAD / CAMPUS_OPS 检索可用面试官槽位与会议室，安排、改期或取消面试。SCHEDULE 必须提供 application_id、round_type、interviewer_ids、start_at、end_at；RESCHEDULE 必须提供 interview_id、start_at、end_at；CANCEL 必须提供 interview_id。round_type 可选 TECH_1 / TECH_2 / HM_FINAL / HR_FINAL / EXEC_PANEL / CAMPUS_GROUP，mode 可选 ONSITE / VIDEO（默认 VIDEO）。
        禁止使用场景：要求笔试的岗位未通过测评、面试官存在回避冲突（内推人或同前东家公司）或与已有槽位、面试、会议室冲突时禁止排期；COMPLETED 或 CANCELLED 面试禁止改期，COMPLETED 面试禁止取消；非上述角色或缺少必填入参会被拒绝。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_manage_offer_draft"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_manage_offer_draft"],
    )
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
        """管理 Offer 草案：创建（CREATE）、提交审批（SUBMIT_APPROVAL）、修订（REVISE）或撤回（REVOKE）。

        使用场景：HR_RECRUITER / HR_LEAD / HRD 为候选人起草或修订 Offer，并按薪资带宽与签约奖金自动路由 2/3/4 级审批链。CREATE 必须提供 application_id、level、monthly_salary_cny、planned_start_date；REVISE 可覆盖 level、月薪、年薪月数、签约奖金、股票、试用期与计划入职日期；REVOKE 会把关联投递置为 WITHDRAWN，确认终止录用时使用。
        禁止使用场景：非上述角色不得调用；投递处于 INTERVIEWING 时未完成全部必面轮次禁止 CREATE，投递阶段既非 INTERVIEWING 也非 OFFER_DRAFT 时也禁止 CREATE；存在 NEGOTIATING 最新 Offer 时禁止直接 CREATE，应使用 REVISE；仅 DRAFT 状态 Offer 可 SUBMIT_APPROVAL；REVISE 仅支持 NEGOTIATING / DRAFT / EXTENDED 的既有 Offer；非法 level 或枚举外取值会被拒绝。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["rec_issue_offer_and_handoff"],
        output_schema=TOOL_OUTPUT_SCHEMAS["rec_issue_offer_and_handoff"],
    )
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
        """对已批准 Offer 执行正式签发（EXTEND_OFFER），或在接受 Offer 后发起、更新待入职交接（INITIATE_ONBOARDING / UPDATE_ONBOARDING）及登记入职爽约（MARK_NO_SHOW）。

        使用场景：HR_RECRUITER / HR_LEAD / HRD 将 APPROVED Offer 正式签发并锁定 HC；候选人接受 Offer 且完成入职条件后创建交接单，维护开始日期、导师、电脑型号与材料核验状态，或登记入职爽约并释放预占 HC。mentor_employee_id 省略时默认用人部门负责人，laptop_spec 默认 MacBook Pro 14 M4 32G，planned_start_date 省略时使用 Offer 的计划入职日期。
        禁止使用场景：非上述角色不得调用；仅 APPROVED Offer 可 EXTEND_OFFER，且岗位须 OPEN、部门未冻结、HC 可用；仅 OFFER_ACCEPTED 投递可 INITIATE_ONBOARDING，社招/高管候选人背调未放行（红灯、APPEAL_PENDING 或未完成）时禁止发起；仅 PRE_ONBOARDING / READY 的交接单可 UPDATE_ONBOARDING 或 MARK_NO_SHOW。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_get_department_hc_overview"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_get_department_hc_overview"],
    )
    def hm_get_department_hc_overview(
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
    ) -> dict[str, Any]:
        """查询所辖部门的编制预算、已用/预占/剩余 HC 与冻结状态。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD / HRD / CFO 查看指定部门（含下级部门）或本人管辖部门在指定财季的预算、已分配、已用、预占、剩余 HC 与冻结状态。
        禁止使用场景：非上述角色不得调用；除 HR_LEAD / HRD / CFO 外，查询非本人管辖部门会被部门 ABAC 校验拒绝，未配置管辖部门且未指定 department_id 也会失败；本工具只读，不能用于调整预算或 HC。"""
        return call_store(
            lambda: req_svc.hm_get_department_hc_overview(
                operator_id=operator_id,
                department_id=department_id,
                fiscal_quarter=fiscal_quarter,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_create_or_update_requisition"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_create_or_update_requisition"],
    )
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

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD 在本人管辖部门起草需求、修订草稿或开放需求、冻结/解冻或关闭需求。CREATE 必须提供 department_id、job_title、job_family、level；可设置 hc_type、hc_total、city、recruitment_type、priority、assessment_required、assessment_pass_score 与 required_interview_rounds；超预算或 P8+ 等会转为多级审批。UPDATE 仅修改 job_title、hc_total、required_interview_rounds，且仅 DRAFT / OPEN 状态可用。
        禁止使用场景：非上述角色、无权访问部门或部门预算已冻结时禁止新建或解冻；仅 FROZEN 状态可 UNFREEZE、仅 OPEN 状态可 FREEZE、DRAFT / OPEN / FROZEN 状态可 CLOSE；非法 job_family、level、hc_type、recruitment_type、priority、required_interview_rounds 会被拒绝；不得绕过自动生成的审批链直接开放需求。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_list_department_candidates"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_list_department_candidates"],
    )
    def hm_list_department_candidates(
        operator_id: str,
        req_id: str | None = None,
        stage: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查看所辖部门岗位下的候选人投递列表（受部门 ABAC 限制）。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD / HRD 按 req_id 或 stage 查看可访问部门的候选人投递列表，用于初筛与进度跟踪。
        禁止使用场景：非上述角色不得调用；req_id 对应岗位必须存在且属于可访问部门，越权部门会被 DEPARTMENT_SCOPE_DENIED 拒绝；本工具只读，不能修改候选人、投递或初筛结论（应使用 hm_submit_resume_screening）；候选人信息仅限招聘用途使用。"""
        return call_store(
            lambda: cand_svc.hm_list_department_candidates(
                operator_id=operator_id,
                req_id=req_id,
                stage=stage,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_submit_resume_screening"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_submit_resume_screening"],
    )
    def hm_submit_resume_screening(
        operator_id: str,
        application_id: str,
        decision: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """对本部门待筛选简历提交初筛决定（PASS / REJECT / TRANSFER_SUGGEST）。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD 对处于 APPLIED 或 SCREENING 阶段且属于可访问部门的投递提交初筛结论：PASS 推进到测评或面试阶段，REJECT 淘汰并写入 90 天冷却期，TRANSFER_SUGGEST 仅记录转岗建议。
        禁止使用场景：非上述角色、无权访问部门或不处于 APPLIED / SCREENING 阶段的投递禁止调用；decision 不在 PASS / REJECT / TRANSFER_SUGGEST 内会被拒绝；TRANSFER_SUGGEST 不会执行转岗，后续由 HR 处理。"""
        return call_store(
            lambda: cand_svc.hm_submit_resume_screening(
                operator_id=operator_id,
                application_id=application_id,
                decision=decision,
                comment=comment,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_configure_interviewer_pool"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_configure_interviewer_pool"],
    )
    def hm_configure_interviewer_pool(
        operator_id: str,
        req_id: str,
        interviewer_ids: list,
        required_interview_rounds: list | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """配置本部门招聘需求的默认面试官池与必面轮次。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD 为招聘需求设置 interviewer_ids 面试官池，并可选覆盖 required_interview_rounds；面试官必须为在职且具备 INTERVIEWER 角色的员工，interviewer_ids 不能为空，省略 required_interview_rounds 时保留原配置。
        禁止使用场景：非上述角色、无权访问部门、面试官不存在/非在职/无 INTERVIEWER 角色或轮次不在允许枚举内时会被拒绝；本工具只配置面试官池与轮次，不创建面试排期（应使用 rec_schedule_interview）。"""
        return call_store(
            lambda: req_svc.hm_configure_interviewer_pool(
                operator_id=operator_id,
                req_id=req_id,
                interviewer_ids=interviewer_ids,
                required_interview_rounds=required_interview_rounds,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_get_candidate_evaluation_summary"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_get_candidate_evaluation_summary"],
    )
    def hm_get_candidate_evaluation_summary(
        operator_id: str,
        application_id: str,
    ) -> dict[str, Any]:
        """查看本部门候选人的笔试与多轮面试综合评估汇总（含各维度均分与推荐分布）。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD / HRD 查看指定投递的笔试成绩、结构化面评汇总、必面轮次完成情况与背调灯号，辅助用人决策。
        禁止使用场景：非上述角色不得调用；不属于可访问部门的投递会被部门 ABAC 拒绝；仅只读查询，不能提交面评、初筛或定薪（应使用 iv_submit_feedback / hm_submit_resume_screening / hm_submit_level_and_comp_proposal）。"""
        return call_store(
            lambda: iv_svc.hm_get_candidate_evaluation_summary(
                operator_id=operator_id,
                application_id=application_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["hm_submit_level_and_comp_proposal"],
        output_schema=TOOL_OUTPUT_SCHEMAS["hm_submit_level_and_comp_proposal"],
    )
    def hm_submit_level_and_comp_proposal(
        operator_id: str,
        application_id: str,
        proposed_level: str,
        proposed_monthly_salary_cny: float,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """提交候选人建议定级与薪资方案供 HR 起草 Offer 参考。

        使用场景：HIRING_MANAGER / DEPT_VP / HR_LEAD 为已完成全部必面轮次且每轮有正向面评的候选人提交 proposed_level、proposed_monthly_salary_cny 与 justification；投递处于 INTERVIEWING 时会推进到 OFFER_DRAFT。
        禁止使用场景：非上述角色、无权访问部门、必面轮次未完成或存在 NO_HIRE / 未评分轮次时会被拒绝；proposed_level 必须是合法职级枚举；建议定级定薪不会生成 Offer 或触发 Offer 审批，正式流程须使用 rec_manage_offer_draft。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["iv_list_my_interviews"],
        output_schema=TOOL_OUTPUT_SCHEMAS["iv_list_my_interviews"],
    )
    def iv_list_my_interviews(
        operator_id: str,
        status: str | None = None,
        date_from: str | None = None,
        date_to: str | None = None,
    ) -> dict[str, Any]:
        """查询指派给当前操作人的面试场次列表。

        使用场景：面试官、用人主管、部门 VP、招聘专员或招聘负责人查询本人被指派的面试安排，可按 status 与 start_at 时间范围过滤。
        禁止使用场景：非上述角色不得调用；仅返回 interviewer_ids 包含当前操作人工号的场次，不能查询他人面试；本工具只读，不能修改面试或提交面评。"""
        return call_store(
            lambda: iv_svc.iv_list_my_interviews(
                operator_id=operator_id,
                status=status,
                date_from=date_from,
                date_to=date_to,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["iv_get_interview_brief"],
        output_schema=TOOL_OUTPUT_SCHEMAS["iv_get_interview_brief"],
    )
    def iv_get_interview_brief(operator_id: str, interview_id: str) -> dict[str, Any]:
        """获取单场面试简报（含岗位要求、候选人脱敏资料、测评结论与面评）。

        使用场景：面试官、用人主管、部门 VP、招聘专员或招聘负责人查看本人被指派场次的面试详情，了解岗位、候选人、测评与面评；提交本人面评后可查看同投递的同行面评。
        禁止使用场景：当前操作人不在该场次 interviewer_ids 中时会被拒绝；未提交本人面评前 peer_feedbacks 会被隐藏（blind_masked=true），不得绕过面评互盲；期望薪资、猎头费用等敏感字段会被脱敏。"""
        return call_store(
            lambda: iv_svc.iv_get_interview_brief(
                operator_id=operator_id,
                interview_id=interview_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["iv_manage_availability_slots"],
        output_schema=TOOL_OUTPUT_SCHEMAS["iv_manage_availability_slots"],
    )
    def iv_manage_availability_slots(
        operator_id: str,
        action: str,
        start_at: str | None = None,
        end_at: str | None = None,
        slot_id: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """管理本人的面试官空闲时段：LIST 查询、ADD 新增、BLOCK 屏蔽。

        使用场景：面试官、用人主管、部门 VP、招聘专员或招聘负责人查看本人全部时间槽；ADD 需提供 start_at 与 end_at 且结束时间晚于开始时间；BLOCK 需提供 slot_id。
        禁止使用场景：不支持 RELEASE；非上述角色不得调用；BLOCK 仅可操作本人的时间槽，不能屏蔽已 BOOKED 的槽位；ADD 不得创建结束时间不晚于开始时间的槽位。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["iv_submit_feedback"],
        output_schema=TOOL_OUTPUT_SCHEMAS["iv_submit_feedback"],
    )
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
        """提交结构化面试评价（推荐结论、综合评分、维度评分、优势与顾虑）。

        使用场景：面试官、用人主管、部门 VP、招聘专员或招聘负责人为本人被指派的面试提交面评；recommendation 可选 STRONG_HIRE / HIRE / LEAN_NO_HIRE / NO_HIRE，overall_score 须在 1.0-5.0，dimension_scores 为维度名到 1.0-5.0 分数的对象。提交后本场面试置为 COMPLETED，全员交齐后清除 SLA 超期标记并解锁同行面评。
        禁止使用场景：非指派面试官、面试状态为 CANCELLED 或 CANDIDATE_NO_SHOW、同一面试官已提交过本场面评时会被拒绝；已提交面评不能通过本工具修改；recommendation 或 overall_score 超出允许范围会被拒绝。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["iv_report_candidate_no_show"],
        output_schema=TOOL_OUTPUT_SCHEMAS["iv_report_candidate_no_show"],
    )
    def iv_report_candidate_no_show(
        operator_id: str,
        interview_id: str,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """上报候选人面试爽约并释放当前场次所占的面试官时段。

        使用场景：被指派到该场次的面试官、用人主管、部门 VP、招聘专员或招聘负责人，在候选人未到场时调用；会将面试状态置为 CANDIDATE_NO_SHOW 并释放已占用的面试官槽位。
        禁止使用场景：非指派面试官不得调用；面试状态为 COMPLETED 或 CANCELLED 时禁止标记缺席；本工具只记录面试爽约，不等同于淘汰投递或入职爽约。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_list_my_approvals"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_list_my_approvals"],
    )
    def apr_list_my_approvals(
        operator_id: str,
        decision_filter: str = "PENDING",
        biz_type: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询本人待审批或已处理的审批单列表。

        使用场景：APPROVER / DEPT_VP / COMP_LEAD / HRD / CFO 查询 assignee_id 为本人的审批节点；decision_filter=PENDING（默认）列出当前待办，HISTORY 列出已处理记录，可按 biz_type 过滤并分页。
        禁止使用场景：非上述角色不得调用；只能查看指派给本人的节点，不能查看其他审批人的待办列表；本工具只读，不执行审批、驳回或转签。"""
        return call_store(
            lambda: req_svc.apr_list_my_approvals(
                operator_id=operator_id,
                decision_filter=decision_filter,
                biz_type=biz_type,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_get_approval_detail"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_get_approval_detail"],
    )
    def apr_get_approval_detail(operator_id: str, approval_id: str) -> dict[str, Any]:
        """查看审批单完整上下文（业务对象快照与全链路节点审批记录）。

        使用场景：APPROVER / DEPT_VP / COMP_LEAD / HRD / CFO 查看审批流程状态、各节点决策与业务上下文（Offer、需求、背调、结算），作为审批判断依据。
        禁止使用场景：非上述角色不得调用；既不是该审批单节点审批人、也不是发起人且不具备 HRD 或 CFO 角色时会被拒绝；本工具只读，不执行审批、驳回或转签。"""
        return call_store(
            lambda: req_svc.apr_get_approval_detail(
                operator_id=operator_id,
                approval_id=approval_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_approve"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_approve"],
    )
    def apr_approve(
        operator_id: str,
        approval_id: str,
        comment: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批准当前待办审批节点，并在终审通过后自动回调业务状态。

        使用场景：被指派到当前审批步骤的 APPROVER / DEPT_VP / COMP_LEAD / HRD / CFO 审批通过并填写 comment；通过后推进到下一节点，最后一个节点通过时写回业务对象（需求置为 OPEN、Offer 置为 APPROVED、背调置为 YELLOW_WAIVED、结算置为 APPROVED_FOR_PAYMENT）。
        禁止使用场景：审批单非 PENDING、当前节点非 PENDING、操作人不是当前节点 assignee、操作人是发起人（SoD）或已在该审批单其他节点批准过（SoD）、非上述角色时都会被拒绝；不得重复批准或跳过当前步骤。"""
        return call_store(
            lambda: req_svc.apr_approve(
                operator_id=operator_id,
                approval_id=approval_id,
                comment=comment,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_reject"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_reject"],
    )
    def apr_reject(
        operator_id: str,
        approval_id: str,
        reason: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """驳回当前待办审批节点并自动回调关联业务单据状态。

        使用场景：当前节点的指派审批人（APPROVER / DEPT_VP / COMP_LEAD / HRD / CFO）驳回审批单并填写 reason；后续节点置为 SKIPPED，流程置为 REJECTED，关联需求回到 DRAFT、Offer 回到 DRAFT 并把投递回退到 OFFER_DRAFT、结算回到 LOCKED_IN_GUARANTEE。
        禁止使用场景：非 PENDING 审批单、非当前节点 assignee、发起人（SoD）、已审批过该单的人员（SoD）或非授权角色不得调用；驳回后不能复用同一审批单继续审批。"""
        return call_store(
            lambda: req_svc.apr_reject(
                operator_id=operator_id,
                approval_id=approval_id,
                reason=reason,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_delegate_approval"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_delegate_approval"],
    )
    def apr_delegate_approval(
        operator_id: str,
        approval_id: str,
        delegate_to_employee_id: str,
        reason: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """将当前审批节点转签给具备对应审批资格的同事。

        使用场景：当前节点的指派审批人（APPROVER / DEPT_VP / COMP_LEAD / HRD / CFO）因出差或回避，将节点 assignee 转给其他在职员工；受托人须具备 APPROVER 角色或当前节点的 approver_role，reason 可选。
        禁止使用场景：审批单非 PENDING、非当前节点审批人、受托人不存在或非在职、受托人不具备合法审批角色、受托人是当前操作人（禁止转签给自己）或是审批单发起人（SoD）时会被拒绝；本工具只改派节点，不代替审批通过或驳回。"""
        return call_store(
            lambda: req_svc.apr_delegate_approval(
                operator_id=operator_id,
                approval_id=approval_id,
                delegate_to_employee_id=delegate_to_employee_id,
                reason=reason,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["apr_get_budget_and_band_reference"],
        output_schema=TOOL_OUTPUT_SCHEMAS["apr_get_budget_and_band_reference"],
    )
    def apr_get_budget_and_band_reference(
        operator_id: str,
        department_id: str | None = None,
        job_family: str | None = None,
        level: str | None = None,
    ) -> dict[str, Any]:
        """查询部门编制预算与职级薪资带宽参考，辅助审批决策。

        使用场景：DEPT_VP / COMP_LEAD / HRD / CFO 查看部门 HC 预算及按 job_family、level 过滤后的薪资带宽参考，帮助判断 Offer 定薪与审批链。
        禁止使用场景：非上述审批角色不得调用；本工具只读，不能修改预算、带宽或审批结果；查询结果仅作审批参考，不能替代 Offer 实际薪资带宽计算与审批。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_assign_assessment"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_assign_assessment"],
    )
    def vop_assign_assessment(
        operator_id: str,
        application_id: str,
        test_template: str,
        valid_hours: float = 96.0,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """向候选人派发在线笔试/测评邀请并设定作答截止时间。

        使用场景：VENDOR_OPS / HR_RECRUITER / HR_LEAD 为 APPLIED、SCREENING 或 ASSESSMENT 阶段的投递创建测评记录，指定 test_template 与 valid_hours（默认 96 小时）；派发后投递阶段会更新为 ASSESSMENT。
        禁止使用场景：非上述角色不得调用；处于 INTERVIEWING、OFFER_DRAFT 或终态的投递禁止派发；缺少 application_id 或 test_template 时会被拒绝；本工具只创建待作答测评，不录入成绩（成绩回传请使用 sim_assessment_callback）。"""
        return call_store(
            lambda: iv_svc.vop_assign_assessment(
                operator_id=operator_id,
                application_id=application_id,
                test_template=test_template,
                valid_hours=valid_hours,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_get_assessment_result"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_get_assessment_result"],
    )
    def vop_get_assessment_result(
        operator_id: str,
        application_id: str | None = None,
        assessment_id: str | None = None,
    ) -> dict[str, Any]:
        """查询候选人笔试/测评状态、成绩、作弊标记与报告摘要。

        使用场景：VENDOR_OPS / HR_RECRUITER / HR_LEAD 按 assessment_id 精确查询单条测评，或按 application_id 查询该投递的测评记录；assessment_id 优先于 application_id，两者都省略时返回最近 50 条测评。
        禁止使用场景：非上述角色不得调用；本工具只读，不能修改测评成绩或状态（成绩回传应走 sim_assessment_callback）。"""
        return call_store(
            lambda: iv_svc.vop_get_assessment_result(
                operator_id=operator_id,
                application_id=application_id,
                assessment_id=assessment_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_initiate_background_check"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_initiate_background_check"],
    )
    def vop_initiate_background_check(
        operator_id: str,
        application_id: str,
        vendor_name: str = "全景背调",
        package_level: str = "STANDARD",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """发起第三方背景调查（强制校验候选人已签署背调授权）。

        使用场景：VENDOR_OPS / HR_LEAD 在候选人签署背调授权后为投递发起第三方背调；vendor_name 默认「全景背调」，package_level 可选 STANDARD / EXECUTIVE（默认 STANDARD）。
        禁止使用场景：非上述角色不得调用；候选人未签署背调授权（bgc_consent_signed 不为 true）时会被拒绝；本工具只发起背调订单，不录入报告结论（回传请使用 sim_bgc_callback）。"""
        return call_store(
            lambda: offer_svc.vop_initiate_background_check(
                operator_id=operator_id,
                application_id=application_id,
                vendor_name=vendor_name,
                package_level=package_level,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_handle_bgc_exception"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_handle_bgc_exception"],
    )
    def vop_handle_bgc_exception(
        operator_id: str,
        action: str,
        bgc_id: str,
        justification: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查看背调分项报告（GET_REPORT）、发起黄灯特批审批（REQUEST_YELLOW_WAIVER）或对红灯发起申诉复核（FILE_RED_APPEAL）。

        使用场景：VENDOR_OPS / HR_LEAD / HRD 查看背调报告；背调为 YELLOW 时申请黄灯特批（生成 BGC_YELLOW_WAIVER 审批单，提交 justification）；背调为 RED 时提交红灯申诉（状态转为 APPEAL_PENDING）。
        禁止使用场景：非上述角色不得调用；仅 YELLOW 状态可 REQUEST_YELLOW_WAIVER，仅 RED 状态可 FILE_RED_APPEAL；红灯禁止走黄灯特批；GET_REPORT 只读，不改变状态；不支持撤回 Offer 或释放 HC。"""
        return call_store(
            lambda: offer_svc.vop_handle_bgc_exception(
                operator_id=operator_id,
                action=action,
                bgc_id=bgc_id,
                justification=justification,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_list_agencies"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_list_agencies"],
    )
    def vop_list_agencies(
        operator_id: str,
        status: str | None = None,
    ) -> dict[str, Any]:
        """查询合作猎头供应商列表（含费率、归属期、保证期与当前合同状态）。

        使用场景：VENDOR_OPS / HR_LEAD / HRD 查看猎头供应商，可按 status 过滤 ACTIVE 或 SUSPENDED，获取 agency_id 与费率信息。
        禁止使用场景：非上述角色不得调用；本工具只读，不能修改供应商状态或费率；不得用于向供应商披露其他供应商的费率信息。"""
        return call_store(
            lambda: vc_svc.vop_list_agencies(
                operator_id=operator_id,
                status=status,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_submit_agency_candidate"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_submit_agency_candidate"],
    )
    def vop_submit_agency_candidate(
        operator_id: str,
        agency_id: str,
        req_id: str,
        candidate_payload: dict,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """猎头推荐候选人入库并投递（校验供应商状态、黑名单、冷却期与归属期归属冲突）。

        使用场景：VENDOR_OPS / HR_LEAD 使用 ACTIVE 的猎头供应商 agency_id，为 OPEN 在招岗位提交候选人 candidate_payload 并创建投递；系统按供应商归属保护期建立归属记录。
        禁止使用场景：非上述角色、供应商非 ACTIVE、岗位非 OPEN、候选人命中黑名单、存在未完结重复投递/冷却期或归属保护期冲突时会被拒绝；不得用 rec_submit_application 冒充猎头来源；candidate_payload 含未声明字段或缺少 name、phone、email 时会被拒绝。"""
        return call_store(
            lambda: cand_svc.vop_submit_agency_candidate(
                operator_id=operator_id,
                agency_id=agency_id,
                req_id=req_id,
                candidate_payload=candidate_payload,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_manage_agency_settlement"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_manage_agency_settlement"],
    )
    def vop_manage_agency_settlement(
        operator_id: str,
        action: str,
        settlement_id: str | None = None,
        agency_id: str | None = None,
        status: str | None = None,
        note: str = "",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询猎头结算单（LIST）、保证期届满后确认付款（CONFIRM_PAYMENT）或申请例外审批（REQUEST_EXCEPTION）。

        使用场景：VENDOR_OPS / HR_LEAD / HRD / CFO 使用 LIST 按 agency_id、status 查询结算单；CONFIRM_PAYMENT 需 settlement_id 且结算单为 ELIGIBLE 或 APPROVED_FOR_PAYMENT（过保期届满、未因试用期离职作废）；REQUEST_EXCEPTION 为结算单生成 AGENCY_EXCEPTION 审批并置为 PENDING_APPROVAL。
        禁止使用场景：非上述角色不得调用；结算单仍在 LOCKED_IN_GUARANTEE、因试用期离职 VOIDED_PROBATION_EXIT 或已 PAID 时禁止确认付款；已 PAID 或 VOIDED_PROBATION_EXIT 的结算单禁止申请例外审批；非 LIST 操作必须提供 settlement_id。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["vop_manage_referral_bonus"],
        output_schema=TOOL_OUTPUT_SCHEMAS["vop_manage_referral_bonus"],
    )
    def vop_manage_referral_bonus(
        operator_id: str,
        action: str,
        bonus_id: str | None = None,
        status: str | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """查询内推奖金（LIST）或批准发放（APPROVE_PAYOUT）。

        使用场景：VENDOR_OPS / HR_LEAD / HRD 按 status 查询内推奖金记录；APPROVE_PAYOUT 必须提供 bonus_id，仅 ELIGIBLE 状态（过保满 90 天）可批准发放并置为 APPROVED。
        禁止使用场景：非上述角色不得调用；INELIGIBLE_POLICY（不符合内推政策）、WAITING_PROBATION（未满 90 天）、PENDING_ONBOARD、VOIDED 等非 ELIGIBLE 状态禁止批准发放；LIST 为只读，不能代替发放审批。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_manage_event"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_manage_event"],
    )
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
        """创建（CREATE）、更新（UPDATE）、关闭（CLOSE）或列出（LIST）校园招聘场次（宣讲会 / 群面 / 集中测评）。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 创建校招场次（CREATE 须提供 event_name、school、city、req_id、start_at、end_at，关联岗位必须为 CAMPUS 招聘类型），更新场次名称、容量与面试官，关闭或列出场次；event_type 可选 CAREER_TALK / GROUP_INTERVIEW / ASSESSMENT_SESSION。
        禁止使用场景：非上述角色不得调用；CREATE 关联非 CAMPUS 岗位会被拒绝；UPDATE / CLOSE 必须提供存在的 event_id；仅支持 CREATE / UPDATE / CLOSE / LIST，不存在删除场次的 action；UPDATE 不会修改 school、city、req_id、event_type 或时间字段。"""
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

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_batch_assign_participants"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_batch_assign_participants"],
    )
    def cmp_batch_assign_participants(
        operator_id: str,
        event_id: str,
        application_ids: list,
        batch_group: str = "GROUP-A",
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批量将校招投递分配至指定校招场次并写入分组。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 为 OPEN 或 IN_PROGRESS 的场次批量分配 application_ids，可指定 batch_group（默认 GROUP-A）；场次容量须足够，投递所属岗位需与场次 req_id 一致。
        禁止使用场景：非上述角色不得调用；场次非 OPEN / IN_PROGRESS、已分配人数加本次人数超过 capacity、投递不存在或所属 req_id 与场次不匹配时会被拒绝。"""
        return call_store(
            lambda: vc_svc.cmp_batch_assign_participants(
                operator_id=operator_id,
                event_id=event_id,
                application_ids=application_ids,
                batch_group=batch_group,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_record_group_results"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_record_group_results"],
    )
    def cmp_record_group_results(
        operator_id: str,
        event_id: str,
        results: list,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """批量录入校招群面结果并推进投递阶段。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 为指定场次的参与者逐项录入 results；每项包含 application_id、evaluation_result（PASS / WAITLIST / FAIL）、attendance_status（REGISTERED / CHECKED_IN / ABSENT，默认 CHECKED_IN）、score 与 note。PASS 推进到 INTERVIEWING，WAITLIST 保留在 INTERVIEWING 并标记候补，FAIL 置为 REJECTED 并写入 90 天冷却期。
        禁止使用场景：非上述角色不得调用；场次不存在、application_id 不是该场次参与者、evaluation_result 或 attendance_status 不在枚举内时会被拒绝；不得对非本场次投递录入群面结果。"""
        return call_store(
            lambda: vc_svc.cmp_record_group_results(
                operator_id=operator_id,
                event_id=event_id,
                results=results,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_batch_issue_standard_offers"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_batch_issue_standard_offers"],
    )
    def cmp_batch_issue_standard_offers(
        operator_id: str,
        req_id: str,
        application_ids: list,
        planned_start_date: str,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """按校招标准包批量发放 Offer，并原子校验和预占编制。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 为 CAMPUS 招聘类型且 OPEN 的岗位，将多个 application_ids 批量生成标准月薪 Offer 并置为 OFFER_EXTENDED；planned_start_date 必填，HC 不足时整批回滚（HC_EXHAUSTED）。
        禁止使用场景：非上述角色不得调用；岗位非 CAMPUS / 非 OPEN、部门预算冻结、HC 可用数小于本次人数、任一投递不存在或不属于该岗位时会被拒绝；不适合社招 Offer 或需要逐份审批的定制薪资 Offer（应使用 rec_manage_offer_draft）。"""
        return call_store(
            lambda: vc_svc.cmp_batch_issue_standard_offers(
                operator_id=operator_id,
                req_id=req_id,
                application_ids=application_ids,
                planned_start_date=planned_start_date,
                idempotency_key=idempotency_key,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_get_event_dashboard"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_get_event_dashboard"],
    )
    def cmp_get_event_dashboard(operator_id: str, event_id: str) -> dict[str, Any]:
        """查看校招场次看板（报名 / 到场 / 通过 / 候补 / 淘汰人数与关联需求 HC 余量）。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 按 event_id 查看场次的报名、到场、通过、候补、淘汰人数及席位利用率，支持校招运营复盘。
        禁止使用场景：非上述角色不得调用；event_id 不存在时会返回不存在错误；本工具只读，不能修改场次或参与者状态。"""
        return call_store(
            lambda: vc_svc.cmp_get_event_dashboard(
                operator_id=operator_id,
                event_id=event_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["cmp_convert_waitlist"],
        output_schema=TOOL_OUTPUT_SCHEMAS["cmp_convert_waitlist"],
    )
    def cmp_convert_waitlist(
        operator_id: str,
        req_id: str,
        count: int = 1,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        """从指定校招需求的候补池按排序递补转正。

        使用场景：CAMPUS_OPS / HR_LEAD / HRD 为招聘需求 req_id 从 WAITLIST 候补池按 score 降序、participant_id 升序依次递补 count 人（默认 1），转为 PASS 并将投递推进到 OFFER_DRAFT。
        禁止使用场景：非上述角色不得调用；req_id 不存在或 HC 可用数小于 count 时会被拒绝；不得用于非校招需求或跳过候补排序的批量转正。"""
        return call_store(
            lambda: vc_svc.cmp_convert_waitlist(
                operator_id=operator_id,
                req_id=req_id,
                count=count,
                idempotency_key=idempotency_key,
            )
        )


def _register_analytics_tools(server: MCPServer, ana_svc: AnalyticsService) -> None:
    """注册 analytics Profile 的 7 个工具。"""

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_list_org_and_requisitions"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_list_org_and_requisitions"],
    )
    def ana_list_org_and_requisitions(
        operator_id: str,
        department_id: str | None = None,
        status: str | None = None,
        recruitment_type: str | None = None,
        keyword: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询组织部门树与招聘需求摘要目录，支持关键词消歧与分页。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 在做招聘效能分析前，按部门名称、岗位名称、状态或招聘类型定位精确的 department_id 与 req_id。
        禁止使用场景：非上述角色不得调用；本工具只读，不能用于创建、修改或关闭招聘需求，也不返回候选人个人隐私信息。"""
        return call_store(
            lambda: ana_svc.ana_list_org_and_requisitions(
                operator_id=operator_id,
                department_id=department_id,
                status=status,
                recruitment_type=recruitment_type,
                keyword=keyword,
                limit=limit,
                offset=offset,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_get_bottleneck_and_loss_reasons"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_get_bottleneck_and_loss_reasons"],
    )
    def ana_get_bottleneck_and_loss_reasons(
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
    ) -> dict[str, Any]:
        """统计各阶段停留时长、淘汰原因分布、Offer 拒签/过期/超带宽汇总与背调风险分布。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 在漏斗发现流失或停滞后，按部门、岗位、招聘类型或投递时间窗下钻定位瓶颈阶段与流失主因。
        禁止使用场景：非上述角色不得调用；本工具只读，不能修改投递或审批状态，也不返回候选人姓名、联系方式或个人薪资明细。"""
        return call_store(
            lambda: ana_svc.ana_get_bottleneck_and_loss_reasons(
                operator_id=operator_id,
                department_id=department_id,
                req_id=req_id,
                recruitment_type=recruitment_type,
                start_at=start_at,
                end_at=end_at,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_get_hiring_funnel"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_get_hiring_funnel"],
    )
    def ana_get_hiring_funnel(
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        recruitment_type: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        group_by: str | None = None,
    ) -> dict[str, Any]:
        """统计招聘全漏斗各阶段人数与转化率，支持时间窗与分组下钻。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 查看整体或按 department_id、req_id、recruitment_type、时间窗过滤后的阶段人数与面试、Offer、入职转化率，并可按 DEPARTMENT 或 REQUISITION 分组对比。
        禁止使用场景：非上述角色不得调用；本工具只读，不能用于修改投递阶段；不返回候选人级隐私明细。"""
        return call_store(
            lambda: ana_svc.ana_get_hiring_funnel(
                operator_id=operator_id,
                department_id=department_id,
                req_id=req_id,
                recruitment_type=recruitment_type,
                start_at=start_at,
                end_at=end_at,
                group_by=group_by,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_get_hc_and_ttf_metrics"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_get_hc_and_ttf_metrics"],
    )
    def ana_get_hc_and_ttf_metrics(
        operator_id: str,
        department_id: str | None = None,
        fiscal_quarter: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        group_by: str | None = None,
    ) -> dict[str, Any]:
        """统计编制达成率（HC Fill Rate）与平均招聘周期（TTF），支持时间窗与部门分组。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 按 department_id、需求开启时间窗查看需求数、HC 汇总、HC 达成率、平均招聘周期、超期未闭环需求与部门预算，并可按 DEPARTMENT 分组对比；fiscal_quarter 仅用于筛选 department_budgets。
        禁止使用场景：非上述角色不得调用；本工具只读，不能调整预算或岗位状态；fiscal_quarter 必须符合 YYYY-Qn 格式。"""
        return call_store(
            lambda: ana_svc.ana_get_hc_and_ttf_metrics(
                operator_id=operator_id,
                department_id=department_id,
                fiscal_quarter=fiscal_quarter,
                start_at=start_at,
                end_at=end_at,
                group_by=group_by,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_get_channel_roi_report"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_get_channel_roi_report"],
    )
    def ana_get_channel_roi_report(
        operator_id: str,
        department_id: str | None = None,
        req_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
    ) -> dict[str, Any]:
        """统计各招聘渠道投递量、录用量、转化率、总费用与单人获客成本（CPH）。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 查看整体、指定 department_id、req_id 或时间窗内的渠道效果，用于渠道预算与招聘策略分析。
        禁止使用场景：非上述角色不得调用；本工具只读，不能逐条修改渠道来源或成本；统计结果不含单候选人明细。"""
        return call_store(
            lambda: ana_svc.ana_get_channel_roi_report(
                operator_id=operator_id,
                department_id=department_id,
                req_id=req_id,
                start_at=start_at,
                end_at=end_at,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_get_interviewer_sla_report"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_get_interviewer_sla_report"],
    )
    def ana_get_interviewer_sla_report(
        operator_id: str,
        department_id: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        only_overdue: bool = False,
    ) -> dict[str, Any]:
        """统计面试官面评提交及时率、超期率与平均提交时长（SLA 报表）。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 按部门与面试时间窗查看面试官的面试负荷、SLA 达成率、超时清单与评分分布，可设 only_overdue 仅看超时面试官。
        禁止使用场景：非上述角色不得调用；本工具只读，不能修改面评或 SLA 标记；报告不暴露单个候选人的敏感隐私。"""
        return call_store(
            lambda: ana_svc.ana_get_interviewer_sla_report(
                operator_id=operator_id,
                department_id=department_id,
                start_at=start_at,
                end_at=end_at,
                only_overdue=only_overdue,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["ana_query_audit_logs"],
        output_schema=TOOL_OUTPUT_SCHEMAS["ana_query_audit_logs"],
    )
    def ana_query_audit_logs(
        operator_id: str,
        entity_id: str | None = None,
        target_operator_id: str | None = None,
        result_status: str | None = None,
        tool_name: str | None = None,
        start_at: str | None = None,
        end_at: str | None = None,
        error_code: str | None = None,
        profile: str | None = None,
        action: str | None = None,
        limit: int = 50,
        offset: int = 0,
    ) -> dict[str, Any]:
        """查询不可变操作审计日志，支持按实体、操作人、状态、工具名、时间窗、错误码、Profile 与动作过滤。

        使用场景：ANALYST / HR_LEAD / HRD / CFO 追溯操作记录、排查越权拒绝与职责分离拦截；返回的 detail 已由服务端自动脱敏。
        禁止使用场景：非上述角色不得调用；本工具只读，不能修改或删除审计记录；结果不得用于非审计目的传播；tool_name 仅接受已注册的招聘工具名。"""
        return call_store(
            lambda: ana_svc.ana_query_audit_logs(
                operator_id=operator_id,
                entity_id=entity_id,
                target_operator_id=target_operator_id,
                result_status=result_status,
                tool_name=tool_name,
                start_at=start_at,
                end_at=end_at,
                error_code=error_code,
                profile=profile,
                action=action,
                limit=limit,
                offset=offset,
            )
        )


def _register_sim_admin_tools(server: MCPServer, sim_svc: SimulationService) -> None:
    """注册 sim_admin Profile 的 7 个工具。"""

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_get_clock"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_get_clock"],
    )
    def sim_get_clock(operator_id: str | None = None) -> dict[str, Any]:
        """获取当前仿真虚拟时钟时间与上次批处理运行时间。

        使用场景：sim_admin 在 E2E 测试与推进虚拟时间前后核对当前时钟和上次到期作业运行时间。
        禁止使用场景：仅用于测试仿真，不能用于生产业务的时间判断，也不能替代 sim_advance_time 推进时钟。"""
        return call_store(lambda: sim_svc.sim_get_clock(operator_id=operator_id))

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_advance_time"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_advance_time"],
    )
    def sim_advance_time(
        delta_hours: float | None = None,
        delta_days: float | None = None,
        target_iso: str | None = None,
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """推进虚拟时钟并自动触发定时事件（Offer 过期释放 HC、笔试超时、保证期/试用期达标）。

        使用场景：sim_admin 以 delta_hours、delta_days 或 target_iso 推进虚拟时钟，随后执行全部到期扫描作业；delta_hours 与 delta_days 可叠加，target_iso 存在时按目标时间推进并忽略增量。
        禁止使用场景：不得将时钟向过去倒流（CLOCK_REWIND_FORBIDDEN）；业务工具不应调用本工具，仅测试脚手架通过 sim_admin Profile 使用；target_iso 必须是合法的 ISO 8601 时间。"""
        return call_store(
            lambda: sim_svc.sim_advance_time(
                delta_hours=delta_hours,
                delta_days=delta_days,
                target_iso=target_iso,
                operator_id=operator_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_candidate_interview_reply"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_candidate_interview_reply"],
    )
    def sim_candidate_interview_reply(
        interview_id: str,
        reply: str,
        note: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """模拟候选人对面试邀请的回复（CONFIRM / REQUEST_RESCHEDULE / WITHDRAW）。

        使用场景：sim_admin 注入候选人确认参加、请求改期或主动放弃的回复；CONFIRM 将面试置为 CANDIDATE_CONFIRMED，REQUEST_RESCHEDULE 置为 RESCHEDULE_REQUESTED，WITHDRAW 取消面试、释放槽位并将投递置为 WITHDRAWN。
        禁止使用场景：仅测试仿真使用，不得作为求职者的真实交互入口；reply 不在 CONFIRM / REQUEST_RESCHEDULE / WITHDRAW 内会被拒绝；不得用 WITHDRAW 代替其他面试状态管理操作。"""
        return call_store(
            lambda: sim_svc.sim_candidate_interview_reply(
                interview_id=interview_id,
                reply=reply,
                note=note,
                operator_id=operator_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_assessment_callback"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_assessment_callback"],
    )
    def sim_assessment_callback(
        assessment_id: str,
        score: float,
        cheating_flagged: bool = False,
        report_summary: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """模拟第三方笔试平台成绩回调（自动判定通过/失败/作弊并推进投递状态）。

        使用场景：sim_admin 按 assessment_id 回传 score、cheating_flagged（默认 false）与 report_summary；cheating_flagged=true 置为 CHEATING_FLAGGED，否则按 score >= pass_score 判定 PASSED 或 FAILED；PASSED 且投递处于 ASSESSMENT 时推进到 INTERVIEWING。
        禁止使用场景：仅测试仿真使用，不得作为真实第三方平台回调接口；assessment_id 不存在时会被拒绝；score 须为数值，不得用于修改其他投递的测评。"""
        return call_store(
            lambda: sim_svc.sim_assessment_callback(
                assessment_id=assessment_id,
                score=score,
                cheating_flagged=cheating_flagged,
                report_summary=report_summary,
                operator_id=operator_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_bgc_callback"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_bgc_callback"],
    )
    def sim_bgc_callback(
        bgc_id: str,
        result: str,
        items_json: dict | str,
        risk_summary: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """模拟第三方背调机构报告回传（GREEN / YELLOW / RED / APPEAL_CLEARED）。

        使用场景：sim_admin 按 bgc_id 回传背调结论 result、items_json 与 risk_summary，更新 background_checks 状态；result 可选 GREEN / YELLOW / RED / APPEAL_CLEARED。
        禁止使用场景：仅测试仿真使用，不得用于真实背调业务回传；result 不在 GREEN / YELLOW / RED / APPEAL_CLEARED 内或 bgc_id 不存在会被拒绝；本工具不回传审批结果，也不替代 vop_handle_bgc_exception 的申诉流程。"""
        return call_store(
            lambda: sim_svc.sim_bgc_callback(
                bgc_id=bgc_id,
                result=result,
                items_json=items_json,
                risk_summary=risk_summary,
                operator_id=operator_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_candidate_offer_reply"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_candidate_offer_reply"],
    )
    def sim_candidate_offer_reply(
        offer_id: str,
        reply: str,
        counter_salary_cny: float | None = None,
        note: str = "",
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """模拟候选人对 Offer 的回复（ACCEPT / COUNTER_OFFER / DECLINE）。

        使用场景：sim_admin 为处于 EXTENDED 状态的 Offer 注入候选人回复；ACCEPT 置为 ACCEPTED 并推进投递到 OFFER_ACCEPTED，COUNTER_OFFER 置为 NEGOTIATING 并记录候选人的 counter_salary_cny 或 note，DECLINE 置为 DECLINED、投递 WITHDRAWN 并释放预占 HC。
        禁止使用场景：仅测试仿真使用；Offer 非 EXTENDED 时会被拒绝；reply 不在 ACCEPT / COUNTER_OFFER / DECLINE 中会被拒绝；不得用于业务端真实的 Offer 状态流转。"""
        return call_store(
            lambda: sim_svc.sim_candidate_offer_reply(
                offer_id=offer_id,
                reply=reply,
                counter_salary_cny=counter_salary_cny,
                note=note,
                operator_id=operator_id,
            )
        )

    @server.tool(
        parameters=TOOL_PARAMETERS["sim_onboarding_and_state_control"],
        output_schema=TOOL_OUTPUT_SCHEMAS["sim_onboarding_and_state_control"],
    )
    def sim_onboarding_and_state_control(
        action: str,
        handoff_id: str | None = None,
        medical_passed: bool = True,
        exit_date: str | None = None,
        operator_id: str | None = None,
    ) -> dict[str, Any]:
        """模拟体检回调、入职报到、入职爽约、试用期离职与基准重置/快照导出。

        使用场景：sim_admin 以 action 驱动状态事件；SUBMIT_MEDICAL 需 handoff_id 与 medical_passed（默认 true），REPORT_ONBOARDED 将交接单置为 ONBOARDED 并生成猎头结算单、更新内推奖金状态，MARK_NO_SHOW 释放预占 HC，PROBATION_EXIT 触发试用期离职冲红，RESET_BASELINE 重置基线，DUMP_SNAPSHOT 导出快照。
        禁止使用场景：仅测试仿真使用；除 RESET_BASELINE 与 DUMP_SNAPSHOT 外必须提供存在的 handoff_id；REPORT_ONBOARDED 与 MARK_NO_SHOW 仅限 PRE_ONBOARDING / READY 的交接单，PROBATION_EXIT 仅限 ONBOARDED 的交接单；不支持未列出的 action。"""
        return call_store(
            lambda: sim_svc.sim_onboarding_and_state_control(
                action=action,
                handoff_id=handoff_id,
                medical_passed=medical_passed,
                exit_date=exit_date,
                operator_id=operator_id,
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
        raise ValueError(
            f"Unsupported profile: {profile!r}. Must be one of {VALID_PROFILES}."
        )

    server = MCPServer(f"enterprise_recruitment_{profile}")
    req_svc = RequisitionService(db, bound_operator=bound_operator)
    cand_svc = CandidateService(db, bound_operator=bound_operator)
    iv_svc = InterviewService(db, bound_operator=bound_operator)
    offer_svc = OfferBgcService(db, bound_operator=bound_operator)
    vc_svc = VendorCampusService(db, bound_operator=bound_operator)
    ana_svc = AnalyticsService(db, bound_operator=bound_operator)
    sim_svc = SimulationService(db, bound_operator=bound_operator)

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
        choices=[*VALID_PROFILES, "all"],
        default=None,
        help="要启动的 MCP Server Profile（streamable-http 模式支持 all）",
    )
    parser.add_argument(
        "--transport",
        choices=("stdio", "streamable-http"),
        default="stdio",
        help="传输协议（默认 stdio）",
    )
    parser.add_argument(
        "--host",
        default="127.0.0.1",
        help="streamable-http 监听地址（默认 127.0.0.1）",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=8080,
        help="streamable-http 监听端口（默认 8080，支持 0）",
    )
    parser.add_argument(
        "--path",
        default="/mcp",
        help="streamable-http 端点路径（默认 /mcp，all 模式下挂载至 <path>/<profile>）",
    )
    parser.add_argument(
        "--auth-token",
        default=None,
        help="可选 Bearer 鉴权 Token（未传时读取环境变量 MCP_AUTH_TOKEN）",
    )
    parser.add_argument(
        "--identity-signing-secret",
        default=None,
        help="streamable-http 必填：操作人 HMAC-SHA256 签名密钥（未传时读取环境变量 MCP_IDENTITY_SIGNING_SECRET）",
    )
    parser.add_argument(
        "--tls-cert",
        default=None,
        help="可选 TLS 证书文件路径（需与 --tls-key 同时提供）",
    )
    parser.add_argument(
        "--tls-key",
        default=None,
        help="可选 TLS 私钥文件路径（需与 --tls-cert 同时提供）",
    )
    parser.add_argument(
        "--max-workers",
        type=int,
        default=16,
        help="streamable-http 工作线程池大小（默认 16）",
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
        from mcp_servers.enterprise_recruitment.clock import advance_virtual_clock

        with db.write_transaction() as conn:
            adv_res = advance_virtual_clock(conn, delta_hours=args.advance_hours)
            db.append_audit_log(
                conn,
                profile="admin",
                operator_id="CLI_ADMIN",
                tool_name="advance_hours",
                entity_type="clock",
                entity_id="virtual_clock",
                action="ADVANCE_TIME",
                after_state=str(adv_res.get("virtual_clock", "")),
                detail={"delta_hours": args.advance_hours},
            )
        cli_output["advance_time"] = adv_res
        logger.info(
            "clock_advanced delta_hours=%s new_clock=%s",
            args.advance_hours,
            adv_res.get("virtual_clock"),
        )

    if args.dump_json:
        out_path = Path(args.dump_json).expanduser().resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        snap = db.dump_snapshot()
        out_path.write_text(
            json.dumps(snap, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        cli_output["dump_json"] = str(out_path)
        logger.info("snapshot_dumped path=%s", out_path)

    if args.profile is None:
        if has_cli_action:
            sys.stdout.write(
                json.dumps(cli_output, ensure_ascii=False, indent=2) + "\n"
            )
            sys.stdout.flush()
            return 0
        sys.stderr.write(
            "error: 必须指定 --profile 启动 MCP 服务，或使用 --reset-state / --provision-role-accounts / --advance-hours / --dump-json。\n"
        )
        return 2

    if args.transport == "streamable-http":
        tls_cert = (
            args.tls_cert if args.tls_cert is not None else os.environ.get("MCP_TLS_CERT", "")
        ).strip() or None
        tls_key = (
            args.tls_key if args.tls_key is not None else os.environ.get("MCP_TLS_KEY", "")
        ).strip() or None
        signing_secret = (
            args.identity_signing_secret
            if args.identity_signing_secret is not None
            else os.environ.get("MCP_IDENTITY_SIGNING_SECRET", "")
        ).strip() or None
        if not signing_secret:
            sys.stderr.write(
                "error: streamable-http 模式必须提供 --identity-signing-secret 或环境变量 MCP_IDENTITY_SIGNING_SECRET。\n"
            )
            return 2
        if bool(tls_cert) != bool(tls_key):
            sys.stderr.write("error: --tls-cert 与 --tls-key 须同时提供。\n")
            return 2
        if args.profile == "all" and args.bound_operator:
            sys.stderr.write("error: --profile all 不能与 --bound-operator 同时使用。\n")
            return 2
        return _serve_streamable_http(
            args,
            db,
            db_path,
            logger,
            tls_cert=tls_cert,
            tls_key=tls_key,
            signing_secret=signing_secret,
        )

    if args.profile == "all":
        sys.stderr.write("error: stdio 模式不支持 --profile all。\n")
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


def _serve_streamable_http(
    args: argparse.Namespace,
    db: RecruitmentDB,
    db_path: Path,
    logger: logging.Logger,
    *,
    tls_cert: str | None,
    tls_key: str | None,
    signing_secret: str,
) -> int:
    base_path = normalize_route_path(args.path)
    if args.profile == "all":
        prefix = "" if base_path == "/" else base_path
        routes = {
            f"{prefix}/{prof}": build_server(prof, db, bound_operator=None)
            for prof in VALID_PROFILES
        }
    else:
        routes = {
            base_path: build_server(args.profile, db, bound_operator=args.bound_operator)
        }
    auth_token = (
        args.auth_token if args.auth_token is not None else os.environ.get("MCP_AUTH_TOKEN", "")
    ).strip() or None
    http_server = StreamableHttpMCPServer(
        routes=routes,
        host=args.host,
        port=args.port,
        auth_token=auth_token,
        identity_signing_secret=signing_secret,
        tls_cert=tls_cert,
        tls_key=tls_key,
        max_body_bytes=4 * 1024 * 1024,
        max_workers=args.max_workers,
        logger=logger,
    )

    def _handle_stop(signum: int, _frame: Any) -> None:
        logger.info("stopping_streamable_http_server signal=%s", signum)
        threading.Thread(target=http_server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _handle_stop)
    signal.signal(signal.SIGINT, _handle_stop)

    host, port = http_server.server_address
    logger.info(
        "starting_streamable_http_server host=%s port=%s endpoints=%s state_file=%s tls=%s auth=%s",
        host,
        port,
        sorted(http_server.routes.keys()),
        db_path,
        bool(tls_cert and tls_key),
        bool(auth_token),
    )
    try:
        http_server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        http_server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
