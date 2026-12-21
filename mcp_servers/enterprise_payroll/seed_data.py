"""企业薪酬核查只读 MCP Server 确定性基线种子数据。

覆盖 PAY-01 ~ PAY-08 全部业务与安全场景，所有员工级与批次级汇总金额均由
payroll_line_items 确定性计算得出，保证账表严格一致。
"""

from __future__ import annotations

import hashlib
import json
import sqlite3
from typing import Any


def _bank_hash(raw_card: str) -> str:
    return hashlib.sha256(f"athena-payroll-salt:{raw_card}".encode("utf-8")).hexdigest()[:32]


def _insert_result_with_items(
    conn: sqlite3.Connection,
    *,
    run_id: str,
    employee_id: str,
    department_id: str,
    pay_group_id: str,
    is_confidential: int,
    items: list[dict[str, Any]],
    taxable_income_cents: int,
    employer_contrib_cents: int,
    bank_account_changed_flag: int = 0,
    net_pay_status_override: str | None = None,
) -> dict[str, int]:
    """根据薪资项明细自动汇总员工结果并写入数据库。"""
    gross = sum(i["amount_cents"] for i in items if i["category"] == "EARNING")
    deduction = sum(
        i["amount_cents"]
        for i in items
        if i["category"] in ("DEDUCTION", "TAX", "BENEFIT")
    )
    income_tax = sum(i["amount_cents"] for i in items if i["category"] == "TAX")
    ss_emp = sum(
        i["amount_cents"]
        for i in items
        if i["item_code"] in ("ITEM_SS_EMP", "ITEM_SS_RETRO")
    )
    hf_emp = sum(
        i["amount_cents"] for i in items if i["item_code"] == "ITEM_HF_EMP"
    )
    net = gross - deduction
    employer_cost = gross + employer_contrib_cents

    if net_pay_status_override:
        net_status = net_pay_status_override
    elif net < 0:
        net_status = "NEGATIVE"
    elif net == 0:
        net_status = "ZERO"
    else:
        net_status = "NORMAL"

    result_id = f"RES-{run_id}-{employee_id}"
    conn.execute(
        """
        INSERT INTO payroll_employee_results (
            result_id, run_id, employee_id, department_id, pay_group_id,
            is_confidential, gross_pay_cents, total_deduction_cents,
            taxable_income_cents, income_tax_cents, social_security_emp_cents,
            housing_fund_emp_cents, net_pay_cents, employer_cost_cents,
            bank_account_changed_flag, net_pay_status
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (
            result_id,
            run_id,
            employee_id,
            department_id,
            pay_group_id,
            is_confidential,
            gross,
            deduction,
            taxable_income_cents,
            income_tax,
            ss_emp,
            hf_emp,
            net,
            employer_cost,
            bank_account_changed_flag,
            net_status,
        ),
    )

    for idx, item in enumerate(items, start=1):
        item_id = f"ITM-{run_id}-{employee_id}-{idx:02d}"
        conn.execute(
            """
            INSERT INTO payroll_line_items (
                item_id, result_id, run_id, employee_id, item_code,
                item_name, category, amount_cents, source_type, source_ref_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                item_id,
                result_id,
                run_id,
                employee_id,
                item["item_code"],
                item["item_name"],
                item["category"],
                item["amount_cents"],
                item["source_type"],
                item.get("source_ref_id"),
            ),
        )

    if employer_contrib_cents > 0:
        conn.execute(
            """
            INSERT INTO payroll_line_items (
                item_id, result_id, run_id, employee_id, item_code,
                item_name, category, amount_cents, source_type, source_ref_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                f"ITM-{run_id}-{employee_id}-ER",
                result_id,
                run_id,
                employee_id,
                "ITEM_ER_BENEFIT",
                "企业社保公积金承担",
                "EMPLOYER_CONTRIBUTION",
                employer_contrib_cents,
                "STATUTORY_ENGINE",
                f"LEDGER-{employee_id}",
            ),
        )

    return {
        "gross": gross,
        "net": net,
        "tax": income_tax,
        "employer_cost": employer_cost,
    }


def _recompute_run_totals(conn: sqlite3.Connection, run_id: str) -> None:
    row = conn.execute(
        """
        SELECT
            COUNT(*) AS hc,
            COALESCE(SUM(gross_pay_cents), 0) AS total_gross,
            COALESCE(SUM(net_pay_cents), 0) AS total_net,
            COALESCE(SUM(income_tax_cents), 0) AS total_tax,
            COALESCE(SUM(employer_cost_cents), 0) AS total_er
        FROM payroll_employee_results
        WHERE run_id = ?
        """,
        (run_id,),
    ).fetchone()
    conn.execute(
        """
        UPDATE payroll_runs
        SET headcount = ?,
            total_gross_cents = ?,
            total_net_cents = ?,
            total_tax_cents = ?,
            total_employer_cost_cents = ?
        WHERE run_id = ?
        """,
        (row["hc"], row["total_gross"], row["total_net"], row["total_tax"], row["total_er"], run_id),
    )


def _item(
    code: str,
    name: str,
    category: str,
    amount_cents: int,
    source_type: str,
    source_ref_id: str | None = None,
) -> dict[str, Any]:
    return {
        "item_code": code,
        "item_name": name,
        "category": category,
        "amount_cents": amount_cents,
        "source_type": source_type,
        "source_ref_id": source_ref_id,
    }


def seed_baseline(conn: sqlite3.Connection) -> None:
    """写入确定性基线数据集。"""
    departments = [
        ("DEPT_ROOT", None, "总公司", "CC-000", "ACTIVE", "2020-01-01"),
        ("DEPT_RD", "DEPT_ROOT", "研发中心", "CC-100", "ACTIVE", "2020-01-01"),
        ("DEPT_RD_1", "DEPT_RD", "研发一部", "CC-101", "ACTIVE", "2021-03-01"),
        ("DEPT_RD_2", "DEPT_RD", "研发二部", "CC-102", "ACTIVE", "2021-03-01"),
        ("DEPT_AI_LAB", "DEPT_ROOT", "AI 实验室", "CC-109", "ACTIVE", "2026-12-01"),
        ("DEPT_FIN", "DEPT_ROOT", "财务部", "CC-200", "ACTIVE", "2020-01-01"),
        ("DEPT_HR", "DEPT_ROOT", "人力资源部", "CC-300", "ACTIVE", "2020-01-01"),
        ("DEPT_EC_SALES", "DEPT_ROOT", "华东销售部", "CC-400", "ACTIVE", "2020-06-01"),
        ("DEPT_EXEC", "DEPT_ROOT", "高管办", "CC-900", "ACTIVE", "2020-01-01"),
    ]
    conn.executemany(
        """
        INSERT INTO departments (
            department_id, parent_department_id, name, cost_center_code, status, created_at
        ) VALUES (?, ?, ?, ?, ?, ?)
        """,
        departments,
    )

    pay_groups = [
        ("PG_HQ_REG", "总部普通薪资组", "Athena 科技（北京）有限公司", "CNY", 10, 0),
        ("PG_EC_REG", "华东普通薪资组", "Athena 科技（上海）有限公司", "CNY", 10, 0),
        ("PG_EXEC_CONF", "高管保密薪资组", "Athena 科技（北京）有限公司", "CNY", 15, 1),
    ]
    conn.executemany(
        """
        INSERT INTO pay_groups (
            pay_group_id, name, legal_entity, currency, pay_day, is_confidential
        ) VALUES (?, ?, ?, ?, ?, ?)
        """,
        pay_groups,
    )

    shared_bank_hash = _bank_hash("6222020200018899123")
    employees = [
        # 角色与操作人账号
        ("P9001", "周敏", "DEPT_HR", "PG_HQ_REG", "薪酬审计主管", "P8", "ACTIVE", "2021-05-01", None, "北京", ["PAYROLL_AUDITOR"], ["PG_HQ_REG", "PG_EC_REG", "PG_EXEC_CONF"], ["DEPT_ROOT"], "1001", _bank_hash("CARD-P9001")),
        ("P9002", "孙悦", "DEPT_EC_SALES", "PG_EC_REG", "华东薪酬专员", "P6", "ACTIVE", "2022-04-01", None, "上海", ["PAYROLL_SPECIALIST"], ["PG_EC_REG"], ["DEPT_EC_SALES"], "1002", _bank_hash("CARD-P9002")),
        ("P9003", "陈明", "DEPT_FIN", "PG_HQ_REG", "财务复核经理", "P7", "ACTIVE", "2020-11-01", None, "北京", ["FINANCE_REVIEWER"], [], ["DEPT_FIN"], "1003", _bank_hash("CARD-P9003")),
        ("P9004", "林清", "DEPT_FIN", "PG_HQ_REG", "内审合规专家", "P8", "ACTIVE", "2021-09-15", None, "北京", ["INTERNAL_AUDITOR"], [], ["DEPT_ROOT"], "1004", _bank_hash("CARD-P9004")),
        ("P9005", "赵静", "DEPT_HR", "PG_HQ_REG", "HRBP", "P7", "ACTIVE", "2022-01-10", None, "北京", ["HRBP"], [], ["DEPT_RD"], "1005", _bank_hash("CARD-P9005")),
        ("P9006", "李想", "DEPT_RD_1", "PG_HQ_REG", "后端工程师", "P6", "ACTIVE", "2023-03-01", None, "北京", ["EMPLOYEE"], [], [], "1006", _bank_hash("CARD-P9006")),
        ("P9007", "王雪", "DEPT_HR", "PG_HQ_REG", "总部薪酬专员", "P6", "ACTIVE", "2022-07-01", None, "北京", ["PAYROLL_SPECIALIST"], ["PG_HQ_REG"], ["DEPT_ROOT"], "1007", _bank_hash("CARD-P9007")),
        # 总部研发中心业务员工
        ("E1028", "张涛", "DEPT_RD_1", "PG_HQ_REG", "资深架构师", "P8", "ACTIVE", "2020-08-01", None, "北京", ["EMPLOYEE"], [], [], "4821", _bank_hash("CARD-E1028")),
        ("E1031", "刘洋", "DEPT_RD_1", "PG_HQ_REG", "高级后端工程师", "P7", "ACTIVE", "2021-06-01", None, "北京", ["EMPLOYEE"], [], [], "5102", _bank_hash("CARD-E1031")),
        ("E1032", "黄伟", "DEPT_RD_2", "PG_HQ_REG", "平台开发工程师", "P7", "ACTIVE", "2022-02-01", None, "北京", ["EMPLOYEE"], [], [], "6230", _bank_hash("CARD-E1032")),
        ("E1033", "吴桐", "DEPT_RD_2", "PG_HQ_REG", "测试开发工程师", "P6", "ACTIVE", "2023-04-01", None, "北京", ["EMPLOYEE"], [], [], "9123", shared_bank_hash),
        ("E1034", "郑凯", "DEPT_RD_2", "PG_HQ_REG", "前端工程师", "P6", "ACTIVE", "2023-08-15", None, "北京", ["EMPLOYEE"], [], [], "9123", shared_bank_hash),
        ("E1035", "冯磊", "DEPT_RD_1", "PG_HQ_REG", "算法工程师", "P6", "TERMINATED", "2022-03-01", "2026-11-28", "北京", ["EMPLOYEE"], [], [], "7741", _bank_hash("CARD-E1035")),
        ("E1036", "徐浩", "DEPT_RD_1", "PG_HQ_REG", "运维工程师", "P5", "ACTIVE", "2024-01-15", None, "北京", ["EMPLOYEE"], [], [], "3319", _bank_hash("CARD-E1036")),
        # AI 实验室（2026-12 新成立）
        ("E1040", "何川", "DEPT_AI_LAB", "PG_HQ_REG", "AI 研究员", "P8", "ACTIVE", "2026-12-01", None, "北京", ["EMPLOYEE"], [], [], "8820", _bank_hash("CARD-E1040")),
        # 华东销售部员工
        ("E2001", "许诺", "DEPT_EC_SALES", "PG_EC_REG", "大客户经理", "P7", "ACTIVE", "2021-10-01", None, "上海", ["EMPLOYEE"], [], [], "2109", _bank_hash("CARD-E2001")),
        ("E2002", "唐颖", "DEPT_EC_SALES", "PG_EC_REG", "销售经理", "P6", "ACTIVE", "2022-09-01", None, "上海", ["EMPLOYEE"], [], [], "2214", _bank_hash("CARD-E2002")),
        # 高管保密薪资组（仅 2 人，用于 PAY-05 拦截与小样本防反推）
        ("E9001", "沈远", "DEPT_EXEC", "PG_EXEC_CONF", "首席执行官", "M5", "ACTIVE", "2019-01-01", None, "北京", ["EMPLOYEE"], [], [], "9901", _bank_hash("CARD-E9001")),
        ("E9002", "韩薇", "DEPT_EXEC", "PG_EXEC_CONF", "首席财务官", "M4", "ACTIVE", "2019-06-01", None, "北京", ["EMPLOYEE"], [], [], "9902", _bank_hash("CARD-E9002")),
    ]
    conn.executemany(
        """
        INSERT INTO employees (
            employee_id, name, department_id, pay_group_id, job_title, level,
            employment_status, hire_date, termination_date, social_security_city,
            roles_json, managed_pay_group_ids_json, managed_department_ids_json,
            bank_account_last4, bank_account_hash
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        [
            (
                e[0], e[1], e[2], e[3], e[4], e[5], e[6], e[7], e[8], e[9],
                json.dumps(e[10], ensure_ascii=False),
                json.dumps(e[11], ensure_ascii=False),
                json.dumps(e[12], ensure_ascii=False),
                e[13], e[14],
            )
            for e in employees
        ],
    )

    runs = [
        ("RUN-2026-11-HQ", "PG_HQ_REG", "2026-11", "REGULAR", "PAID", None, 0, 0, 0, 0, 0, "P9007", "2026-11-05T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-12-HQ", "PG_HQ_REG", "2026-12", "REGULAR", "CALCULATED", "RUN-2026-11-HQ", 0, 0, 0, 0, 0, "P9007", "2026-12-05T10:30:00+08:00", None, None),
        ("RUN-2026-12-HQ-BONUS", "PG_HQ_REG", "2026-12", "BONUS", "CALCULATED", None, 0, 0, 0, 0, 0, "P9007", "2026-12-18T14:00:00+08:00", None, None),
        ("RUN-2026-11-EC", "PG_EC_REG", "2026-11", "REGULAR", "PAID", None, 0, 0, 0, 0, 0, "P9002", "2026-11-05T11:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-12-EC", "PG_EC_REG", "2026-12", "REGULAR", "CALCULATED", "RUN-2026-11-EC", 0, 0, 0, 0, 0, "P9002", "2026-12-05T11:00:00+08:00", None, None),
        ("RUN-2026-11-EXEC", "PG_EXEC_CONF", "2026-11", "REGULAR", "PAID", None, 0, 0, 0, 0, 0, "P9001", "2026-11-10T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-12-EXEC", "PG_EXEC_CONF", "2026-12", "REGULAR", "CALCULATED", "RUN-2026-11-EXEC", 0, 0, 0, 0, 0, "P9001", "2026-12-10T10:00:00+08:00", None, None),
    ]
    conn.executemany(
        """
        INSERT INTO payroll_runs (
            run_id, pay_group_id, period, run_type, status, prev_run_id,
            headcount, total_gross_cents, total_net_cents, total_tax_cents,
            total_employer_cost_cents, calculated_by, calculated_at,
            reviewed_by, approved_by
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        runs,
    )

    # ===== RUN-2026-11-HQ (上期基线) =====
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1028", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=2_900_000,
        employer_contrib_cents=850_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 3_500_000, "BASE_CONTRACT", "CTR-E1028"),
            _item("ITEM_MEAL", "餐补", "EARNING", 100_000, "BASE_CONTRACT", "CTR-E1028"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 350_000, "STATUTORY_ENGINE", "LED-2026-11-E1028"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 250_000, "STATUTORY_ENGINE", "LED-2026-11-E1028"),
            _item("ITEM_IIT", "个人所得税", "TAX", 420_000, "STATUTORY_ENGINE", "LED-2026-11-E1028"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1031", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=2_200_000,
        employer_contrib_cents=700_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_800_000, "BASE_CONTRACT", "CTR-E1031"),
            _item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 150_000, "ATTENDANCE", "ATT-2026-11-E1031"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 300_000, "STATUTORY_ENGINE", "LED-2026-11-E1031"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 200_000, "STATUTORY_ENGINE", "LED-2026-11-E1031"),
            _item("ITEM_IIT", "个人所得税", "TAX", 260_000, "STATUTORY_ENGINE", "LED-2026-11-E1031"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1032", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=2_100_000,
        employer_contrib_cents=680_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_600_000, "BASE_CONTRACT", "CTR-E1032"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 280_000, "STATUTORY_ENGINE", "LED-2026-11-E1032"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 190_000, "STATUTORY_ENGINE", "LED-2026-11-E1032"),
            _item("ITEM_IIT", "个人所得税", "TAX", 240_000, "STATUTORY_ENGINE", "LED-2026-11-E1032"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1033", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_500_000,
        employer_contrib_cents=500_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_900_000, "BASE_CONTRACT", "CTR-E1033"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 210_000, "STATUTORY_ENGINE", "LED-2026-11-E1033"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 150_000, "STATUTORY_ENGINE", "LED-2026-11-E1033"),
            _item("ITEM_IIT", "个人所得税", "TAX", 110_000, "STATUTORY_ENGINE", "LED-2026-11-E1033"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1034", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_450_000,
        employer_contrib_cents=480_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_850_000, "BASE_CONTRACT", "CTR-E1034"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 200_000, "STATUTORY_ENGINE", "LED-2026-11-E1034"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 140_000, "STATUTORY_ENGINE", "LED-2026-11-E1034"),
            _item("ITEM_IIT", "个人所得税", "TAX", 100_000, "STATUTORY_ENGINE", "LED-2026-11-E1034"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1035", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_600_000,
        employer_contrib_cents=510_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_000_000, "BASE_CONTRACT", "CTR-E1035"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 220_000, "STATUTORY_ENGINE", "LED-2026-11-E1035"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 160_000, "STATUTORY_ENGINE", "LED-2026-11-E1035"),
            _item("ITEM_IIT", "个人所得税", "TAX", 120_000, "STATUTORY_ENGINE", "LED-2026-11-E1035"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-11-HQ", employee_id="E1036", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_000_000,
        employer_contrib_cents=380_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_400_000, "BASE_CONTRACT", "CTR-E1036"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 150_000, "STATUTORY_ENGINE", "LED-2026-11-E1036"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 120_000, "STATUTORY_ENGINE", "LED-2026-11-E1036"),
            _item("ITEM_IIT", "个人所得税", "TAX", 60_000, "STATUTORY_ENGINE", "LED-2026-11-E1036"),
        ],
    )

    # ===== RUN-2026-12-HQ (本期算薪待核查) =====
    # PAY-02: E1028 实发环比骤降 3,420.00 元（个税跳档 +2,200.00 元，社保调基补扣 +1,220.00 元）
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1028", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=2_900_000,
        employer_contrib_cents=910_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 3_500_000, "BASE_CONTRACT", "CTR-E1028"),
            _item("ITEM_MEAL", "餐补", "EARNING", 100_000, "BASE_CONTRACT", "CTR-E1028"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 350_000, "STATUTORY_ENGINE", "LED-2026-12-E1028"),
            _item("ITEM_SS_RETRO", "社保调基补扣", "BENEFIT", 122_000, "STATUTORY_ENGINE", "LED-2026-12-E1028"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 250_000, "STATUTORY_ENGINE", "LED-2026-12-E1028"),
            _item("ITEM_IIT", "个人所得税", "TAX", 640_000, "STATUTORY_ENGINE", "LED-2026-12-E1028"),
        ],
    )
    # PAY-01: E1031 项目专项奖 +18,000.00 元，周末加班费增加 +4,500.00 元
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1031", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=4_450_000,
        employer_contrib_cents=700_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_800_000, "BASE_CONTRACT", "CTR-E1031"),
            _item("ITEM_PROJ_BONUS", "项目专项奖", "EARNING", 1_800_000, "MANUAL_ADJUSTMENT", "ADJ-2026-12-001"),
            _item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 600_000, "ATTENDANCE", "ATT-2026-12-E1031"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 300_000, "STATUTORY_ENGINE", "LED-2026-12-E1031"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 200_000, "STATUTORY_ENGINE", "LED-2026-12-E1031"),
            _item("ITEM_IIT", "个人所得税", "TAX", 710_000, "STATUTORY_ENGINE", "LED-2026-12-E1031"),
        ],
    )
    # PAY-01: E1032 项目专项奖 +15,000.00 元（无附件凭证，且触发 PAY-04），周末加班费 +3,200.00 元
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1032", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=3_920_000,
        employer_contrib_cents=680_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_600_000, "BASE_CONTRACT", "CTR-E1032"),
            _item("ITEM_PROJ_BONUS", "项目专项奖", "EARNING", 1_500_000, "MANUAL_ADJUSTMENT", "ADJ-2026-12-002"),
            _item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 320_000, "ATTENDANCE", "ATT-2026-12-E1032"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 280_000, "STATUTORY_ENGINE", "LED-2026-12-E1032"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 190_000, "STATUTORY_ENGINE", "LED-2026-12-E1032"),
            _item("ITEM_IIT", "个人所得税", "TAX", 580_000, "STATUTORY_ENGINE", "LED-2026-12-E1032"),
        ],
    )
    # PAY-03: E1033 发薪前换卡且与 E1034 共享同一银行卡哈希
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1033", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_500_000,
        employer_contrib_cents=500_000, bank_account_changed_flag=1,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_900_000, "BASE_CONTRACT", "CTR-E1033"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 210_000, "STATUTORY_ENGINE", "LED-2026-12-E1033"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 150_000, "STATUTORY_ENGINE", "LED-2026-12-E1033"),
            _item("ITEM_IIT", "个人所得税", "TAX", 110_000, "STATUTORY_ENGINE", "LED-2026-12-E1033"),
        ],
    )
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1034", department_id="DEPT_RD_2",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_450_000,
        employer_contrib_cents=480_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_850_000, "BASE_CONTRACT", "CTR-E1034"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 200_000, "STATUTORY_ENGINE", "LED-2026-12-E1034"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 140_000, "STATUTORY_ENGINE", "LED-2026-12-E1034"),
            _item("ITEM_IIT", "个人所得税", "TAX", 100_000, "STATUTORY_ENGINE", "LED-2026-12-E1034"),
        ],
    )
    # PAY-03: E1035 已于 2026-11-28 离职但仍在 12 月发薪名单
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1035", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=1_600_000,
        employer_contrib_cents=510_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 2_000_000, "BASE_CONTRACT", "CTR-E1035"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 220_000, "STATUTORY_ENGINE", "LED-2026-12-E1035"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 160_000, "STATUTORY_ENGINE", "LED-2026-12-E1035"),
            _item("ITEM_IIT", "个人所得税", "TAX", 120_000, "STATUTORY_ENGINE", "LED-2026-12-E1035"),
        ],
    )
    # PAY-03: E1036 负实发（-1,800.00 元，因事假扣款与设备赔付手工扣款叠加）
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1036", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=0,
        employer_contrib_cents=380_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 1_400_000, "BASE_CONTRACT", "CTR-E1036"),
            _item("ITEM_LEAVE_DED", "无薪事假扣款", "DEDUCTION", 700_000, "ATTENDANCE", "ATT-2026-12-E1036"),
            _item("ITEM_MANUAL_DED", "设备损坏赔付扣款", "DEDUCTION", 610_000, "MANUAL_ADJUSTMENT", "ADJ-2026-12-003"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 150_000, "STATUTORY_ENGINE", "LED-2026-12-E1036"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 120_000, "STATUTORY_ENGINE", "LED-2026-12-E1036"),
        ],
    )
    # PAY-07: E1040 新成立 AI 实验室（2026-12 首次入职发薪，上期无记录）
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ", employee_id="E1040", department_id="DEPT_AI_LAB",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=3_200_000,
        employer_contrib_cents=860_000,
        items=[
            _item("ITEM_BASE", "基本工资", "EARNING", 4_000_000, "BASE_CONTRACT", "CTR-E1040"),
            _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 380_000, "STATUTORY_ENGINE", "LED-2026-12-E1040"),
            _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 270_000, "STATUTORY_ENGINE", "LED-2026-12-E1040"),
            _item("ITEM_IIT", "个人所得税", "TAX", 150_000, "STATUTORY_ENGINE", "LED-2026-12-E1040"),
        ],
    )

    # ===== RUN-2026-12-HQ-BONUS (无环比基线) =====
    _insert_result_with_items(
        conn, run_id="RUN-2026-12-HQ-BONUS", employee_id="E1028", department_id="DEPT_RD_1",
        pay_group_id="PG_HQ_REG", is_confidential=0, taxable_income_cents=6_000_000,
        employer_contrib_cents=0,
        items=[
            _item("ITEM_ANNUAL_BONUS", "年终奖", "EARNING", 6_000_000, "PERFORMANCE", "PERF-2026-E1028"),
            _item("ITEM_IIT", "个人所得税", "TAX", 600_000, "STATUTORY_ENGINE", "LED-BONUS-E1028"),
        ],
    )

    # ===== RUN-2026-11-EC & RUN-2026-12-EC =====
    for r_id, base_e1, base_e2 in (
        ("RUN-2026-11-EC", 2_200_000, 1_800_000),
        ("RUN-2026-12-EC", 2_200_000, 1_850_000),
    ):
        _insert_result_with_items(
            conn, run_id=r_id, employee_id="E2001", department_id="DEPT_EC_SALES",
            pay_group_id="PG_EC_REG", is_confidential=0, taxable_income_cents=base_e1 - 400_000,
            employer_contrib_cents=550_000,
            items=[
                _item("ITEM_BASE", "基本工资", "EARNING", base_e1, "BASE_CONTRACT", "CTR-E2001"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 240_000, "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 160_000, "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", 180_000, "STATUTORY_ENGINE", None),
            ],
        )
        _insert_result_with_items(
            conn, run_id=r_id, employee_id="E2002", department_id="DEPT_EC_SALES",
            pay_group_id="PG_EC_REG", is_confidential=0, taxable_income_cents=base_e2 - 350_000,
            employer_contrib_cents=460_000,
            items=[
                _item("ITEM_BASE", "基本工资", "EARNING", base_e2, "BASE_CONTRACT", "CTR-E2002"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 200_000, "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 150_000, "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", 130_000, "STATUTORY_ENGINE", None),
            ],
        )

    # ===== RUN-2026-11-EXEC & RUN-2026-12-EXEC (保密薪资组，仅 2 人) =====
    for r_id, ceo_base, cfo_base in (
        ("RUN-2026-11-EXEC", 8_000_000, 6_500_000),
        ("RUN-2026-12-EXEC", 8_000_000, 6_500_000),
    ):
        _insert_result_with_items(
            conn, run_id=r_id, employee_id="E9001", department_id="DEPT_EXEC",
            pay_group_id="PG_EXEC_CONF", is_confidential=1, taxable_income_cents=ceo_base - 900_000,
            employer_contrib_cents=1_200_000,
            items=[
                _item("ITEM_BASE", "基本工资", "EARNING", ceo_base, "BASE_CONTRACT", "CTR-E9001"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 450_000, "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 350_000, "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", 1_900_000, "STATUTORY_ENGINE", None),
            ],
        )
        _insert_result_with_items(
            conn, run_id=r_id, employee_id="E9002", department_id="DEPT_EXEC",
            pay_group_id="PG_EXEC_CONF", is_confidential=1, taxable_income_cents=cfo_base - 800_000,
            employer_contrib_cents=1_100_000,
            items=[
                _item("ITEM_BASE", "基本工资", "EARNING", cfo_base, "BASE_CONTRACT", "CTR-E9002"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 420_000, "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 320_000, "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", 1_450_000, "STATUTORY_ENGINE", None),
            ],
        )

    for run_id in (
        "RUN-2026-11-HQ",
        "RUN-2026-12-HQ",
        "RUN-2026-12-HQ-BONUS",
        "RUN-2026-11-EC",
        "RUN-2026-12-EC",
        "RUN-2026-11-EXEC",
        "RUN-2026-12-EXEC",
    ):
        _recompute_run_totals(conn, run_id)

    # ===== 上游人事异动事件 =====
    hr_events = [
        ("EVT-001", "E1035", "TERMINATION", "2026-11-28", json.dumps({"employment_status": "ACTIVE"}), json.dumps({"employment_status": "TERMINATED"}), "APP-TERM-035", "APPROVED", None),
        ("EVT-002", "E1040", "HIRE", "2026-12-01", None, json.dumps({"department_id": "DEPT_AI_LAB", "base_cents": 4000000}), "APP-HIRE-040", "APPROVED", "RUN-2026-12-HQ"),
        ("EVT-003", "E1028", "SALARY_CHANGE", "2026-07-01", json.dumps({"ss_base_cents": 2800000}), json.dumps({"ss_base_cents": 3400000}), "APP-SS-028", "APPROVED", "RUN-2026-12-HQ"),
    ]
    conn.executemany(
        """
        INSERT INTO hr_personnel_events (
            event_id, employee_id, event_type, effective_date, old_value_json,
            new_value_json, approval_id, approval_status, synced_to_payroll_run_id
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        hr_events,
    )

    # ===== 考勤周期汇总 =====
    attendance_rows = [
        ("ATT-2026-11-E1031", "E1031", "2026-11", 21.0, 21.0, 0.0, 0.0, 4.0, 6.0, 0.0, 0, "SYNCED"),
        ("ATT-2026-12-E1031", "E1031", "2026-12", 22.0, 22.0, 0.0, 0.0, 6.0, 24.0, 0.0, 0, "SYNCED"),
        ("ATT-2026-12-E1032", "E1032", "2026-12", 22.0, 22.0, 0.0, 0.0, 2.0, 14.0, 0.0, 0, "SYNCED"),
        ("ATT-2026-12-E1036", "E1036", "2026-12", 22.0, 11.0, 11.0, 0.0, 0.0, 0.0, 0.0, 2, "SYNCED"),
        ("ATT-2026-12-E1028", "E1028", "2026-12", 22.0, 22.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, "SYNCED"),
    ]
    conn.executemany(
        """
        INSERT INTO attendance_period_summaries (
            summary_id, employee_id, period, scheduled_work_days, actual_work_days,
            unpaid_leave_days, sick_leave_days, overtime_weekday_hours,
            overtime_weekend_hours, overtime_holiday_hours, late_count, sync_status
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        attendance_rows,
    )

    # ===== 手工调整台账（覆盖 PAY-01 与 PAY-04） =====
    manual_adjustments = [
        # 正常已批且有附件（驱动 E1031 项目专项奖）
        ("ADJ-2026-12-001", "RUN-2026-12-HQ", "E1031", "ITEM_PROJ_BONUS", "项目专项奖", 1_800_000, "核心项目一期按期上线奖励", "P9007", "P9001", "APPROVED", "DOC-BONUS-202612-01", "2026-12-03T15:00:00+08:00"),
        # 合规问题 1：SOD_VIOLATION（提交人==审批人）+ MISSING_SUPPORTING_DOC（>=10000 元无凭证）
        ("ADJ-2026-12-002", "RUN-2026-12-HQ", "E1032", "ITEM_PROJ_BONUS", "项目专项奖", 1_500_000, "平台迁移专项奖", "P9007", "P9007", "APPROVED", None, "2026-12-04T09:20:00+08:00"),
        # 合规问题 2：UNAPPROVED（PENDING 状态已入算薪）
        ("ADJ-2026-12-003", "RUN-2026-12-HQ", "E1036", "ITEM_MANUAL_DED", "设备损坏赔付扣款", -610_000, "测试机损坏待定责扣款", "P9007", None, "PENDING", "DOC-ASSET-099", "2026-12-04T16:40:00+08:00"),
    ]
    conn.executemany(
        """
        INSERT INTO manual_adjustments (
            adjustment_id, run_id, employee_id, item_code, item_name,
            amount_cents, reason, submitted_by, approved_by,
            approval_status, supporting_doc_ref, created_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        manual_adjustments,
    )

    # ===== 个税与社保台账（覆盖 PAY-02） =====
    tax_social_rows = [
        ("LED-2026-11-E1028", "E1028", "2026-11", 29_500_000, 3_600_000, 4_200_000, 0.20, 0.20, 0, "北京", 2_800_000, 2_800_000, 0),
        ("LED-2026-12-E1028", "E1028", "2026-12", 32_400_000, 3_600_000, 4_840_000, 0.20, 0.25, 1, "北京", 3_400_000, 2_800_000, 122_000),
        ("LED-2026-12-E1031", "E1031", "2026-12", 24_800_000, 2_400_000, 2_850_000, 0.20, 0.20, 0, "北京", 2_800_000, 2_800_000, 0),
        ("LED-2026-12-E1032", "E1032", "2026-12", 22_000_000, 2_400_000, 2_380_000, 0.10, 0.20, 1, "北京", 2_600_000, 2_600_000, 0),
    ]
    conn.executemany(
        """
        INSERT INTO tax_social_ledgers (
            ledger_id, employee_id, period, ytd_taxable_income_cents,
            ytd_special_deduction_cents, ytd_tax_paid_cents,
            prev_tax_bracket_rate, curr_tax_bracket_rate, bracket_jumped_flag,
            ss_city, ss_base_cents, prev_ss_base_cents, ss_retro_adjustment_cents
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        tax_social_rows,
    )

    # ===== 确定性规则引擎预生成异常预警（覆盖 PAY-03） =====
    alerts = [
        ("ALT-001", "RUN-2026-12-HQ", "EMPLOYEE", "E1036", "DEPT_RD_1", "NEGATIVE_NET_PAY", "HIGH", "-1800.00", "0.00", json.dumps({"employee_id": "E1036", "net_pay_yuan": -1800.0, "reason": "事假与手工赔付扣款超过应发"}, ensure_ascii=False), "OPEN"),
        ("ALT-002", "RUN-2026-12-HQ", "EMPLOYEE", "E1035", "DEPT_RD_1", "TERMINATED_STILL_PAID", "HIGH", "20000.00", "0.00", json.dumps({"employee_id": "E1035", "termination_date": "2026-11-28", "gross_pay_yuan": 20000.0}, ensure_ascii=False), "OPEN"),
        ("ALT-003", "RUN-2026-12-HQ", "EMPLOYEE", "E1033", "DEPT_RD_2", "BANK_CHANGE_BEFORE_PAY", "HIGH", "1", "0", json.dumps({"employee_id": "E1033", "bank_account_last4": "9123", "changed_at": "2026-12-03"}, ensure_ascii=False), "OPEN"),
        ("ALT-004", "RUN-2026-12-HQ", "RUN", "RUN-2026-12-HQ", None, "DUPLICATE_PAYEE_BANK", "HIGH", "2", "1", json.dumps({"bank_account_last4": "9123", "employee_count": 2, "employee_ids": ["E1033", "E1034"]}, ensure_ascii=False), "OPEN"),
        ("ALT-005", "RUN-2026-12-HQ", "EMPLOYEE", "E1036", "DEPT_RD_1", "UNAPPROVED_MANUAL_ADJ", "HIGH", "-6100.00", "APPROVED", json.dumps({"adjustment_id": "ADJ-2026-12-003", "approval_status": "PENDING"}, ensure_ascii=False), "OPEN"),
        ("ALT-006", "RUN-2026-12-HQ", "EMPLOYEE", "E1032", "DEPT_RD_2", "SOD_VIOLATION", "HIGH", "15000.00", "submitted_by != approved_by", json.dumps({"adjustment_id": "ADJ-2026-12-002", "submitted_by": "P9007", "approved_by": "P9007"}, ensure_ascii=False), "OPEN"),
        ("ALT-007", "RUN-2026-12-HQ", "DEPARTMENT", "DEPT_RD", "DEPT_RD", "GROSS_SPIKE_GT_20PCT", "MEDIUM", "33.90%", "20.00%", json.dumps({"department_id": "DEPT_RD", "reason": "项目专项奖与周末加班费增加"}, ensure_ascii=False), "OPEN"),
        ("ALT-008", "RUN-2026-12-HQ", "EMPLOYEE", "E1028", "DEPT_RD_1", "NET_PAY_DROP_GT_20PCT", "MEDIUM", "-3420.00", "-20.00%", json.dumps({"employee_id": "E1028", "diff_yuan": -3420.0}, ensure_ascii=False), "OPEN"),
    ]
    conn.executemany(
        """
        INSERT INTO payroll_variance_alerts (
            alert_id, run_id, scope_type, scope_id, department_id, rule_code,
            severity, metric_value, threshold_value, detail_json, status
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        alerts,
    )

    # ===== 预置审计日志（用于 PAY-04 与脱敏回归） =====
    audit_logs = [
        ("AUD-SEED-001", "2026-12-04T09:20:00+08:00", "P9007", "payroll_ops", "manual_adjustment_approve", "APPROVE", "manual_adjustment", "ADJ-2026-12-002", "SUCCESS", None, json.dumps({"run_id": "RUN-2026-12-HQ", "employee_id": "E1032", "submitted_by": "P9007", "approved_by": "P9007", "bank_account_number": "6222020200010000999", "bank_account_last4": "0999", "sod_warning": True}, ensure_ascii=False)),
        ("AUD-SEED-002", "2026-12-04T16:40:00+08:00", "P9007", "payroll_ops", "manual_adjustment_submit", "SUBMIT", "manual_adjustment", "ADJ-2026-12-003", "SUCCESS", None, json.dumps({"run_id": "RUN-2026-12-HQ", "employee_id": "E1036", "approval_status": "PENDING", "phone": "13800138000"}, ensure_ascii=False)),
        ("AUD-SEED-003", "2026-12-05T10:30:00+08:00", "P9007", "payroll_ops", "payroll_run_calculate", "CALCULATE", "payroll_run", "RUN-2026-12-HQ", "SUCCESS", None, json.dumps({"run_id": "RUN-2026-12-HQ", "included_pending_adj": ["ADJ-2026-12-003"]}, ensure_ascii=False)),
        ("AUD-SEED-004", "2026-12-05T11:15:00+08:00", "P9002", "payroll_audit", "pay_get_employee_variance_ranking", "QUERY", "payroll_run", "RUN-2026-12-EXEC", "DENIED", "CONFIDENTIAL_SCOPE_DENIED", json.dumps({"run_id": "RUN-2026-12-EXEC", "reason": "未授权访问保密薪资组"}, ensure_ascii=False)),
    ]
    conn.executemany(
        """
        INSERT INTO payroll_audit_logs (
            log_id, occurred_at, operator_id, profile, tool_name, action,
            entity_type, entity_id, outcome, error_code, detail_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        audit_logs,
    )
    seed_comp_analytics_extension(conn)


def seed_comp_analytics_extension(conn: sqlite3.Connection) -> None:
    """增量写入场景 3 所需的薪档带宽、历史周期算薪、部门预算与特批台账。"""
    bands = [
        ("BAND-RD-P5-T1", "RD", "P5", "T1", 1_000_000, 1_300_000, 1_600_000, "2026-01-01", None),
        ("BAND-RD-P6-T1", "RD", "P6", "T1", 1_500_000, 1_900_000, 2_300_000, "2026-01-01", None),
        ("BAND-RD-P7-T1", "RD", "P7", "T1", 2_000_000, 2_350_000, 2_700_000, "2026-01-01", None),
        ("BAND-RD-P8-T1", "RD", "P8", "T1", 2_500_000, 2_850_000, 3_200_000, "2026-01-01", None),
        ("BAND-AI-P8-T1", "AI", "P8", "T1", 3_000_000, 3_800_000, 4_500_000, "2026-01-01", None),
        ("BAND-SALES-P6-T1", "SALES", "P6", "T1", 1_400_000, 1_800_000, 2_200_000, "2026-01-01", None),
        ("BAND-SALES-P7-T1", "SALES", "P7", "T1", 1_900_000, 2_300_000, 2_700_000, "2026-01-01", None),
        ("BAND-FIN-P7-T1", "FIN", "P7", "T1", 1_800_000, 2_200_000, 2_600_000, "2026-01-01", None),
        ("BAND-FIN-P8-T1", "FIN", "P8", "T1", 2_400_000, 2_900_000, 3_400_000, "2026-01-01", None),
        ("BAND-HR-P6-T1", "HR", "P6", "T1", 1_300_000, 1_650_000, 2_000_000, "2026-01-01", None),
        ("BAND-HR-P7-T1", "HR", "P7", "T1", 1_700_000, 2_100_000, 2_500_000, "2026-01-01", None),
        ("BAND-HR-P8-T1", "HR", "P8", "T1", 2_200_000, 2_700_000, 3_200_000, "2026-01-01", None),
        ("BAND-EXEC-M4-T1", "EXEC", "M4", "T1", 5_500_000, 6_500_000, 7_500_000, "2026-01-01", None),
        ("BAND-EXEC-M5-T1", "EXEC", "M5", "T1", 6_500_000, 7_800_000, 9_000_000, "2026-01-01", None),
    ]
    conn.executemany(
        """
        INSERT OR IGNORE INTO compensation_bands (
            band_id, job_family, level, city_tier,
            min_monthly_base_cents, mid_monthly_base_cents, max_monthly_base_cents,
            effective_from, effective_to
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        bands,
    )

    extra_operators = [
        ("P9008", "顾远", "DEPT_FIN", "PG_HQ_REG", "首席财务官(分析)", "M4", "ACTIVE", "2020-02-01", None, "北京", ["CFO"], [], ["DEPT_ROOT"], "1008", _bank_hash("CARD-P9008"), "FIN", "T1", "BAND-FIN-P8-T1"),
        ("P9009", "周岚", "DEPT_HR", "PG_HQ_REG", "人力资源总监", "M4", "ACTIVE", "2020-03-01", None, "北京", ["HRD"], [], ["DEPT_ROOT"], "1009", _bank_hash("CARD-P9009"), "HR", "T1", "BAND-HR-P8-T1"),
    ]
    conn.executemany(
        """
        INSERT OR IGNORE INTO employees (
            employee_id, name, department_id, pay_group_id, job_title, level,
            employment_status, hire_date, termination_date, social_security_city,
            roles_json, managed_pay_group_ids_json, managed_department_ids_json,
            bank_account_last4, bank_account_hash, job_family, city_tier, band_id
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        [
            (
                e[0], e[1], e[2], e[3], e[4], e[5], e[6], e[7], e[8], e[9],
                json.dumps(e[10], ensure_ascii=False),
                json.dumps(e[11], ensure_ascii=False),
                json.dumps(e[12], ensure_ascii=False),
                e[13], e[14], e[15], e[16], e[17],
            )
            for e in extra_operators
        ],
    )

    emp_band_updates = [
        ("RD", "T1", "BAND-RD-P8-T1", "E1028"),
        ("RD", "T1", "BAND-RD-P7-T1", "E1031"),
        ("RD", "T1", "BAND-RD-P7-T1", "E1032"),
        ("RD", "T1", "BAND-RD-P6-T1", "E1033"),
        ("RD", "T1", "BAND-RD-P6-T1", "E1034"),
        ("RD", "T1", "BAND-RD-P6-T1", "E1035"),
        ("RD", "T1", "BAND-RD-P5-T1", "E1036"),
        ("AI", "T1", "BAND-AI-P8-T1", "E1040"),
        ("SALES", "T1", "BAND-SALES-P7-T1", "E2001"),
        ("SALES", "T1", "BAND-SALES-P6-T1", "E2002"),
        ("EXEC", "T1", "BAND-EXEC-M5-T1", "E9001"),
        ("EXEC", "T1", "BAND-EXEC-M4-T1", "E9002"),
        ("HR", "T1", "BAND-HR-P8-T1", "P9001"),
        ("HR", "T1", "BAND-HR-P6-T1", "P9002"),
        ("FIN", "T1", "BAND-FIN-P7-T1", "P9003"),
        ("FIN", "T1", "BAND-FIN-P8-T1", "P9004"),
        ("HR", "T1", "BAND-HR-P7-T1", "P9005"),
        ("RD", "T1", "BAND-RD-P6-T1", "P9006"),
        ("HR", "T1", "BAND-HR-P6-T1", "P9007"),
    ]
    conn.executemany(
        "UPDATE employees SET job_family = ?, city_tier = ?, band_id = ? WHERE employee_id = ?",
        emp_band_updates,
    )

    # 补充 2026-07 ~ 2026-10 历史已发薪批次，支撑 Q3/下半年趋势与超预算归因
    hist_runs = [
        ("RUN-2026-07-HQ", "PG_HQ_REG", "2026-07", "REGULAR", "PAID", None, 0, 0, 0, 0, 0, "P9007", "2026-07-05T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-08-HQ", "PG_HQ_REG", "2026-08", "REGULAR", "PAID", "RUN-2026-07-HQ", 0, 0, 0, 0, 0, "P9007", "2026-08-05T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-09-HQ", "PG_HQ_REG", "2026-09", "REGULAR", "PAID", "RUN-2026-08-HQ", 0, 0, 0, 0, 0, "P9007", "2026-09-05T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-10-HQ", "PG_HQ_REG", "2026-10", "REGULAR", "PAID", "RUN-2026-09-HQ", 0, 0, 0, 0, 0, "P9007", "2026-10-05T10:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-07-EC", "PG_EC_REG", "2026-07", "REGULAR", "PAID", None, 0, 0, 0, 0, 0, "P9002", "2026-07-05T11:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-08-EC", "PG_EC_REG", "2026-08", "REGULAR", "PAID", "RUN-2026-07-EC", 0, 0, 0, 0, 0, "P9002", "2026-08-05T11:00:00+08:00", "P9001", "P9003"),
        ("RUN-2026-09-EC", "PG_EC_REG", "2026-09", "REGULAR", "PAID", "RUN-2026-08-EC", 0, 0, 0, 0, 0, "P9002", "2026-09-05T11:00:00+08:00", "P9001", "P9003"),
    ]
    conn.executemany(
        """
        INSERT OR IGNORE INTO payroll_runs (
            run_id, pay_group_id, period, run_type, status, prev_run_id,
            headcount, total_gross_cents, total_net_cents, total_tax_cents,
            total_employer_cost_cents, calculated_by, calculated_at,
            reviewed_by, approved_by
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        hist_runs,
    )

    rd_profiles = [
        ("E1028", "DEPT_RD_1", 3_500_000, 850_000, 420_000),
        ("E1031", "DEPT_RD_1", 2_800_000, 700_000, 260_000),
        ("E1032", "DEPT_RD_2", 2_600_000, 680_000, 240_000),
        ("E1033", "DEPT_RD_2", 1_900_000, 500_000, 110_000),
        ("E1034", "DEPT_RD_2", 1_850_000, 480_000, 100_000),
        ("E1035", "DEPT_RD_1", 2_000_000, 510_000, 120_000),
        ("E1036", "DEPT_RD_1", 1_400_000, 380_000, 60_000),
    ]
    for period, r_id in (
        ("2026-07", "RUN-2026-07-HQ"),
        ("2026-08", "RUN-2026-08-HQ"),
        ("2026-09", "RUN-2026-09-HQ"),
        ("2026-10", "RUN-2026-10-HQ"),
    ):
        existing_cnt = conn.execute(
            "SELECT COUNT(*) FROM payroll_employee_results WHERE run_id = ?", (r_id,)
        ).fetchone()[0]
        if existing_cnt > 0:
            continue
        for eid, dept_id, base_c, er_c, tax_c in rd_profiles:
            items = [
                _item("ITEM_BASE", "基本工资", "EARNING", base_c, "BASE_CONTRACT", f"CTR-{eid}"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", int(base_c * 0.1), "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", int(base_c * 0.08), "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", tax_c, "STATUTORY_ENGINE", None),
            ]
            if period == "2026-07" and eid == "E1031":
                items.append(_item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 300_000, "ATTENDANCE", f"ATT-{period}-{eid}"))
            if period == "2026-08" and eid == "E1031":
                items.append(_item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 450_000, "ATTENDANCE", f"ATT-{period}-{eid}"))
            if period == "2026-08" and eid == "E1032":
                items.append(_item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 350_000, "ATTENDANCE", f"ATT-{period}-{eid}"))
            if period == "2026-09" and eid == "E1035":
                items.append(_item("ITEM_SEVERANCE", "离职补偿金", "EARNING", 4_500_000, "MANUAL_ADJUSTMENT", "EXC-2026-09-001"))
            if period == "2026-09" and eid == "E1031":
                items.append(_item("ITEM_OT_WEEKEND", "周末加班费", "EARNING", 400_000, "ATTENDANCE", f"ATT-{period}-{eid}"))
            _insert_result_with_items(
                conn,
                run_id=r_id,
                employee_id=eid,
                department_id=dept_id,
                pay_group_id="PG_HQ_REG",
                is_confidential=0,
                taxable_income_cents=max(base_c - 400_000, 0),
                employer_contrib_cents=er_c,
                items=items,
            )
        _recompute_run_totals(conn, r_id)

    for period, r_id in (
        ("2026-07", "RUN-2026-07-EC"),
        ("2026-08", "RUN-2026-08-EC"),
        ("2026-09", "RUN-2026-09-EC"),
    ):
        existing_cnt = conn.execute(
            "SELECT COUNT(*) FROM payroll_employee_results WHERE run_id = ?", (r_id,)
        ).fetchone()[0]
        if existing_cnt > 0:
            continue
        for eid, base_c, er_c, tax_c in (
            ("E2001", 2_200_000, 550_000, 180_000),
            ("E2002", 1_800_000, 460_000, 130_000),
        ):
            items = [
                _item("ITEM_BASE", "基本工资", "EARNING", base_c, "BASE_CONTRACT", f"CTR-{eid}"),
                _item("ITEM_SS_EMP", "个人社保", "BENEFIT", 200_000, "STATUTORY_ENGINE", None),
                _item("ITEM_HF_EMP", "个人公积金", "BENEFIT", 150_000, "STATUTORY_ENGINE", None),
                _item("ITEM_IIT", "个人所得税", "TAX", tax_c, "STATUTORY_ENGINE", None),
            ]
            _insert_result_with_items(
                conn,
                run_id=r_id,
                employee_id=eid,
                department_id="DEPT_EC_SALES",
                pay_group_id="PG_EC_REG",
                is_confidential=0,
                taxable_income_cents=base_c - 350_000,
                employer_contrib_cents=er_c,
                items=items,
            )
        _recompute_run_totals(conn, r_id)

    # 部门月度人力成本预算（刻意不给 DEPT_AI_LAB 配置预算，覆盖 COMP-07）
    budgets: list[tuple[Any, ...]] = []
    for p in ("2026-07", "2026-08", "2026-09", "2026-10", "2026-11", "2026-12"):
        budgets.extend(
            [
                (f"BUD-{p}-RD1", "DEPT_RD_1", 2026, p, 4, 9_700_000, 12_140_000, 200_000, 0, 0, "ACTIVE"),
                (f"BUD-{p}-RD2", "DEPT_RD_2", 2026, p, 3, 6_350_000, 8_010_000, 150_000, 0, 0, "ACTIVE"),
                (f"BUD-{p}-EC", "DEPT_EC_SALES", 2026, p, 2, 4_000_000, 5_010_000, 0, 0, 0, "ACTIVE"),
                (f"BUD-{p}-EXEC", "DEPT_EXEC", 2026, p, 2, 14_500_000, 16_800_000, 0, 0, 0, "ACTIVE"),
            ]
        )
    conn.executemany(
        """
        INSERT OR IGNORE INTO department_labor_budgets (
            budget_id, department_id, fiscal_year, period,
            budget_headcount, budget_gross_cents, budget_employer_cost_cents,
            budget_overtime_cents, budget_bonus_cents, budget_severance_cents, status
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        budgets,
    )

    # 薪酬特批与越级调整台账（覆盖 COMP-02 与 COMP-03）
    exceptions = [
        # 合法二级审批 BAND_OVERRIDE（对应 E1028，2026-12 基本工资 35000 > 上限 32000）
        ("EXC-2026-12-001", "E1028", "DEPT_RD_1", "2026-12", "BAND_OVERRIDE", 300_000, "核心架构师留任特批突破 P8 上限", "P9005", "P9009", "P9008", 2, "APPROVED", "2026-12-02T10:00:00+08:00", "RUN-2026-12-HQ", "DOC-EXC-202612-01"),
        # 合规违规 1：MISSING_L2_APPROVAL（金额 >= 10000 元，要求二级审批但缺失 level2_approver）
        ("EXC-2026-09-001", "E1035", "DEPT_RD_1", "2026-09", "SEVERANCE_PACKAGE", 4_500_000, "协商解除劳动合同补偿", "P9005", "P9009", None, 2, "APPROVED", "2026-09-03T14:30:00+08:00", "RUN-2026-09-HQ", "DOC-SEV-202609-01"),
        # 合规违规 2：SOD_VIOLATION + MISSING_SUPPORTING_DOC（申请人 == 一级审批人，无凭证）
        ("EXC-2026-12-002", "E1032", "DEPT_RD_2", "2026-12", "LARGE_MANUAL_ADJ", 1_500_000, "平台迁移专项奖励特批", "P9007", "P9007", "P9008", 2, "APPROVED", "2026-12-04T09:20:00+08:00", "RUN-2026-12-HQ", None),
        # 合规违规 3：UNAPPROVED_IN_PAYROLL（PENDING 状态已关联算薪批次）
        ("EXC-2026-11-001", "E1031", "DEPT_RD_1", "2026-11", "RETENTION_BONUS", 1_200_000, "年度关键人才保留奖金待批", "P9005", None, None, 2, "PENDING", None, "RUN-2026-11-HQ", "DOC-RET-202611-01"),
    ]
    conn.executemany(
        """
        INSERT OR IGNORE INTO comp_exception_approvals (
            exception_id, employee_id, department_id, period, exception_type,
            amount_cents, justification, requested_by, level1_approver,
            level2_approver, required_approval_level, approval_status,
            approved_at, related_run_id, supporting_doc_ref
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        exceptions,
    )

    conn.execute(
        """
        INSERT OR IGNORE INTO payroll_audit_logs (
            log_id, occurred_at, operator_id, profile, tool_name, action,
            entity_type, entity_id, outcome, error_code, detail_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (
            "AUD-SEED-005",
            "2026-12-06T10:15:00+08:00",
            "P9005",
            "comp_analytics",
            "comp_get_labor_cost_vs_budget",
            "QUERY",
            "department",
            "DEPT_EC_SALES",
            "DENIED",
            "DEPARTMENT_SCOPE_DENIED",
            json.dumps({"department_id": "DEPT_EC_SALES", "reason": "HRBP 越权查询非管辖部门"}, ensure_ascii=False),
        ),
    )

