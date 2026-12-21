"""SQLite WAL 持久化底座、12 张薪酬核查业务表 Schema、基线重置与审计落盘。"""

from __future__ import annotations

import atexit
import json
import os
import sqlite3
import threading
import uuid
from collections import OrderedDict
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

BASELINE_CLOCK_ISO = "2026-12-21T09:00:00+08:00"
_MAX_CACHED_CONNECTIONS = 8

ALL_TABLES: tuple[str, ...] = (
    "departments",
    "pay_groups",
    "employees",
    "payroll_runs",
    "payroll_employee_results",
    "payroll_line_items",
    "hr_personnel_events",
    "attendance_period_summaries",
    "manual_adjustments",
    "tax_social_ledgers",
    "payroll_variance_alerts",
    "payroll_audit_logs",
    "department_labor_budgets",
    "compensation_bands",
    "comp_exception_approvals",
)

TABLE_DDL = """
CREATE TABLE IF NOT EXISTS departments (
    department_id TEXT PRIMARY KEY,
    parent_department_id TEXT,
    name TEXT NOT NULL,
    cost_center_code TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS pay_groups (
    pay_group_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    legal_entity TEXT NOT NULL,
    currency TEXT NOT NULL DEFAULT 'CNY',
    pay_day INTEGER NOT NULL,
    is_confidential INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS employees (
    employee_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    department_id TEXT NOT NULL,
    pay_group_id TEXT NOT NULL,
    job_title TEXT NOT NULL,
    level TEXT NOT NULL,
    employment_status TEXT NOT NULL,
    hire_date TEXT NOT NULL,
    termination_date TEXT,
    social_security_city TEXT NOT NULL,
    roles_json TEXT NOT NULL,
    managed_pay_group_ids_json TEXT NOT NULL,
    managed_department_ids_json TEXT NOT NULL,
    bank_account_last4 TEXT NOT NULL,
    bank_account_hash TEXT NOT NULL,
    job_family TEXT NOT NULL DEFAULT 'GENERAL',
    city_tier TEXT NOT NULL DEFAULT 'T1',
    band_id TEXT,
    FOREIGN KEY (department_id) REFERENCES departments(department_id),
    FOREIGN KEY (pay_group_id) REFERENCES pay_groups(pay_group_id)
);

CREATE TABLE IF NOT EXISTS payroll_runs (
    run_id TEXT PRIMARY KEY,
    pay_group_id TEXT NOT NULL,
    period TEXT NOT NULL,
    run_type TEXT NOT NULL,
    status TEXT NOT NULL,
    prev_run_id TEXT,
    headcount INTEGER NOT NULL,
    total_gross_cents INTEGER NOT NULL,
    total_net_cents INTEGER NOT NULL,
    total_tax_cents INTEGER NOT NULL,
    total_employer_cost_cents INTEGER NOT NULL,
    calculated_by TEXT NOT NULL,
    calculated_at TEXT NOT NULL,
    reviewed_by TEXT,
    approved_by TEXT,
    FOREIGN KEY (pay_group_id) REFERENCES pay_groups(pay_group_id)
);

CREATE TABLE IF NOT EXISTS payroll_employee_results (
    result_id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    department_id TEXT NOT NULL,
    pay_group_id TEXT NOT NULL,
    is_confidential INTEGER NOT NULL DEFAULT 0,
    gross_pay_cents INTEGER NOT NULL,
    total_deduction_cents INTEGER NOT NULL,
    taxable_income_cents INTEGER NOT NULL,
    income_tax_cents INTEGER NOT NULL,
    social_security_emp_cents INTEGER NOT NULL,
    housing_fund_emp_cents INTEGER NOT NULL,
    net_pay_cents INTEGER NOT NULL,
    employer_cost_cents INTEGER NOT NULL,
    bank_account_changed_flag INTEGER NOT NULL DEFAULT 0,
    net_pay_status TEXT NOT NULL,
    UNIQUE(run_id, employee_id),
    FOREIGN KEY (run_id) REFERENCES payroll_runs(run_id),
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS payroll_line_items (
    item_id TEXT PRIMARY KEY,
    result_id TEXT NOT NULL,
    run_id TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    item_code TEXT NOT NULL,
    item_name TEXT NOT NULL,
    category TEXT NOT NULL,
    amount_cents INTEGER NOT NULL,
    source_type TEXT NOT NULL,
    source_ref_id TEXT,
    FOREIGN KEY (result_id) REFERENCES payroll_employee_results(result_id),
    FOREIGN KEY (run_id) REFERENCES payroll_runs(run_id),
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS hr_personnel_events (
    event_id TEXT PRIMARY KEY,
    employee_id TEXT NOT NULL,
    event_type TEXT NOT NULL,
    effective_date TEXT NOT NULL,
    old_value_json TEXT,
    new_value_json TEXT,
    approval_id TEXT,
    approval_status TEXT NOT NULL,
    synced_to_payroll_run_id TEXT,
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS attendance_period_summaries (
    summary_id TEXT PRIMARY KEY,
    employee_id TEXT NOT NULL,
    period TEXT NOT NULL,
    scheduled_work_days REAL NOT NULL,
    actual_work_days REAL NOT NULL,
    unpaid_leave_days REAL NOT NULL,
    sick_leave_days REAL NOT NULL,
    overtime_weekday_hours REAL NOT NULL,
    overtime_weekend_hours REAL NOT NULL,
    overtime_holiday_hours REAL NOT NULL,
    late_count INTEGER NOT NULL,
    sync_status TEXT NOT NULL,
    UNIQUE(employee_id, period),
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS manual_adjustments (
    adjustment_id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL,
    employee_id TEXT NOT NULL,
    item_code TEXT NOT NULL,
    item_name TEXT NOT NULL,
    amount_cents INTEGER NOT NULL,
    reason TEXT NOT NULL,
    submitted_by TEXT NOT NULL,
    approved_by TEXT,
    approval_status TEXT NOT NULL,
    supporting_doc_ref TEXT,
    created_at TEXT NOT NULL,
    FOREIGN KEY (run_id) REFERENCES payroll_runs(run_id),
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS tax_social_ledgers (
    ledger_id TEXT PRIMARY KEY,
    employee_id TEXT NOT NULL,
    period TEXT NOT NULL,
    ytd_taxable_income_cents INTEGER NOT NULL,
    ytd_special_deduction_cents INTEGER NOT NULL,
    ytd_tax_paid_cents INTEGER NOT NULL,
    prev_tax_bracket_rate REAL NOT NULL,
    curr_tax_bracket_rate REAL NOT NULL,
    bracket_jumped_flag INTEGER NOT NULL DEFAULT 0,
    ss_city TEXT NOT NULL,
    ss_base_cents INTEGER NOT NULL,
    prev_ss_base_cents INTEGER NOT NULL,
    ss_retro_adjustment_cents INTEGER NOT NULL DEFAULT 0,
    UNIQUE(employee_id, period),
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id)
);

CREATE TABLE IF NOT EXISTS payroll_variance_alerts (
    alert_id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL,
    scope_type TEXT NOT NULL,
    scope_id TEXT NOT NULL,
    department_id TEXT,
    rule_code TEXT NOT NULL,
    severity TEXT NOT NULL,
    metric_value TEXT NOT NULL,
    threshold_value TEXT NOT NULL,
    detail_json TEXT NOT NULL,
    status TEXT NOT NULL,
    FOREIGN KEY (run_id) REFERENCES payroll_runs(run_id)
);

CREATE TABLE IF NOT EXISTS payroll_audit_logs (
    log_id TEXT PRIMARY KEY,
    occurred_at TEXT NOT NULL,
    operator_id TEXT NOT NULL,
    profile TEXT NOT NULL,
    tool_name TEXT NOT NULL,
    action TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    outcome TEXT NOT NULL,
    error_code TEXT,
    detail_json TEXT
);

CREATE TABLE IF NOT EXISTS department_labor_budgets (
    budget_id TEXT PRIMARY KEY,
    department_id TEXT NOT NULL,
    fiscal_year INTEGER NOT NULL,
    period TEXT NOT NULL,
    budget_headcount INTEGER NOT NULL,
    budget_gross_cents INTEGER NOT NULL,
    budget_employer_cost_cents INTEGER NOT NULL,
    budget_overtime_cents INTEGER NOT NULL,
    budget_bonus_cents INTEGER NOT NULL,
    budget_severance_cents INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    UNIQUE(department_id, period),
    FOREIGN KEY (department_id) REFERENCES departments(department_id)
);

CREATE TABLE IF NOT EXISTS compensation_bands (
    band_id TEXT PRIMARY KEY,
    job_family TEXT NOT NULL,
    level TEXT NOT NULL,
    city_tier TEXT NOT NULL,
    min_monthly_base_cents INTEGER NOT NULL,
    mid_monthly_base_cents INTEGER NOT NULL,
    max_monthly_base_cents INTEGER NOT NULL,
    effective_from TEXT NOT NULL,
    effective_to TEXT
);

CREATE TABLE IF NOT EXISTS comp_exception_approvals (
    exception_id TEXT PRIMARY KEY,
    employee_id TEXT NOT NULL,
    department_id TEXT NOT NULL,
    period TEXT NOT NULL,
    exception_type TEXT NOT NULL,
    amount_cents INTEGER NOT NULL,
    justification TEXT NOT NULL,
    requested_by TEXT NOT NULL,
    level1_approver TEXT,
    level2_approver TEXT,
    required_approval_level INTEGER NOT NULL DEFAULT 1,
    approval_status TEXT NOT NULL,
    approved_at TEXT,
    related_run_id TEXT,
    supporting_doc_ref TEXT,
    FOREIGN KEY (employee_id) REFERENCES employees(employee_id),
    FOREIGN KEY (department_id) REFERENCES departments(department_id)
);

CREATE INDEX IF NOT EXISTS idx_pay_runs_period ON payroll_runs(period, pay_group_id);
CREATE INDEX IF NOT EXISTS idx_pay_results_run_dept ON payroll_employee_results(run_id, department_id);
CREATE INDEX IF NOT EXISTS idx_pay_items_run_emp ON payroll_line_items(run_id, employee_id);
CREATE INDEX IF NOT EXISTS idx_pay_items_run_code ON payroll_line_items(run_id, item_code);
CREATE INDEX IF NOT EXISTS idx_alerts_run_sev ON payroll_variance_alerts(run_id, severity, status);
CREATE INDEX IF NOT EXISTS idx_manual_adj_run ON manual_adjustments(run_id, approval_status);
CREATE INDEX IF NOT EXISTS idx_hr_events_emp ON hr_personnel_events(employee_id, effective_date);
CREATE INDEX IF NOT EXISTS idx_audit_logs_time ON payroll_audit_logs(occurred_at, outcome);
CREATE INDEX IF NOT EXISTS idx_dept_budgets_period ON department_labor_budgets(department_id, period);
CREATE INDEX IF NOT EXISTS idx_comp_exc_period ON comp_exception_approvals(period, exception_type, approval_status);
"""


def _configure_connection(conn: sqlite3.Connection) -> None:
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA synchronous = NORMAL")
    conn.execute("PRAGMA foreign_keys = ON")
    conn.execute("PRAGMA busy_timeout = 5000")


def _now_iso() -> str:
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


class PayrollDB:
    """薪酬核查 SQLite 数据库管理器。"""

    def __init__(self, db_path: str | Path) -> None:
        self.db_path = Path(db_path).expanduser().resolve()
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_lock = threading.Lock()
        self._thread_local = threading.local()
        self._tracked_connections: list[sqlite3.Connection] = []
        self._tracked_lock = threading.Lock()
        atexit.register(self.close_all)
        self.ensure_initialized()

    def _get_conn_cache(self) -> OrderedDict[str, sqlite3.Connection]:
        cache = getattr(self._thread_local, "conns", None)
        if cache is None:
            cache = OrderedDict()
            self._thread_local.conns = cache
        return cache

    def _open_connection(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=10.0)
        _configure_connection(conn)
        with self._tracked_lock:
            self._tracked_connections.append(conn)
        return conn

    def _get_thread_connection(self) -> sqlite3.Connection:
        key = str(self.db_path)
        cache = self._get_conn_cache()
        conn = cache.get(key)
        if conn is not None:
            cache.move_to_end(key)
            return conn
        conn = self._open_connection()
        cache[key] = conn
        while len(cache) > _MAX_CACHED_CONNECTIONS:
            _, evicted = cache.popitem(last=False)
            evicted.close()
        return conn

    @contextmanager
    def connect(self) -> Iterator[sqlite3.Connection]:
        conn = self._get_thread_connection()
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise

    def close_all(self) -> None:
        with self._tracked_lock:
            conns = list(self._tracked_connections)
            self._tracked_connections.clear()
        for conn in conns:
            try:
                conn.close()
            except sqlite3.Error:
                pass
        cache = getattr(self._thread_local, "conns", None)
        if cache is not None:
            cache.pop(str(self.db_path), None)

    def ensure_initialized(self) -> None:
        with self._init_lock:
            with self.connect() as conn:
                conn.executescript(TABLE_DDL)
                self._migrate_employee_columns(conn)
                count = conn.execute("SELECT COUNT(*) FROM departments").fetchone()[0]
                if count == 0:
                    from mcp_servers.enterprise_payroll.seed_data import seed_baseline

                    seed_baseline(conn)
                    return
                band_count = conn.execute("SELECT COUNT(*) FROM compensation_bands").fetchone()[0]
                if band_count == 0:
                    from mcp_servers.enterprise_payroll.seed_data import (
                        seed_comp_analytics_extension,
                    )

                    seed_comp_analytics_extension(conn)

    @staticmethod
    def _migrate_employee_columns(conn: sqlite3.Connection) -> None:
        existing_cols = {
            row["name"]
            for row in conn.execute("PRAGMA table_info(employees)").fetchall()
        }
        additions = (
            ("job_family", "TEXT NOT NULL DEFAULT 'GENERAL'"),
            ("city_tier", "TEXT NOT NULL DEFAULT 'T1'"),
            ("band_id", "TEXT"),
        )
        for col_name, col_def in additions:
            if col_name not in existing_cols:
                conn.execute(f"ALTER TABLE employees ADD COLUMN {col_name} {col_def}")

    def reset_to_baseline(self) -> dict[str, Any]:
        from mcp_servers.enterprise_payroll.seed_data import seed_baseline

        with self._init_lock:
            with self.connect() as conn:
                conn.executescript(TABLE_DDL)
                conn.execute("PRAGMA foreign_keys = OFF")
                for table in reversed(ALL_TABLES):
                    conn.execute(f"DELETE FROM {table}")
                conn.execute("PRAGMA foreign_keys = ON")
                seed_baseline(conn)
                counts = {
                    table: int(
                        conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                    )
                    for table in ALL_TABLES
                }
        return {"table_counts": counts, "baseline_clock": BASELINE_CLOCK_ISO}

    def dump_snapshot(self) -> dict[str, Any]:
        with self.connect() as conn:
            tables: dict[str, list[dict[str, Any]]] = {}
            for table in ALL_TABLES:
                rows = conn.execute(f"SELECT * FROM {table}").fetchall()
                tables[table] = [dict(row) for row in rows]
        return {
            "baseline_clock": BASELINE_CLOCK_ISO,
            "tables": tables,
        }

    def write_audit_log(
        self,
        *,
        operator_id: str,
        profile: str,
        tool_name: str,
        action: str,
        entity_type: str,
        entity_id: str,
        outcome: str,
        error_code: str | None = None,
        detail: dict[str, Any] | None = None,
        occurred_at: str | None = None,
    ) -> str:
        log_id = f"AUD-{uuid.uuid4().hex[:12].upper()}"
        detail_json = json.dumps(detail or {}, ensure_ascii=False)
        with self.connect() as conn:
            conn.execute(
                """
                INSERT INTO payroll_audit_logs (
                    log_id, occurred_at, operator_id, profile, tool_name,
                    action, entity_type, entity_id, outcome, error_code, detail_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    log_id,
                    occurred_at or _now_iso(),
                    operator_id,
                    profile,
                    tool_name,
                    action,
                    entity_type,
                    entity_id,
                    outcome,
                    error_code,
                    detail_json,
                ),
            )
        return log_id


def resolve_db_path(cli_state_file: str | None) -> Path:
    if cli_state_file and cli_state_file.strip():
        return Path(cli_state_file.strip()).expanduser().resolve()
    env_value = os.environ.get("ENTERPRISE_PAYROLL_DB_PATH", "").strip()
    if env_value:
        return Path(env_value).expanduser().resolve()
    import tempfile

    return (
        Path(tempfile.gettempdir()) / "athena-enterprise-payroll" / "state.db"
    ).resolve()
