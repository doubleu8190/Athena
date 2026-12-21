"""SQLite WAL 持久化底座、28 张业务表与面试官关联索引表 Schema DDL、事务管理、幂等缓存与确定性快照导出。"""

from __future__ import annotations

import atexit
import hashlib
import json
import os
import sqlite3
import tempfile
import threading
import weakref
from collections import OrderedDict
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any

from mcp_servers.enterprise_recruitment.errors import ErrorCode, RecruitmentError

BASELINE_CLOCK_ISO = "2026-11-24T09:00:00+08:00"
BASELINE_VERSION = "1.0.0"
COMPANY_NAME = "Athena"

_MAX_CACHED_CONNECTIONS = 8

ALL_TABLES: tuple[str, ...] = (
    "system_meta",
    "idempotency_records",
    "audit_logs",
    "departments",
    "employees",
    "salary_bands",
    "headcount_budgets",
    "agencies",
    "requisitions",
    "approval_workflows",
    "approval_nodes",
    "candidates",
    "applications",
    "talent_pool_entries",
    "blacklist_entries",
    "assessments",
    "meeting_rooms",
    "interviewer_slots",
    "interviews",
    "interview_feedbacks",
    "offers",
    "background_checks",
    "onboarding_handoffs",
    "agency_ownerships",
    "agency_settlements",
    "referral_bonuses",
    "campus_events",
    "campus_event_participants",
)

TABLE_PRIMARY_KEYS: dict[str, str] = {
    "system_meta": "key",
    "idempotency_records": "idempotency_key",
    "audit_logs": "audit_id",
    "departments": "department_id",
    "employees": "employee_id",
    "salary_bands": "band_id",
    "headcount_budgets": "budget_id",
    "agencies": "agency_id",
    "requisitions": "req_id",
    "approval_workflows": "approval_id",
    "approval_nodes": "node_id",
    "candidates": "candidate_id",
    "applications": "application_id",
    "talent_pool_entries": "pool_id",
    "blacklist_entries": "blacklist_id",
    "assessments": "assessment_id",
    "meeting_rooms": "room_id",
    "interviewer_slots": "slot_id",
    "interviews": "interview_id",
    "interview_feedbacks": "feedback_id",
    "offers": "offer_id",
    "background_checks": "bgc_id",
    "onboarding_handoffs": "handoff_id",
    "agency_ownerships": "ownership_id",
    "agency_settlements": "settlement_id",
    "referral_bonuses": "bonus_id",
    "campus_events": "event_id",
    "campus_event_participants": "participant_id",
}

TABLE_DDL = """
-- A. 基础设施与治理表 (3)
CREATE TABLE IF NOT EXISTS system_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS idempotency_records (
    idempotency_key TEXT PRIMARY KEY,
    tool_name TEXT NOT NULL,
    operator_id TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    response_json TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS audit_logs (
    audit_id TEXT PRIMARY KEY,
    occurred_at TEXT NOT NULL,
    profile TEXT NOT NULL,
    operator_id TEXT NOT NULL,
    tool_name TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    action TEXT NOT NULL,
    before_state TEXT,
    after_state TEXT,
    result_status TEXT NOT NULL,
    error_code TEXT,
    detail_json TEXT
);

-- B. 组织、员工、职级带宽与编制预算表 (4)
CREATE TABLE IF NOT EXISTS departments (
    department_id TEXT PRIMARY KEY,
    department_name TEXT NOT NULL,
    parent_department_id TEXT REFERENCES departments(department_id),
    dept_head_id TEXT,
    cost_center TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS employees (
    employee_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    email TEXT NOT NULL UNIQUE,
    department_id TEXT NOT NULL REFERENCES departments(department_id),
    job_title TEXT NOT NULL,
    level TEXT NOT NULL,
    roles_json TEXT NOT NULL,
    managed_department_ids_json TEXT NOT NULL,
    city TEXT NOT NULL,
    employment_status TEXT NOT NULL,
    prior_companies_json TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS salary_bands (
    band_id TEXT PRIMARY KEY,
    job_family TEXT NOT NULL,
    level TEXT NOT NULL,
    city_tier TEXT NOT NULL,
    monthly_min_cny REAL NOT NULL,
    monthly_mid_cny REAL NOT NULL,
    monthly_max_cny REAL NOT NULL,
    default_months INTEGER NOT NULL,
    max_sign_on_without_cfo_cny REAL NOT NULL
);

CREATE TABLE IF NOT EXISTS headcount_budgets (
    budget_id TEXT PRIMARY KEY,
    department_id TEXT NOT NULL REFERENCES departments(department_id),
    fiscal_quarter TEXT NOT NULL,
    approved_hc INTEGER NOT NULL,
    allocated_hc INTEGER NOT NULL,
    filled_hc INTEGER NOT NULL,
    is_frozen INTEGER NOT NULL DEFAULT 0
);

-- 猎头供应商表（提前建表供 applications 外键引用）
CREATE TABLE IF NOT EXISTS agencies (
    agency_id TEXT PRIMARY KEY,
    agency_name TEXT NOT NULL,
    fee_rate_pct REAL NOT NULL,
    guarantee_days INTEGER NOT NULL,
    ownership_window_days INTEGER NOT NULL,
    status TEXT NOT NULL
);

-- C. 招聘需求与多级审批表 (3)
CREATE TABLE IF NOT EXISTS requisitions (
    req_id TEXT PRIMARY KEY,
    department_id TEXT NOT NULL REFERENCES departments(department_id),
    job_title TEXT NOT NULL,
    job_family TEXT NOT NULL,
    level TEXT NOT NULL,
    recruitment_type TEXT NOT NULL,
    hc_type TEXT NOT NULL,
    backfill_employee_id TEXT,
    city TEXT NOT NULL,
    city_tier TEXT NOT NULL,
    hc_total INTEGER NOT NULL,
    hc_reserved INTEGER NOT NULL DEFAULT 0,
    hc_filled INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'OPEN', 'FROZEN', 'FILLED', 'CLOSED', 'CANCELLED')),
    priority TEXT NOT NULL,
    hiring_manager_id TEXT NOT NULL REFERENCES employees(employee_id),
    recruiter_id TEXT NOT NULL REFERENCES employees(employee_id),
    assessment_required INTEGER NOT NULL DEFAULT 0,
    assessment_pass_score REAL,
    required_interview_rounds_json TEXT NOT NULL,
    interviewer_pool_json TEXT NOT NULL,
    channels_json TEXT NOT NULL,
    opened_at TEXT,
    closed_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS approval_workflows (
    approval_id TEXT PRIMARY KEY,
    biz_type TEXT NOT NULL,
    biz_id TEXT NOT NULL,
    requester_id TEXT NOT NULL REFERENCES employees(employee_id),
    status TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    current_step_no INTEGER NOT NULL DEFAULT 1,
    total_steps INTEGER NOT NULL,
    payload_json TEXT NOT NULL,
    created_at TEXT NOT NULL,
    completed_at TEXT
);

CREATE TABLE IF NOT EXISTS approval_nodes (
    node_id TEXT PRIMARY KEY,
    approval_id TEXT NOT NULL REFERENCES approval_workflows(approval_id),
    step_no INTEGER NOT NULL,
    approver_role TEXT NOT NULL,
    assignee_id TEXT NOT NULL REFERENCES employees(employee_id),
    decision TEXT NOT NULL CHECK (decision IN ('PENDING', 'APPROVED', 'REJECTED', 'DELEGATED', 'SKIPPED')),
    comment TEXT,
    decided_at TEXT,
    decided_by TEXT
);

-- D. 候选人、投递、人才库与黑名单表 (4)
CREATE TABLE IF NOT EXISTS candidates (
    candidate_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    phone TEXT NOT NULL UNIQUE,
    email TEXT NOT NULL UNIQUE,
    id_card_last4 TEXT NOT NULL,
    city TEXT NOT NULL,
    years_experience REAL NOT NULL,
    education_degree TEXT NOT NULL,
    school TEXT NOT NULL,
    current_company TEXT,
    current_title TEXT,
    current_salary_monthly_cny REAL,
    expected_salary_monthly_cny REAL,
    skills_json TEXT NOT NULL,
    resume_summary TEXT NOT NULL,
    is_campus_grad INTEGER NOT NULL DEFAULT 0,
    graduation_year INTEGER,
    bgc_consent_signed INTEGER NOT NULL DEFAULT 0,
    bgc_consent_signed_at TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS applications (
    application_id TEXT PRIMARY KEY,
    candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id),
    req_id TEXT NOT NULL REFERENCES requisitions(req_id),
    source_channel TEXT NOT NULL,
    referrer_employee_id TEXT REFERENCES employees(employee_id),
    agency_id TEXT REFERENCES agencies(agency_id),
    stage TEXT NOT NULL CHECK (stage IN ('APPLIED', 'SCREENING', 'ASSESSMENT', 'INTERVIEWING', 'OFFER_DRAFT', 'OFFER_APPROVAL', 'OFFER_EXTENDED', 'NEGOTIATING', 'OFFER_ACCEPTED', 'PRE_ONBOARDING', 'ONBOARDED', 'REJECTED', 'WITHDRAWN', 'NO_SHOW', 'TALENT_POOLED')),
    screening_score REAL,
    screening_note TEXT,
    hm_proposed_level TEXT,
    hm_proposed_salary_cny REAL,
    rejection_reason TEXT,
    cooldown_until TEXT,
    applied_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS talent_pool_entries (
    pool_id TEXT PRIMARY KEY,
    candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id),
    pool_category TEXT NOT NULL,
    tags_json TEXT NOT NULL,
    note TEXT,
    last_contacted_at TEXT,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS blacklist_entries (
    blacklist_id TEXT PRIMARY KEY,
    candidate_id TEXT REFERENCES candidates(candidate_id),
    phone TEXT NOT NULL,
    email TEXT NOT NULL,
    reason_code TEXT NOT NULL,
    reason_detail TEXT NOT NULL,
    active INTEGER NOT NULL DEFAULT 1,
    created_by TEXT NOT NULL,
    created_at TEXT NOT NULL
);

-- E. 笔试测评、面试排期与面评表 (5)
CREATE TABLE IF NOT EXISTS assessments (
    assessment_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    test_template TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('ASSIGNED', 'IN_PROGRESS', 'PASSED', 'FAILED', 'EXPIRED', 'CHEATING_FLAGGED')),
    pass_score REAL NOT NULL,
    score REAL,
    assigned_at TEXT NOT NULL,
    deadline_at TEXT NOT NULL,
    completed_at TEXT,
    report_summary TEXT
);

CREATE TABLE IF NOT EXISTS meeting_rooms (
    room_id TEXT PRIMARY KEY,
    room_name TEXT NOT NULL,
    city TEXT NOT NULL,
    capacity INTEGER NOT NULL,
    has_video_conf INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS interviewer_slots (
    slot_id TEXT PRIMARY KEY,
    interviewer_id TEXT NOT NULL REFERENCES employees(employee_id),
    start_at TEXT NOT NULL,
    end_at TEXT NOT NULL,
    status TEXT NOT NULL,
    booked_interview_id TEXT
);

CREATE TABLE IF NOT EXISTS interviews (
    interview_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    round_no INTEGER NOT NULL,
    round_type TEXT NOT NULL,
    mode TEXT NOT NULL,
    room_id TEXT REFERENCES meeting_rooms(room_id),
    interviewer_ids_json TEXT NOT NULL,
    start_at TEXT NOT NULL,
    end_at TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('SCHEDULED', 'CANDIDATE_CONFIRMED', 'RESCHEDULE_REQUESTED', 'COMPLETED', 'CANCELLED', 'CANDIDATE_NO_SHOW')),
    feedback_due_at TEXT NOT NULL,
    sla_overdue INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS interview_interviewers (
    interview_id TEXT NOT NULL REFERENCES interviews(interview_id),
    interviewer_id TEXT NOT NULL,
    PRIMARY KEY (interview_id, interviewer_id)
);

CREATE TABLE IF NOT EXISTS interview_feedbacks (
    feedback_id TEXT PRIMARY KEY,
    interview_id TEXT NOT NULL REFERENCES interviews(interview_id),
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    interviewer_id TEXT NOT NULL REFERENCES employees(employee_id),
    recommendation TEXT NOT NULL,
    overall_score REAL NOT NULL,
    dimension_scores_json TEXT NOT NULL,
    strengths TEXT NOT NULL,
    concerns TEXT NOT NULL,
    submitted_at TEXT NOT NULL,
    UNIQUE(interview_id, interviewer_id)
);

-- F. Offer、背调与待入职交接表 (3)
CREATE TABLE IF NOT EXISTS offers (
    offer_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    req_id TEXT NOT NULL REFERENCES requisitions(req_id),
    version_no INTEGER NOT NULL DEFAULT 1,
    is_latest INTEGER NOT NULL DEFAULT 1,
    level TEXT NOT NULL,
    monthly_salary_cny REAL NOT NULL,
    salary_months INTEGER NOT NULL,
    sign_on_bonus_cny REAL NOT NULL DEFAULT 0,
    equity_shares INTEGER NOT NULL DEFAULT 0,
    probation_months INTEGER NOT NULL,
    planned_start_date TEXT NOT NULL,
    band_status TEXT NOT NULL,
    approval_id TEXT REFERENCES approval_workflows(approval_id),
    status TEXT NOT NULL CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'EXTENDED', 'NEGOTIATING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'REVOKED', 'SUPERSEDED')),
    expires_at TEXT,
    extended_at TEXT,
    responded_at TEXT,
    candidate_counter_note TEXT,
    decline_reason TEXT,
    created_by TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS background_checks (
    bgc_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id),
    vendor_name TEXT NOT NULL,
    package_level TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('INITIATED', 'IN_PROGRESS', 'GREEN', 'YELLOW', 'RED', 'YELLOW_WAIVED', 'APPEAL_PENDING', 'APPEAL_CLEARED')),
    items_json TEXT NOT NULL,
    risk_summary TEXT,
    waiver_approval_id TEXT REFERENCES approval_workflows(approval_id),
    initiated_by TEXT NOT NULL,
    initiated_at TEXT NOT NULL,
    completed_at TEXT
);

CREATE TABLE IF NOT EXISTS onboarding_handoffs (
    handoff_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL UNIQUE REFERENCES applications(application_id),
    offer_id TEXT NOT NULL REFERENCES offers(offer_id),
    candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id),
    req_id TEXT NOT NULL REFERENCES requisitions(req_id),
    planned_start_date TEXT NOT NULL,
    actual_start_date TEXT,
    medical_check_status TEXT NOT NULL,
    documents_verified INTEGER NOT NULL DEFAULT 0,
    mentor_employee_id TEXT REFERENCES employees(employee_id),
    laptop_spec TEXT NOT NULL,
    workstation_city TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('PRE_ONBOARDING', 'READY', 'ONBOARDED', 'NO_SHOW', 'WITHDRAWN', 'PROBATION_EXITED')),
    probation_exit_date TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

-- G. 归属权、结算、内推与校招表 (5，agencies 已在前面定义)
CREATE TABLE IF NOT EXISTS agency_ownerships (
    ownership_id TEXT PRIMARY KEY,
    candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id),
    owner_type TEXT NOT NULL,
    agency_id TEXT REFERENCES agencies(agency_id),
    effective_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    status TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS agency_settlements (
    settlement_id TEXT PRIMARY KEY,
    agency_id TEXT NOT NULL REFERENCES agencies(agency_id),
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    handoff_id TEXT NOT NULL REFERENCES onboarding_handoffs(handoff_id),
    annual_package_cny REAL NOT NULL,
    fee_rate_pct REAL NOT NULL,
    fee_amount_cny REAL NOT NULL,
    guarantee_end_date TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('LOCKED_IN_GUARANTEE', 'ELIGIBLE', 'PENDING_APPROVAL', 'APPROVED_FOR_PAYMENT', 'PAID', 'VOIDED_PROBATION_EXIT')),
    approval_id TEXT REFERENCES approval_workflows(approval_id),
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS referral_bonuses (
    bonus_id TEXT PRIMARY KEY,
    application_id TEXT NOT NULL UNIQUE REFERENCES applications(application_id),
    referrer_employee_id TEXT NOT NULL REFERENCES employees(employee_id),
    candidate_level TEXT NOT NULL,
    bonus_amount_cny REAL NOT NULL,
    eligible_date TEXT,
    status TEXT NOT NULL CHECK (status IN ('PENDING_ONBOARD', 'WAITING_PROBATION', 'ELIGIBLE', 'APPROVED', 'INELIGIBLE_POLICY', 'VOIDED')),
    ineligible_reason TEXT
);

CREATE TABLE IF NOT EXISTS campus_events (
    event_id TEXT PRIMARY KEY,
    event_name TEXT NOT NULL,
    school TEXT NOT NULL,
    city TEXT NOT NULL,
    event_type TEXT NOT NULL,
    req_id TEXT REFERENCES requisitions(req_id),
    start_at TEXT NOT NULL,
    end_at TEXT NOT NULL,
    capacity INTEGER NOT NULL,
    interviewer_ids_json TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED'))
);

CREATE TABLE IF NOT EXISTS campus_event_participants (
    participant_id TEXT PRIMARY KEY,
    event_id TEXT NOT NULL REFERENCES campus_events(event_id),
    application_id TEXT NOT NULL REFERENCES applications(application_id),
    batch_group TEXT,
    attendance_status TEXT NOT NULL,
    evaluation_result TEXT,
    score REAL,
    note TEXT,
    UNIQUE(event_id, application_id)
);

"""

INDEX_DDL = """
-- 高频查询索引
CREATE INDEX IF NOT EXISTS idx_departments_parent
    ON departments(parent_department_id);
CREATE INDEX IF NOT EXISTS idx_employees_department_status
    ON employees(department_id, employment_status);
CREATE INDEX IF NOT EXISTS idx_employees_status
    ON employees(employment_status);
CREATE INDEX IF NOT EXISTS idx_requisitions_department_status
    ON requisitions(department_id, status);
CREATE INDEX IF NOT EXISTS idx_requisitions_status_recruitment
    ON requisitions(status, recruitment_type);
CREATE INDEX IF NOT EXISTS idx_requisitions_hm_status
    ON requisitions(hiring_manager_id, status);
CREATE INDEX IF NOT EXISTS idx_requisitions_recruiter_status
    ON requisitions(recruiter_id, status);
CREATE INDEX IF NOT EXISTS idx_applications_cand_req_stage
    ON applications(candidate_id, req_id, stage);
CREATE INDEX IF NOT EXISTS idx_applications_req_stage
    ON applications(req_id, stage);
CREATE INDEX IF NOT EXISTS idx_applications_stage
    ON applications(stage);
CREATE INDEX IF NOT EXISTS idx_applications_source_channel
    ON applications(source_channel);
CREATE INDEX IF NOT EXISTS idx_applications_agency
    ON applications(agency_id);
CREATE INDEX IF NOT EXISTS idx_applications_referrer
    ON applications(referrer_employee_id);
CREATE INDEX IF NOT EXISTS idx_interviews_start_status
    ON interviews(start_at, status);
CREATE INDEX IF NOT EXISTS idx_interviews_app
    ON interviews(application_id);
CREATE INDEX IF NOT EXISTS idx_interview_interviewers_interviewer
    ON interview_interviewers(interviewer_id, interview_id);
CREATE INDEX IF NOT EXISTS idx_interviews_status_sla_due
    ON interviews(status, sla_overdue, feedback_due_at);
CREATE INDEX IF NOT EXISTS idx_interview_fb_application
    ON interview_feedbacks(application_id);
CREATE INDEX IF NOT EXISTS idx_approval_nodes_assignee_decision
    ON approval_nodes(assignee_id, decision);
CREATE INDEX IF NOT EXISTS idx_approval_nodes_approval_step
    ON approval_nodes(approval_id, step_no);
CREATE INDEX IF NOT EXISTS idx_approval_nodes_reviewer
    ON approval_nodes(approval_id, decided_by);
CREATE INDEX IF NOT EXISTS idx_approval_workflows_biz
    ON approval_workflows(biz_type, biz_id);
CREATE INDEX IF NOT EXISTS idx_approval_workflows_requester_status
    ON approval_workflows(requester_id, status);
CREATE INDEX IF NOT EXISTS idx_audit_logs_occurred_entity
    ON audit_logs(occurred_at, entity_id);
CREATE INDEX IF NOT EXISTS idx_audit_logs_entity_audit
    ON audit_logs(entity_id, audit_id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_logs_operator_audit
    ON audit_logs(operator_id, audit_id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_logs_result_status_audit
    ON audit_logs(result_status, audit_id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_logs_tool_name_audit
    ON audit_logs(tool_name, audit_id DESC);
CREATE INDEX IF NOT EXISTS idx_slots_interviewer_start
    ON interviewer_slots(interviewer_id, start_at);
CREATE INDEX IF NOT EXISTS idx_slots_status_start
    ON interviewer_slots(status, start_at);
CREATE INDEX IF NOT EXISTS idx_interviewer_slots_booked_interview
    ON interviewer_slots(booked_interview_id);
CREATE INDEX IF NOT EXISTS idx_offers_app_latest
    ON offers(application_id, is_latest);
CREATE INDEX IF NOT EXISTS idx_offers_status_expires
    ON offers(status, expires_at);
CREATE INDEX IF NOT EXISTS idx_bgc_application_initiated
    ON background_checks(application_id, initiated_at DESC);
CREATE INDEX IF NOT EXISTS idx_ownerships_cand_status
    ON agency_ownerships(candidate_id, status);
CREATE INDEX IF NOT EXISTS idx_ownerships_status_expires
    ON agency_ownerships(status, expires_at);
CREATE INDEX IF NOT EXISTS idx_settlements_agency_status
    ON agency_settlements(agency_id, status);
CREATE INDEX IF NOT EXISTS idx_settlements_status_guarantee
    ON agency_settlements(status, guarantee_end_date);
CREATE INDEX IF NOT EXISTS idx_settlements_application
    ON agency_settlements(application_id);
CREATE INDEX IF NOT EXISTS idx_referrals_status_eligible
    ON referral_bonuses(status, eligible_date);
CREATE INDEX IF NOT EXISTS idx_assessments_application
    ON assessments(application_id, assigned_at);
CREATE INDEX IF NOT EXISTS idx_assessments_status_deadline
    ON assessments(status, deadline_at);
CREATE INDEX IF NOT EXISTS idx_campus_events_req
    ON campus_events(req_id);
CREATE INDEX IF NOT EXISTS idx_campus_events_status_start
    ON campus_events(status, start_at);
CREATE INDEX IF NOT EXISTS idx_campus_participants_app
    ON campus_event_participants(application_id);
CREATE INDEX IF NOT EXISTS idx_campus_participants_event_result
    ON campus_event_participants(event_id, evaluation_result);
CREATE INDEX IF NOT EXISTS idx_talent_pool_candidate_status
    ON talent_pool_entries(candidate_id, status);
CREATE INDEX IF NOT EXISTS idx_blacklist_active_phone
    ON blacklist_entries(active, phone);
CREATE INDEX IF NOT EXISTS idx_blacklist_active_email
    ON blacklist_entries(active, email);
CREATE INDEX IF NOT EXISTS idx_blacklist_candidate
    ON blacklist_entries(candidate_id);
CREATE INDEX IF NOT EXISTS idx_headcount_budgets_department_quarter
    ON headcount_budgets(department_id, fiscal_quarter);
CREATE INDEX IF NOT EXISTS idx_onboarding_handoffs_status
    ON onboarding_handoffs(status);
"""

SCHEMA_DDL = TABLE_DDL + "\n" + INDEX_DDL


class _CachedConnection:
    __slots__ = ("connection", "identity", "generation")

    def __init__(
        self,
        connection: sqlite3.Connection,
        identity: tuple[int, int],
        generation: int,
    ) -> None:
        self.connection = connection
        self.identity = identity
        self.generation = generation


def _close_quietly(connection: sqlite3.Connection) -> None:
    try:
        connection.close()
    except Exception:
        pass


class _ThreadConnectionState:
    __slots__ = ("pid", "entries", "__weakref__")

    def __init__(self) -> None:
        self.pid = os.getpid()
        self.entries: OrderedDict[Path, _CachedConnection] = OrderedDict()

    def close_path(self, path: Path) -> None:
        entry = self.entries.pop(path, None)
        if entry is not None:
            _close_quietly(entry.connection)

    def close_all(self) -> None:
        entries = list(self.entries.values())
        self.entries.clear()
        for entry in entries:
            _close_quietly(entry.connection)

    def __del__(self) -> None:
        try:
            self.close_all()
        except Exception:
            pass


_STATE_LOCK = threading.RLock()
_INITIALIZED: dict[Path, tuple[int, int, int]] = {}
_PATH_GENERATIONS: dict[Path, int] = {}
_THREAD_LOCAL = threading.local()
_ALL_THREAD_STATES: weakref.WeakSet[_ThreadConnectionState] = weakref.WeakSet()


def _file_identity(path: Path) -> tuple[int, int] | None:
    try:
        stat_result = path.stat()
    except OSError:
        return None
    return (stat_result.st_dev, stat_result.st_ino)


def _get_thread_state() -> _ThreadConnectionState:
    state = getattr(_THREAD_LOCAL, "state", None)
    if not isinstance(state, _ThreadConnectionState) or state.pid != os.getpid():
        state = _ThreadConnectionState()
        _THREAD_LOCAL.state = state
        with _STATE_LOCK:
            _ALL_THREAD_STATES.add(state)
    return state


def _close_all_registered_connections(path: Path | None = None) -> None:
    with _STATE_LOCK:
        states = list(_ALL_THREAD_STATES)
    for state in states:
        if state.pid != os.getpid():
            continue
        if path is None:
            state.close_all()
        else:
            state.close_path(path)


def _close_current_thread_connections() -> None:
    _close_all_registered_connections(None)


def _reset_globals_after_fork() -> None:
    global _STATE_LOCK, _THREAD_LOCAL, _ALL_THREAD_STATES
    _STATE_LOCK = threading.RLock()
    _THREAD_LOCAL = threading.local()
    _ALL_THREAD_STATES = weakref.WeakSet()
    _INITIALIZED.clear()
    _PATH_GENERATIONS.clear()


atexit.register(_close_current_thread_connections)
if hasattr(os, "register_at_fork"):
    os.register_at_fork(after_in_child=_reset_globals_after_fork)


def replace_interview_interviewers(
    conn: sqlite3.Connection, interview_id: str, interviewer_ids: list[str]
) -> None:
    """按面试场次同步面试官关联表，JSON 字段保持兼容。"""
    conn.execute(
        "DELETE FROM interview_interviewers WHERE interview_id = ?",
        (interview_id,),
    )
    rows: list[tuple[str, str]] = []
    seen: set[str] = set()
    for emp_id in interviewer_ids:
        key = str(emp_id)
        if key in seen:
            continue
        seen.add(key)
        rows.append((interview_id, key))
    if rows:
        conn.executemany(
            "INSERT OR IGNORE INTO interview_interviewers (interview_id, interviewer_id) "
            "VALUES (?, ?)",
            rows,
        )


def sync_all_interview_interviewers(conn: sqlite3.Connection) -> None:
    """从 interviews.interviewer_ids_json 全量重建面试官关联表。"""
    conn.execute("DELETE FROM interview_interviewers")
    interview_rows = conn.execute(
        "SELECT interview_id, interviewer_ids_json FROM interviews"
    ).fetchall()
    associations: list[tuple[str, str]] = []
    for row in interview_rows:
        raw = row[1]
        if not raw:
            continue
        try:
            interviewer_ids = json.loads(raw)
        except (TypeError, ValueError):
            continue
        if not isinstance(interviewer_ids, list):
            continue
        seen: set[str] = set()
        for emp_id in interviewer_ids:
            key = str(emp_id)
            if key in seen:
                continue
            seen.add(key)
            associations.append((row[0], key))
    if associations:
        conn.executemany(
            "INSERT OR IGNORE INTO interview_interviewers (interview_id, interviewer_id) "
            "VALUES (?, ?)",
            associations,
        )


def _ensure_association_schema(conn: sqlite3.Connection) -> None:
    table_row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'interview_interviewers'"
    ).fetchone()
    index_row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'index' "
        "AND name = 'idx_interview_interviewers_interviewer'"
    ).fetchone()
    if table_row is not None and index_row is not None:
        return
    conn.execute("BEGIN IMMEDIATE")
    try:
        table_exists = (
            conn.execute(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' "
                "AND name = 'interview_interviewers'"
            ).fetchone()
            is not None
        )
        if not table_exists:
            conn.execute(
                "CREATE TABLE interview_interviewers ("
                "interview_id TEXT NOT NULL REFERENCES interviews(interview_id), "
                "interviewer_id TEXT NOT NULL, "
                "PRIMARY KEY (interview_id, interviewer_id))"
            )
        sync_all_interview_interviewers(conn)
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_interview_interviewers_interviewer "
            "ON interview_interviewers(interviewer_id, interview_id)"
        )
        conn.execute("COMMIT")
    except BaseException:
        if conn.in_transaction:
            try:
                conn.execute("ROLLBACK")
            except sqlite3.Error:
                pass
        raise


def resolve_db_path(cli_state_file: str | None) -> Path:
    """按 CLI 参数 > 环境变量 > 默认临时路径解析 SQLite 数据库路径。"""
    if cli_state_file and cli_state_file.strip():
        return Path(cli_state_file.strip()).expanduser().resolve()
    env_value = os.environ.get("ENTERPRISE_RECRUITMENT_DB_PATH", "").strip()
    if env_value:
        return Path(env_value).expanduser().resolve()
    return (Path(tempfile.gettempdir()) / "athena-enterprise-recruitment" / "state.db").resolve()


def compute_request_hash(tool_name: str, payload: dict[str, Any]) -> str:
    """计算写操作参数规范化哈希（排除 idempotency_key 本身）。"""
    cleaned = {k: v for k, v in payload.items() if k != "idempotency_key"}
    canonical = json.dumps(
        {"tool_name": tool_name, "payload": cleaned},
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def next_entity_id(conn: sqlite3.Connection, table: str, id_col: str, prefix: str, width: int = 3) -> str:
    """按表内既有最大编号生成确定性递增 ID（如 REQ-2026-015）。"""
    row = conn.execute(
        f"SELECT {id_col} FROM {table} WHERE {id_col} LIKE ? ORDER BY {id_col} DESC LIMIT 1",
        (f"{prefix}%",),
    ).fetchone()
    if row is None:
        seq = 1
    else:
        tail = str(row[0])[len(prefix) :]
        try:
            seq = int(tail) + 1
        except ValueError:
            count_row = conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()
            seq = int(count_row[0]) + 1 if count_row else 1
    return f"{prefix}{seq:0{width}d}"


class RecruitmentDB:
    """SQLite WAL 共享数据库访问封装。"""

    def __init__(self, db_path: Path) -> None:
        self._db_path = db_path.expanduser().resolve()
        self._initialized = False

    @property
    def db_path(self) -> Path:
        return self._db_path

    def connect(self) -> sqlite3.Connection:
        """创建独立的已启用 WAL、外键和 busy_timeout 的连接（调用方负责关闭）。"""
        self._db_path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(str(self._db_path), timeout=10.0, isolation_level=None)
        try:
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA busy_timeout = 10000;")
            conn.execute("PRAGMA journal_mode = WAL;")
            conn.execute("PRAGMA synchronous = NORMAL;")
            conn.execute("PRAGMA foreign_keys = ON;")
        except Exception:
            _close_quietly(conn)
            raise
        return conn

    def close(self) -> None:
        """关闭当前线程缓存的数据库连接。"""
        state = _get_thread_state()
        state.close_path(self._db_path)

    def _invalidate_thread_connection(self) -> None:
        state = _get_thread_state()
        state.close_path(self._db_path)

    def _thread_connection(self) -> sqlite3.Connection:
        path = self._db_path
        state = _get_thread_state()
        identity = _file_identity(path)
        with _STATE_LOCK:
            generation = _PATH_GENERATIONS.get(path, 0)
        entry = state.entries.get(path)
        if (
            entry is not None
            and identity is not None
            and entry.identity == identity
            and entry.generation == generation
        ):
            state.entries.move_to_end(path)
            return entry.connection
        if entry is not None:
            state.close_path(path)
        with _STATE_LOCK:
            stale_paths = [
                cached_path
                for cached_path in list(state.entries)
                if _file_identity(cached_path) is None
            ]
            for stale_path in stale_paths:
                state.close_path(stale_path)
            while len(state.entries) >= _MAX_CACHED_CONNECTIONS:
                oldest_path = next(iter(state.entries))
                state.close_path(oldest_path)
        conn = self.connect()
        stored_identity = _file_identity(path) or identity
        if stored_identity is not None:
            state.entries[path] = _CachedConnection(conn, stored_identity, generation)
        return conn

    def ensure_initialized(self) -> None:
        """若数据库尚未初始化，则原子创建基线库。"""
        path = self._db_path
        with _STATE_LOCK:
            identity = _file_identity(path)
            cached = _INITIALIZED.get(path)
            if (
                cached is not None
                and identity is not None
                and cached == (os.getpid(), identity[0], identity[1])
            ):
                return
            if identity is not None:
                try:
                    file_size = path.stat().st_size
                except OSError:
                    file_size = 0
                if file_size > 0:
                    conn = self._thread_connection()
                    row = conn.execute(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name='system_meta'"
                    ).fetchone()
                    if row is not None:
                        meta = conn.execute(
                            "SELECT value FROM system_meta WHERE key='baseline_version'"
                        ).fetchone()
                        if meta is not None:
                            _ensure_association_schema(conn)
                            current_identity = _file_identity(path)
                            if current_identity is not None:
                                _INITIALIZED[path] = (
                                    os.getpid(),
                                    current_identity[0],
                                    current_identity[1],
                                )
                            return
            self.reset_to_baseline()

    def reset_to_baseline(self) -> dict[str, Any]:
        """在同目录构建全新基线 SQLite 文件后原子替换，并清理残留 WAL/SHM 文件。"""
        from mcp_servers.enterprise_recruitment.seed_data import seed_baseline_database

        path = self._db_path
        with _STATE_LOCK:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp_fd, tmp_name = tempfile.mkstemp(
                dir=str(path.parent),
                prefix=f".{path.name}.",
                suffix=".tmp",
            )
            os.close(tmp_fd)
            tmp_path = Path(tmp_name)
            try:
                conn = sqlite3.connect(str(tmp_path), timeout=10.0, isolation_level=None)
                conn.row_factory = sqlite3.Row
                try:
                    conn.execute("PRAGMA journal_mode = DELETE;")
                    conn.execute("PRAGMA synchronous = FULL;")
                    conn.execute("PRAGMA foreign_keys = ON;")
                    conn.executescript(SCHEMA_DDL)
                    conn.execute("BEGIN IMMEDIATE;")
                    seed_baseline_database(conn)
                    conn.execute("COMMIT;")
                except Exception:
                    try:
                        conn.execute("ROLLBACK;")
                    except sqlite3.Error:
                        pass
                    raise
                finally:
                    conn.close()

                _close_all_registered_connections(path)
                _INITIALIZED.pop(path, None)
                _PATH_GENERATIONS[path] = _PATH_GENERATIONS.get(path, 0) + 1
                for suffix in ("-wal", "-shm"):
                    sidecar = Path(f"{path}{suffix}")
                    if sidecar.exists():
                        sidecar.unlink(missing_ok=True)
                os.replace(tmp_path, path)
                tmp_path = None  # type: ignore[assignment]

                identity = _file_identity(path)
                if identity is not None:
                    _INITIALIZED[path] = (os.getpid(), identity[0], identity[1])
                conn2 = self._thread_connection()
                clock_row = conn2.execute(
                    "SELECT value FROM system_meta WHERE key='virtual_clock_iso'"
                ).fetchone()
                clock_iso = str(clock_row[0]) if clock_row else BASELINE_CLOCK_ISO
                return {
                    "ok": True,
                    "status": "reset",
                    "state_file": str(path),
                    "virtual_clock": clock_iso,
                    "baseline_version": BASELINE_VERSION,
                    "company_name": COMPANY_NAME,
                }
            finally:
                if tmp_path is not None and tmp_path.exists():
                    tmp_path.unlink(missing_ok=True)

    @contextmanager
    def read_connection(self) -> Iterator[sqlite3.Connection]:
        """获取线程复用的只读上下文连接。"""
        self.ensure_initialized()
        conn = self._thread_connection()
        try:
            yield conn
        finally:
            if conn.in_transaction:
                try:
                    conn.execute("ROLLBACK;")
                except sqlite3.Error:
                    pass

    @contextmanager
    def write_transaction(self) -> Iterator[sqlite3.Connection]:
        """在线程复用连接上获取 BEGIN IMMEDIATE 原子写事务上下文。"""
        self.ensure_initialized()
        conn = self._thread_connection()
        if conn.in_transaction:
            try:
                conn.execute("ROLLBACK;")
            except sqlite3.Error:
                pass
        try:
            conn.execute("BEGIN IMMEDIATE;")
            yield conn
            conn.execute("COMMIT;")
        except BaseException:
            if conn.in_transaction:
                try:
                    conn.execute("ROLLBACK;")
                except sqlite3.Error:
                    pass
            raise

    def get_virtual_clock(self, conn: sqlite3.Connection) -> str:
        """读取库内虚拟时钟 ISO 字符串。"""
        row = conn.execute(
            "SELECT value FROM system_meta WHERE key = 'virtual_clock_iso'"
        ).fetchone()
        return str(row[0]) if row else BASELINE_CLOCK_ISO

    def check_idempotency(
        self,
        conn: sqlite3.Connection,
        *,
        idempotency_key: str | None,
        tool_name: str,
        operator_id: str,
        request_hash: str,
    ) -> dict[str, Any] | None:
        """检查幂等键；命中且参数一致返回缓存结果，参数冲突抛 IDEMPOTENCY_CONFLICT。"""
        if not idempotency_key:
            return None
        row = conn.execute(
            "SELECT tool_name, operator_id, request_hash, response_json "
            "FROM idempotency_records WHERE idempotency_key = ?",
            (idempotency_key,),
        ).fetchone()
        if row is None:
            return None
        if row["tool_name"] != tool_name or row["request_hash"] != request_hash:
            raise RecruitmentError(
                ErrorCode.IDEMPOTENCY_CONFLICT,
                f"幂等键 {idempotency_key!r} 已被不同请求参数占用。",
                {
                    "idempotency_key": idempotency_key,
                    "existing_tool": row["tool_name"],
                    "requested_tool": tool_name,
                },
            )
        return json.loads(row["response_json"])

    def save_idempotency(
        self,
        conn: sqlite3.Connection,
        *,
        idempotency_key: str | None,
        tool_name: str,
        operator_id: str,
        request_hash: str,
        response: dict[str, Any],
    ) -> None:
        """在当前写事务中持久化幂等结果。"""
        if not idempotency_key:
            return
        clock = self.get_virtual_clock(conn)
        conn.execute(
            "INSERT OR REPLACE INTO idempotency_records "
            "(idempotency_key, tool_name, operator_id, request_hash, response_json, created_at) "
            "VALUES (?, ?, ?, ?, ?, ?)",
            (
                idempotency_key,
                tool_name,
                operator_id,
                request_hash,
                json.dumps(response, ensure_ascii=False, sort_keys=True),
                clock,
            ),
        )

    def append_audit_log(
        self,
        conn: sqlite3.Connection,
        *,
        profile: str,
        operator_id: str,
        tool_name: str,
        entity_type: str,
        entity_id: str,
        action: str,
        before_state: str | None = None,
        after_state: str | None = None,
        result_status: str = "SUCCESS",
        error_code: str | None = None,
        detail: dict[str, Any] | None = None,
    ) -> str:
        """在给定连接上写入一条审计日志。"""
        clock = self.get_virtual_clock(conn)
        audit_id = next_entity_id(conn, "audit_logs", "audit_id", "AUD-2026-", width=5)
        conn.execute(
            "INSERT INTO audit_logs "
            "(audit_id, occurred_at, profile, operator_id, tool_name, entity_type, entity_id, "
            "action, before_state, after_state, result_status, error_code, detail_json) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (
                audit_id,
                clock,
                profile,
                operator_id,
                tool_name,
                entity_type,
                entity_id,
                action,
                before_state,
                after_state,
                result_status,
                error_code,
                json.dumps(detail or {}, ensure_ascii=False, sort_keys=True),
            ),
        )
        return audit_id

    def record_failure_audit(
        self,
        *,
        profile: str,
        operator_id: str,
        tool_name: str,
        entity_type: str,
        entity_id: str,
        action: str,
        result_status: str,
        error_code: str,
        detail: dict[str, Any] | None = None,
    ) -> None:
        """在独立事务中记录 DENIED / ERROR 审计日志，避免随业务事务回滚丢失。"""
        try:
            with self.write_transaction() as conn:
                self.append_audit_log(
                    conn,
                    profile=profile,
                    operator_id=operator_id,
                    tool_name=tool_name,
                    entity_type=entity_type,
                    entity_id=entity_id,
                    action=action,
                    result_status=result_status,
                    error_code=error_code,
                    detail=detail,
                )
        except Exception:
            # 审计兜底写入失败不得覆盖原始业务异常
            pass

    def dump_snapshot(self) -> dict[str, Any]:
        """导出全库 28 张表的确定性排序 JSON 快照。"""
        with self.read_connection() as conn:
            tables_data: dict[str, list[dict[str, Any]]] = {}
            for table in ALL_TABLES:
                pk = TABLE_PRIMARY_KEYS[table]
                rows = conn.execute(f"SELECT * FROM {table} ORDER BY {pk} ASC").fetchall()
                tables_data[table] = [dict(r) for r in rows]
            return {
                "ok": True,
                "virtual_clock": self.get_virtual_clock(conn),
                "table_count": len(ALL_TABLES),
                "tables": tables_data,
            }
