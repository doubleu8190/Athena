"""Athena 确定性基线数据生成器。

生成完整的中型企业招聘系统仿真基线：
- 虚拟时钟锁定为 2026-11-24T09:00:00+08:00
- 7 个一级部门（含总办）与 18 个二级团队
- 42 名员工（涵盖高管、VP、主管、面试官、HR、薪酬、运营、校招、数据分析）
- 全职族 × 职级 × 城市等级薪资带宽表与 2026-Q4 编制预算（含冻结的产品中心）
- 14 个招聘需求（社招在招、待审批增编、草稿、冻结、满编、关闭、校招）
- 8 间会议室、4 家猎头供应商、200+ 面试官日历槽位
- 54 名候选人 / 62 条投递记录（覆盖 12 类端到端测试场景）
"""

from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timedelta

from mcp_servers.enterprise_recruitment.clock import CN_TZ, format_iso
from mcp_servers.enterprise_recruitment.db import (
    BASELINE_CLOCK_ISO,
    BASELINE_VERSION,
    COMPANY_NAME,
    sync_all_interview_interviewers,
)


def _j(obj: object) -> str:
    return json.dumps(obj, ensure_ascii=False)


def seed_baseline_database(conn: sqlite3.Connection) -> None:
    """向已建表的空 SQLite 库写入全部确定性基线数据。"""
    _seed_system_meta(conn)
    _seed_departments(conn)
    _seed_employees(conn)
    _seed_salary_bands(conn)
    _seed_headcount_budgets(conn)
    _seed_agencies(conn)
    _seed_meeting_rooms(conn)
    _seed_requisitions_and_req_approvals(conn)
    _seed_interviewer_slots(conn)
    _seed_candidates_and_scenarios(conn)
    sync_all_interview_interviewers(conn)


def _seed_system_meta(conn: sqlite3.Connection) -> None:
    rows = [
        ("virtual_clock_iso", BASELINE_CLOCK_ISO),
        ("baseline_version", BASELINE_VERSION),
        ("company_name", COMPANY_NAME),
        ("last_job_run_iso", BASELINE_CLOCK_ISO),
    ]
    conn.executemany("INSERT INTO system_meta (key, value) VALUES (?, ?)", rows)


def _seed_departments(conn: sqlite3.Connection) -> None:
    departments = [
        # 一级部门
        ("DEPT_EXEC", "集团总办", None, "QL0001", "CC-000"),
        ("DEPT_RD", "研发中心", None, "QL0101", "CC-100"),
        ("DEPT_HW", "硬件与制造", None, "QL0201", "CC-200"),
        ("DEPT_PM", "产品中心", None, "QL0301", "CC-300"),
        ("DEPT_SALES", "市场与销售", None, "QL0401", "CC-400"),
        ("DEPT_FIN", "财务与法务", None, "QL0501", "CC-500"),
        ("DEPT_HR", "人力资源部", None, "QL0601", "CC-600"),
        # 二级团队
        ("DEPT_RD_PLAT", "基础平台组", "DEPT_RD", "QL0102", "CC-101"),
        ("DEPT_RD_AI", "AI 算法组", "DEPT_RD", "QL0103", "CC-102"),
        ("DEPT_RD_EMB", "嵌入式固件组", "DEPT_RD", "QL0104", "CC-103"),
        ("DEPT_RD_QA", "测试效能组", "DEPT_RD", "QL0105", "CC-104"),
        ("DEPT_HW_SYS", "整机硬件组", "DEPT_HW", "QL0202", "CC-201"),
        ("DEPT_HW_SCM", "供应链质量组", "DEPT_HW", "QL0203", "CC-202"),
        ("DEPT_PM_CORE", "核心产品组", "DEPT_PM", "QL0302", "CC-301"),
        ("DEPT_PM_UX", "用户体验组", "DEPT_PM", "QL0303", "CC-302"),
        ("DEPT_SALES_EAST", "华东大客户组", "DEPT_SALES", "QL0402", "CC-401"),
        ("DEPT_SALES_SOUTH", "华南渠道组", "DEPT_SALES", "QL0403", "CC-402"),
        ("DEPT_SALES_MKT", "品牌市场组", "DEPT_SALES", "QL0404", "CC-403"),
        ("DEPT_FIN_FPNA", "财务分析组", "DEPT_FIN", "QL0501", "CC-501"),
        ("DEPT_FIN_LEGAL", "合规法务组", "DEPT_FIN", "QL0502", "CC-502"),
        ("DEPT_HR_TA", "社招 TA 组", "DEPT_HR", "QL0603", "CC-601"),
        ("DEPT_HR_CAMPUS", "校招组", "DEPT_HR", "QL0607", "CC-602"),
        ("DEPT_HR_COMP", "薪酬绩效组", "DEPT_HR", "QL0602", "CC-603"),
        ("DEPT_HR_OPS", "招聘运营组", "DEPT_HR", "QL0606", "CC-604"),
    ]
    conn.executemany(
        "INSERT INTO departments (department_id, department_name, parent_department_id, dept_head_id, cost_center) "
        "VALUES (?, ?, ?, ?, ?)",
        departments,
    )


def _seed_employees(conn: sqlite3.Connection) -> None:
    # 共 42 名员工：EXEC(2) + RD(12) + HW(6) + PM(5) + SALES(6) + FIN(3) + HR(8) = 42
    employees = [
        # 集团总办 (2)
        ("QL0001", "周启明", "zhouqm@athena.com", "DEPT_EXEC", "首席执行官", "M3", ["EXECUTIVE", "APPROVER"], ["DEPT_EXEC"], "上海", "ACTIVE", []),
        ("QL0002", "沈清越", "shenqy@athena.com", "DEPT_EXEC", "首席财务官", "M3", ["EXECUTIVE", "APPROVER", "CFO", "ANALYST"], ["DEPT_EXEC", "DEPT_FIN"], "上海", "ACTIVE", []),
        # 研发中心 (12)
        ("QL0101", "陆景深", "lujs@athena.com", "DEPT_RD", "研发副总裁", "M3", ["HIRING_MANAGER", "INTERVIEWER", "APPROVER", "DEPT_VP"], ["DEPT_RD"], "上海", "ACTIVE", ["华宇智联"]),
        ("QL0102", "陈思远", "chensy@athena.com", "DEPT_RD_PLAT", "基础平台主管", "M2", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_RD_PLAT"], "上海", "ACTIVE", ["云帆科技"]),
        ("QL0103", "林致和", "linzh@athena.com", "DEPT_RD_AI", "AI 算法主管", "M2", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_RD_AI"], "上海", "ACTIVE", ["深瞳智能"]),
        ("QL0104", "周墨", "zhoumo@athena.com", "DEPT_RD_EMB", "嵌入式固件主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_RD_EMB"], "深圳", "ACTIVE", ["大疆创新"]),
        ("QL0105", "孙明远", "sunmy@athena.com", "DEPT_RD_QA", "测试效能主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_RD_QA"], "上海", "ACTIVE", []),
        ("QL0106", "赵一鸣", "zhaoym@athena.com", "DEPT_RD_PLAT", "资深后端架构师", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", ["星河云计算"]),
        ("QL0107", "钱思琪", "qiansq@athena.com", "DEPT_RD_PLAT", "资深分布式工程师", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        ("QL0108", "吴俊杰", "wujj@athena.com", "DEPT_RD_AI", "高级算法专家", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        ("QL0109", "徐子涵", "xuzh@athena.com", "DEPT_RD_AI", "大模型推理工程师", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "北京", "ACTIVE", []),
        ("QL0110", "马天宇", "maty@athena.com", "DEPT_RD_EMB", "资深嵌入式工程师", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "深圳", "ACTIVE", []),
        ("QL0111", "高铭轩", "gaomx@athena.com", "DEPT_RD_PLAT", "前端技术专家", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        ("QL0112", "韩雪松", "hanxs@athena.com", "DEPT_RD_QA", "高级测试开发", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "北京", "RESIGNED", []),
        # 硬件与制造 (6)
        ("QL0201", "郑明哲", "zhengmz@athena.com", "DEPT_HW", "硬件副总裁", "M3", ["HIRING_MANAGER", "INTERVIEWER", "APPROVER", "DEPT_VP"], ["DEPT_HW"], "深圳", "ACTIVE", []),
        ("QL0202", "许嘉宁", "xujn@athena.com", "DEPT_HW_SYS", "整机硬件主管", "M2", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_HW_SYS"], "成都", "ACTIVE", []),
        ("QL0203", "曹振华", "caozh@athena.com", "DEPT_HW_SCM", "供应链质量主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_HW_SCM"], "深圳", "ACTIVE", []),
        ("QL0204", "冯宇航", "fengyh@athena.com", "DEPT_HW_SYS", "资深硬件电路专家", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "成都", "ACTIVE", []),
        ("QL0205", "邓博闻", "dengbw@athena.com", "DEPT_HW_SYS", "结构热设计专家", "P7", ["INTERVIEWER", "EMPLOYEE"], [], "深圳", "ACTIVE", []),
        ("QL0206", "彭佳伟", "pengjw@athena.com", "DEPT_HW_SCM", "资深质量工程师", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "深圳", "ACTIVE", []),
        # 产品中心 (5)
        ("QL0301", "宋知微", "songzw@athena.com", "DEPT_PM", "产品副总裁", "M3", ["HIRING_MANAGER", "INTERVIEWER", "APPROVER", "DEPT_VP"], ["DEPT_PM"], "上海", "ACTIVE", []),
        ("QL0302", "唐语嫣", "tangyy@athena.com", "DEPT_PM_CORE", "核心产品主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_PM_CORE"], "上海", "ACTIVE", []),
        ("QL0303", "袁静怡", "yuanjy@athena.com", "DEPT_PM_UX", "用户体验主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_PM_UX"], "上海", "ACTIVE", []),
        ("QL0304", "方泽宇", "fangzy@athena.com", "DEPT_PM_CORE", "高级产品经理", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        ("QL0305", "石嘉豪", "shijh@athena.com", "DEPT_PM_UX", "资深交互设计师", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "北京", "ACTIVE", []),
        # 市场与销售 (6)
        ("QL0401", "梁振宇", "liangzy@athena.com", "DEPT_SALES", "销售副总裁", "M3", ["HIRING_MANAGER", "INTERVIEWER", "APPROVER", "DEPT_VP"], ["DEPT_SALES"], "上海", "ACTIVE", []),
        ("QL0402", "程浩", "chenghao@athena.com", "DEPT_SALES_EAST", "华东大客户主管", "M2", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_SALES_EAST"], "上海", "ACTIVE", []),
        ("QL0403", "傅立群", "fulq@athena.com", "DEPT_SALES_SOUTH", "华南渠道主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_SALES_SOUTH"], "深圳", "ACTIVE", []),
        ("QL0404", "蒋文静", "jiangwj@athena.com", "DEPT_SALES_MKT", "品牌市场主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_SALES_MKT"], "北京", "ACTIVE", []),
        ("QL0405", "潘俊熙", "panjx@athena.com", "DEPT_SALES_EAST", "资深大客户经理", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        ("QL0406", "魏思源", "weisy@athena.com", "DEPT_SALES_SOUTH", "渠道业务专家", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "深圳", "ACTIVE", []),
        # 财务与法务 (3)
        ("QL0501", "顾兰心", "gulx@athena.com", "DEPT_FIN", "财务与法务总监", "M2", ["HIRING_MANAGER", "INTERVIEWER", "APPROVER", "DEPT_VP"], ["DEPT_FIN"], "上海", "ACTIVE", []),
        ("QL0502", "杜明朗", "duml@athena.com", "DEPT_FIN_LEGAL", "合规法务主管", "M1", ["HIRING_MANAGER", "INTERVIEWER"], ["DEPT_FIN_LEGAL"], "上海", "ACTIVE", []),
        ("QL0503", "吕清扬", "lvqy@athena.com", "DEPT_FIN_FPNA", "高级财务分析师", "P6", ["INTERVIEWER", "EMPLOYEE"], [], "上海", "ACTIVE", []),
        # 人力资源部 (8)
        ("QL0601", "苏曼青", "sumq@athena.com", "DEPT_HR", "人力资源总监", "M3", ["HRD", "APPROVER", "HR_LEAD", "ANALYST"], ["DEPT_HR"], "上海", "ACTIVE", []),
        ("QL0602", "许诺", "xunuo@athena.com", "DEPT_HR_COMP", "薪酬绩效负责人", "M2", ["COMP_LEAD", "APPROVER"], ["DEPT_HR_COMP"], "上海", "ACTIVE", []),
        ("QL0603", "顾安琪", "guaq@athena.com", "DEPT_HR_TA", "招聘负责人", "M2", ["HR_LEAD", "HR_RECRUITER", "INTERVIEWER", "VENDOR_OPS", "CAMPUS_OPS", "ANALYST"], ["DEPT_HR_TA"], "上海", "ACTIVE", []),
        ("QL0604", "姜楠", "jiangnan@athena.com", "DEPT_HR_TA", "高级招聘专员", "P6", ["HR_RECRUITER", "INTERVIEWER"], [], "上海", "ACTIVE", []),
        ("QL0605", "陆遥", "luyao@athena.com", "DEPT_HR_TA", "招聘专员", "P5", ["HR_RECRUITER", "INTERVIEWER"], [], "深圳", "ACTIVE", []),
        ("QL0606", "何思齐", "hesq@athena.com", "DEPT_HR_OPS", "招聘运营与供应商管理员", "P6", ["VENDOR_OPS", "HR_RECRUITER"], [], "上海", "ACTIVE", []),
        ("QL0607", "温晴", "wenqing@athena.com", "DEPT_HR_CAMPUS", "校招运营专员", "P6", ["CAMPUS_OPS", "HR_RECRUITER"], [], "上海", "ACTIVE", []),
        ("QL0608", "谢知行", "xiezx@athena.com", "DEPT_HR_OPS", "招聘数据分析师", "P6", ["ANALYST"], [], "上海", "ACTIVE", []),
    ]
    conn.executemany(
        "INSERT INTO employees "
        "(employee_id, name, email, department_id, job_title, level, roles_json, "
        "managed_department_ids_json, city, employment_status, prior_companies_json) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (e[0], e[1], e[2], e[3], e[4], e[5], _j(e[6]), _j(e[7]), e[8], e[9], _j(e[10]))
            for e in employees
        ],
    )


def _seed_salary_bands(conn: sqlite3.Connection) -> None:
    # (job_family, level, tier1_min, tier1_mid, tier1_max, default_months, max_sign_on_without_cfo)
    base_specs = [
        # TECH
        ("TECH", "P5", 16000, 19000, 22000, 15, 20000),
        ("TECH", "P6", 25000, 32000, 40000, 15, 30000),
        ("TECH", "P7", 38000, 48000, 58000, 16, 40000),
        ("TECH", "P8", 55000, 68000, 82000, 16, 50000),
        ("TECH", "P9", 75000, 92000, 110000, 16, 80000),
        ("TECH", "M1", 40000, 50000, 60000, 16, 40000),
        ("TECH", "M2", 58000, 72000, 86000, 16, 50000),
        ("TECH", "M3", 80000, 98000, 120000, 16, 80000),
        # HARDWARE
        ("HARDWARE", "P5", 15000, 18000, 21000, 15, 20000),
        ("HARDWARE", "P6", 24000, 30000, 37000, 15, 30000),
        ("HARDWARE", "P7", 35000, 44000, 54000, 15, 40000),
        ("HARDWARE", "P8", 50000, 62000, 75000, 16, 50000),
        ("HARDWARE", "M1", 38000, 47000, 56000, 15, 40000),
        ("HARDWARE", "M2", 52000, 65000, 78000, 16, 50000),
        # PRODUCT
        ("PRODUCT", "P5", 15000, 18000, 21000, 15, 15000),
        ("PRODUCT", "P6", 23000, 29000, 36000, 15, 25000),
        ("PRODUCT", "P7", 34000, 43000, 52000, 15, 35000),
        ("PRODUCT", "P8", 48000, 60000, 72000, 16, 50000),
        ("PRODUCT", "M1", 36000, 45000, 54000, 15, 35000),
        ("PRODUCT", "M2", 50000, 62000, 75000, 16, 50000),
        # SALES
        ("SALES", "P5", 12000, 15000, 18000, 14, 10000),
        ("SALES", "P6", 20000, 26000, 32000, 14, 20000),
        ("SALES", "P7", 30000, 38000, 46000, 15, 30000),
        ("SALES", "P8", 45000, 56000, 68000, 15, 40000),
        ("SALES", "M1", 32000, 40000, 48000, 15, 30000),
        ("SALES", "M2", 46000, 58000, 70000, 15, 40000),
        # GNA
        ("GNA", "P5", 12000, 14500, 17000, 14, 10000),
        ("GNA", "P6", 19000, 24000, 30000, 14, 20000),
        ("GNA", "P7", 28000, 35000, 43000, 15, 30000),
        ("GNA", "P8", 42000, 52000, 64000, 15, 40000),
        ("GNA", "M1", 30000, 38000, 46000, 15, 30000),
        ("GNA", "M2", 44000, 55000, 66000, 15, 40000),
    ]
    rows = []
    for fam, lvl, mn, md, mx, months, signon in base_specs:
        rows.append((f"BAND-{fam}-{lvl}-T1", fam, lvl, "TIER1_SH_BJ_SZ", float(mn), float(md), float(mx), months, float(signon)))
        rows.append(
            (
                f"BAND-{fam}-{lvl}-T2",
                fam,
                lvl,
                "TIER2_CD",
                round(mn * 0.85, 0),
                round(md * 0.85, 0),
                round(mx * 0.85, 0),
                months,
                round(signon * 0.85, 0),
            )
        )
    conn.executemany(
        "INSERT INTO salary_bands "
        "(band_id, job_family, level, city_tier, monthly_min_cny, monthly_mid_cny, monthly_max_cny, "
        "default_months, max_sign_on_without_cfo_cny) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        rows,
    )


def _seed_headcount_budgets(conn: sqlite3.Connection) -> None:
    budgets = [
        # 二级团队 2026-Q4 预算
        ("BUD-2026Q4-RD-PLAT", "DEPT_RD_PLAT", "2026-Q4", 20, 15, 0, 0),
        ("BUD-2026Q4-RD-AI", "DEPT_RD_AI", "2026-Q4", 2, 2, 0, 0),  # 已满编，新开需走增编审批
        ("BUD-2026Q4-RD-EMB", "DEPT_RD_EMB", "2026-Q4", 5, 2, 0, 0),
        ("BUD-2026Q4-RD-QA", "DEPT_RD_QA", "2026-Q4", 3, 1, 0, 0),
        ("BUD-2026Q4-HW-SYS", "DEPT_HW_SYS", "2026-Q4", 10, 7, 0, 0),
        ("BUD-2026Q4-HW-SCM", "DEPT_HW_SCM", "2026-Q4", 4, 1, 0, 0),
        ("BUD-2026Q4-PM-CORE", "DEPT_PM_CORE", "2026-Q4", 4, 2, 0, 1),  # 已冻结
        ("BUD-2026Q4-PM-UX", "DEPT_PM_UX", "2026-Q4", 3, 0, 0, 1),  # 已冻结
        ("BUD-2026Q4-SALES-EAST", "DEPT_SALES_EAST", "2026-Q4", 6, 2, 0, 0),
        ("BUD-2026Q4-SALES-SOUTH", "DEPT_SALES_SOUTH", "2026-Q4", 4, 1, 0, 0),
        ("BUD-2026Q4-SALES-MKT", "DEPT_SALES_MKT", "2026-Q4", 3, 1, 0, 0),
        ("BUD-2026Q4-FIN-FPNA", "DEPT_FIN_FPNA", "2026-Q4", 3, 1, 1, 0),
        ("BUD-2026Q4-FIN-LEGAL", "DEPT_FIN_LEGAL", "2026-Q4", 2, 1, 0, 0),
        ("BUD-2026Q4-HR-TA", "DEPT_HR_TA", "2026-Q4", 4, 1, 0, 0),
        # 一级部门汇总预算行
        ("BUD-2026Q4-PM", "DEPT_PM", "2026-Q4", 7, 2, 0, 1),
    ]
    conn.executemany(
        "INSERT INTO headcount_budgets "
        "(budget_id, department_id, fiscal_quarter, approved_hc, allocated_hc, filled_hc, is_frozen) "
        "VALUES (?, ?, ?, ?, ?, ?, ?)",
        budgets,
    )


def _seed_agencies(conn: sqlite3.Connection) -> None:
    agencies = [
        ("AGY-001", "科锐智聘", 20.0, 90, 180, "ACTIVE"),
        ("AGY-002", "瀚德精英猎头", 22.0, 90, 180, "ACTIVE"),
        ("AGY-003", "伯乐高管寻访", 25.0, 90, 180, "ACTIVE"),
        ("AGY-004", "迅达人才顾问", 18.0, 90, 180, "SUSPENDED"),
    ]
    conn.executemany(
        "INSERT INTO agencies (agency_id, agency_name, fee_rate_pct, guarantee_days, ownership_window_days, status) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        agencies,
    )


def _seed_meeting_rooms(conn: sqlite3.Connection) -> None:
    rooms = [
        ("RM-SH-01", "上海总部-启明面试室", "上海", 6, 1),
        ("RM-SH-02", "上海总部-致远面试室", "上海", 6, 1),
        ("RM-SH-03", "上海总部-星云视频室", "上海", 4, 1),
        ("RM-SH-04", "上海总部-Athena群面大厅", "上海", 20, 1),
        ("RM-BJ-01", "北京分部-燕京面试室", "北京", 6, 1),
        ("RM-BJ-02", "北京分部-望京视频室", "北京", 4, 1),
        ("RM-SZ-01", "深圳分部-南山面试室", "深圳", 8, 1),
        ("RM-CD-01", "成都分部-天府面试室", "成都", 6, 1),
    ]
    conn.executemany(
        "INSERT INTO meeting_rooms (room_id, room_name, city, capacity, has_video_conf) "
        "VALUES (?, ?, ?, ?, ?)",
        rooms,
    )


def _seed_requisitions_and_req_approvals(conn: sqlite3.Connection) -> None:
    reqs = [
        # 社招在招 (7)
        ("REQ-2026-001", "DEPT_RD_PLAT", "高级 Java 后端工程师", "TECH", "P6", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 3, 0, 0, "OPEN", "P1_HIGH", "QL0102", "QL0604", 1, 75.0, ["TECH_1", "TECH_2", "HM_FINAL", "HR_FINAL"], ["QL0102", "QL0106", "QL0107", "QL0604"], ["DIRECT", "JOB_BOARD", "REFERRAL", "TALENT_POOL"], "2026-10-10T09:00:00+08:00", None),
        ("REQ-2026-002", "DEPT_RD_AI", "AI 大模型架构师", "TECH", "P7", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 2, 0, 0, "OPEN", "P0_URGENT", "QL0103", "QL0604", 0, None, ["TECH_1", "HM_FINAL", "HR_FINAL"], ["QL0103", "QL0108", "QL0109", "QL0604"], ["DIRECT", "REFERRAL", "AGENCY"], "2026-10-05T09:00:00+08:00", None),
        ("REQ-2026-003", "DEPT_RD_EMB", "嵌入式开发工程师", "TECH", "P6", "SOCIAL", "PLANNED", None, "深圳", "TIER1_SH_BJ_SZ", 2, 0, 0, "OPEN", "P1_HIGH", "QL0104", "QL0605", 1, 70.0, ["TECH_1", "HM_FINAL", "HR_FINAL"], ["QL0104", "QL0110", "QL0605"], ["DIRECT", "JOB_BOARD", "REFERRAL"], "2026-10-15T09:00:00+08:00", None),
        ("REQ-2026-004", "DEPT_HW_SYS", "硬件电路专家", "HARDWARE", "P7", "SOCIAL", "PLANNED", None, "成都", "TIER2_CD", 1, 0, 0, "OPEN", "P1_HIGH", "QL0202", "QL0605", 0, None, ["TECH_1", "HM_FINAL", "HR_FINAL"], ["QL0202", "QL0204", "QL0205", "QL0605"], ["DIRECT", "REFERRAL", "AGENCY"], "2026-10-18T09:00:00+08:00", None),
        ("REQ-2026-005", "DEPT_SALES_EAST", "华东大客户销售经理", "SALES", "P6", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 2, 0, 0, "OPEN", "P0_URGENT", "QL0402", "QL0604", 0, None, ["HM_FINAL", "HR_FINAL"], ["QL0402", "QL0405", "QL0604"], ["DIRECT", "JOB_BOARD", "REFERRAL", "AGENCY"], "2026-10-01T09:00:00+08:00", None),
        ("REQ-2026-006", "DEPT_RD_PLAT", "资深前端工程师", "TECH", "P6", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 2, 1, 0, "OPEN", "P1_HIGH", "QL0102", "QL0604", 0, None, ["TECH_1", "HM_FINAL", "HR_FINAL"], ["QL0102", "QL0111", "QL0604"], ["DIRECT", "JOB_BOARD", "REFERRAL"], "2026-10-20T09:00:00+08:00", None),
        ("REQ-2026-007", "DEPT_FIN_LEGAL", "法务合规专家", "GNA", "P6", "SOCIAL", "BACKFILL", "QL0112", "上海", "TIER1_SH_BJ_SZ", 1, 0, 0, "OPEN", "P2_NORMAL", "QL0502", "QL0603", 0, None, ["HM_FINAL", "HR_FINAL"], ["QL0502", "QL0501", "QL0603"], ["DIRECT", "REFERRAL"], "2026-10-25T09:00:00+08:00", None),
        # 高级岗待审批 & 草稿 (2)
        ("REQ-2026-008", "DEPT_RD_AI", "首席机器人算法科学家", "TECH", "P8", "EXECUTIVE", "INCREMENTAL", None, "上海", "TIER1_SH_BJ_SZ", 1, 0, 0, "PENDING_APPROVAL", "P0_URGENT", "QL0103", "QL0603", 0, None, ["TECH_1", "EXEC_PANEL", "HR_FINAL"], ["QL0101", "QL0103", "QL0601"], ["AGENCY", "REFERRAL"], None, None),
        ("REQ-2026-009", "DEPT_RD_QA", "测试架构师", "TECH", "P7", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 1, 0, 0, "DRAFT", "P2_NORMAL", "QL0105", "QL0604", 0, None, ["TECH_1", "HM_FINAL", "HR_FINAL"], ["QL0105", "QL0106", "QL0604"], ["DIRECT", "REFERRAL"], None, None),
        # 冻结、已满编、已关闭 (3)
        ("REQ-2026-010", "DEPT_PM_CORE", "高级产品经理", "PRODUCT", "P6", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 2, 0, 0, "FROZEN", "P2_NORMAL", "QL0302", "QL0604", 0, None, ["HM_FINAL", "HR_FINAL"], ["QL0302", "QL0304", "QL0604"], ["DIRECT", "JOB_BOARD"], "2026-09-15T09:00:00+08:00", None),
        ("REQ-2026-011", "DEPT_FIN_FPNA", "数据分析师", "GNA", "P6", "SOCIAL", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 1, 0, 1, "FILLED", "P2_NORMAL", "QL0501", "QL0603", 0, None, ["HM_FINAL", "HR_FINAL"], ["QL0501", "QL0503", "QL0603"], ["DIRECT", "REFERRAL"], "2026-08-01T09:00:00+08:00", "2026-09-15T18:00:00+08:00"),
        ("REQ-2026-012", "DEPT_SALES_MKT", "品牌公关经理", "SALES", "P6", "SOCIAL", "PLANNED", None, "北京", "TIER1_SH_BJ_SZ", 1, 0, 0, "CLOSED", "P2_NORMAL", "QL0404", "QL0604", 0, None, ["HM_FINAL", "HR_FINAL"], ["QL0404", "QL0401", "QL0604"], ["DIRECT", "JOB_BOARD"], "2026-09-01T09:00:00+08:00", "2026-11-01T18:00:00+08:00"),
        # 校招专项 (2)
        ("REQ-2026-013", "DEPT_RD_PLAT", "2027 届软件研发管培生", "TECH", "P5", "CAMPUS", "PLANNED", None, "上海", "TIER1_SH_BJ_SZ", 10, 0, 0, "OPEN", "P1_HIGH", "QL0102", "QL0607", 0, None, ["CAMPUS_GROUP", "HM_FINAL"], ["QL0102", "QL0106", "QL0107", "QL0607"], ["CAMPUS"], "2026-10-01T09:00:00+08:00", None),
        ("REQ-2026-014", "DEPT_HW_SYS", "2027 届硬件研发管培生", "HARDWARE", "P5", "CAMPUS", "PLANNED", None, "深圳", "TIER1_SH_BJ_SZ", 6, 0, 0, "OPEN", "P1_HIGH", "QL0202", "QL0607", 0, None, ["CAMPUS_GROUP", "HM_FINAL"], ["QL0202", "QL0205", "QL0607"], ["CAMPUS"], "2026-10-01T09:00:00+08:00", None),
    ]
    conn.executemany(
        "INSERT INTO requisitions "
        "(req_id, department_id, job_title, job_family, level, recruitment_type, hc_type, "
        "backfill_employee_id, city, city_tier, hc_total, hc_reserved, hc_filled, status, priority, "
        "hiring_manager_id, recruiter_id, assessment_required, assessment_pass_score, "
        "required_interview_rounds_json, interviewer_pool_json, channels_json, opened_at, closed_at, "
        "created_at, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (
                r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7], r[8], r[9],
                r[10], r[11], r[12], r[13], r[14], r[15], r[16], r[17], r[18],
                _j(r[19]), _j(r[20]), _j(r[21]), r[22], r[23],
                "2026-10-01T09:00:00+08:00", "2026-11-20T18:00:00+08:00",
            )
            for r in reqs
        ],
    )

    # REQ-2026-008 待审批增编单（VP -> HRD -> CFO）
    conn.execute(
        "INSERT INTO approval_workflows "
        "(approval_id, biz_type, biz_id, requester_id, status, current_step_no, total_steps, payload_json, created_at, completed_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (
            "APR-2026-0001",
            "REQ_INCREMENTAL",
            "REQ-2026-008",
            "QL0103",
            "PENDING",
            1,
            3,
            _j({"req_id": "REQ-2026-008", "department_id": "DEPT_RD_AI", "job_title": "首席机器人算法科学家", "level": "P8", "hc_total": 1}),
            "2026-11-20T10:00:00+08:00",
            None,
        ),
    )
    conn.executemany(
        "INSERT INTO approval_nodes (node_id, approval_id, step_no, approver_role, assignee_id, decision, comment, decided_at, decided_by) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("NOD-2026-0001", "APR-2026-0001", 1, "DEPT_VP", "QL0101", "PENDING", None, None, None),
            ("NOD-2026-0002", "APR-2026-0001", 2, "HRD", "QL0601", "PENDING", None, None, None),
            ("NOD-2026-0003", "APR-2026-0001", 3, "CFO", "QL0002", "PENDING", None, None, None),
        ],
    )


def _seed_interviewer_slots(conn: sqlite3.Connection) -> None:
    """从 2026-11-24 起 10 个工作日，为活跃面试官生成 200+ 个 1 小时时间槽，约 20% 预置为 BLOCKED。"""
    interviewers = [
        "QL0101", "QL0102", "QL0103", "QL0104", "QL0105", "QL0106", "QL0107", "QL0108",
        "QL0109", "QL0110", "QL0111", "QL0202", "QL0204", "QL0205", "QL0402", "QL0405",
        "QL0501", "QL0502", "QL0603", "QL0604", "QL0605", "QL0607",
    ]
    start_day = datetime(2026, 11, 24, 10, 0, tzinfo=CN_TZ)
    workdays: list[datetime] = []
    cur = start_day
    while len(workdays) < 10:
        if cur.weekday() < 5:
            workdays.append(cur)
        cur += timedelta(days=1)

    rows = []
    seq = 1
    for iv_idx, emp_id in enumerate(interviewers):
        for day_idx, day_dt in enumerate(workdays):
            for hour in (10, 14):
                s_dt = day_dt.replace(hour=hour, minute=0)
                e_dt = s_dt + timedelta(hours=1)
                # 确定性标记约 20% 为 BLOCKED（但保留 2026-11-24/25 常用槽位可用以便测试）
                is_blocked = (iv_idx + day_idx + hour) % 5 == 0 and day_idx >= 2
                status = "BLOCKED" if is_blocked else "AVAILABLE"
                rows.append((f"SLT-2026-{seq:04d}", emp_id, format_iso(s_dt), format_iso(e_dt), status, None))
                seq += 1
    conn.executemany(
        "INSERT INTO interviewer_slots (slot_id, interviewer_id, start_at, end_at, status, booked_interview_id) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        rows,
    )


def _seed_candidates_and_scenarios(conn: sqlite3.Connection) -> None:
    """生成 54 名候选人与 62 条投递记录，精准覆盖 12 类端到端测试场景。"""
    # 54 名候选人基础档案
    names = [
        # 1-6: 正向全链路种子
        "林明轩", "苏婉清", "陈泽宇", "周雨桐", "吴承志", "郑欣怡",
        # 7-11: 笔试测评样本
        "赵博文", "孙嘉琪", "马子墨", "朱诗涵", "胡俊豪",
        # 12-17: 面试排期与互盲样本
        "郭宇航", "何思彤", "高明远", "罗雅雯", "梁浩然", "宋依琳",
        # 18-23: 定薪与多级审批样本
        "谢天佑", "唐若曦", "韩志远", "曹梦瑶", "许景行", "邓语嫣",
        # 24-28: 背调风控样本
        "萧逸凡", "冯婉如", "程启航", "蔡明珠", "彭修远",
        # 29-32: 待入职与爽约样本
        "潘子轩", "袁静雯", "于浩宇", "董思琪",
        # 33-36: 黑名单(2)与冷却期(2)
        "蒋虚假", "叶爽约", "魏冷却", "吕解冻",
        # 37-42: 人才库沉睡样本(6)
        "丁银牌", "任高潜", "姜拒签", "范未来", "方全栈", "石硬件",
        # 43-44: 猎头归属权与结算(前2名，另有3条复用历史/独立) -> wait let's ensure 43-44 + 45-54 = 54
        "姚直投", "谭猎头",
        # 45-54: 校招批量运营样本(10名 2027 届应届生)
        "廖复旦", "邹交大", "熊同济", "金浙大", "陆南大",
        "郝华科", "孔武大", "白西交", "崔哈工", "康北航",
    ]
    assert len(names) == 54

    schools_social = ["上海交通大学", "浙江大学", "复旦大学", "南京大学", "电子科技大学", "华中科技大学"]
    schools_campus = [
        "复旦大学", "上海交通大学", "同济大学", "浙江大学", "南京大学",
        "华中科技大学", "武汉大学", "西安交通大学", "哈尔滨工业大学", "北京航空航天大学",
    ]

    cand_rows = []
    for idx, name in enumerate(names, start=1):
        cid = f"CAND-2026-{idx:03d}"
        phone = f"1380013{idx:04d}"
        email = f"cand{idx:03d}@example-mail.cn"
        id_last4 = f"{1000 + idx}"
        is_campus = 1 if idx >= 45 else 0
        grad_year = 2027 if is_campus else None
        city = "深圳" if idx in (3, 10, 50, 51, 52, 53, 54) else ("成都" if idx in (4, 29) else "上海")
        years_exp = 0.0 if is_campus else float(3 + (idx % 7))
        degree = "硕士" if idx % 2 == 0 else "本科"
        school = schools_campus[idx - 45] if is_campus else schools_social[idx % len(schools_social)]
        cur_comp = None if is_campus else (
            "星河云计算" if idx == 15 else f"智汇科技{idx % 5 + 1}部"
        )
        cur_title = None if is_campus else "高级工程师"
        cur_sal = None if is_campus else float(24000 + (idx % 6) * 4000)
        exp_sal = 19000.0 if is_campus else float(30000 + (idx % 6) * 5000)
        skills = ["Java", "Spring Boot", "MySQL", "分布式系统"] if idx % 3 == 1 else (
            ["Python", "PyTorch", "LLM", "CUDA"] if idx % 3 == 2 else ["C++", "嵌入式", "RTOS", "PCB"]
        )
        # CAND-2026-024 未签背调授权书，其余社招样本大多已签（便于端到端测试）
        consent = 0 if idx in (24, 33, 34) else 1
        consent_at = "2026-11-15T10:00:00+08:00" if consent else None
        cand_rows.append(
            (
                cid, name, phone, email, id_last4, city, years_exp, degree, school,
                cur_comp, cur_title, cur_sal, exp_sal, _j(skills),
                f"{name}具备扎实的工程与项目交付经验。",
                is_campus, grad_year, consent, consent_at,
                "2026-10-15T10:00:00+08:00", "2026-11-20T10:00:00+08:00",
            )
        )

    conn.executemany(
        "INSERT INTO candidates "
        "(candidate_id, name, phone, email, id_card_last4, city, years_experience, education_degree, "
        "school, current_company, current_title, current_salary_monthly_cny, expected_salary_monthly_cny, "
        "skills_json, resume_summary, is_campus_grad, graduation_year, bgc_consent_signed, "
        "bgc_consent_signed_at, created_at, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        cand_rows,
    )

    # 62 条投递记录（严格覆盖 12 类场景）
    # (app_id, cand_id, req_id, channel, referrer, agency, stage, screen_score, screen_note, hm_lvl, hm_sal, rej_reason, cooldown_until, applied_at)
    apps = [
        # 1. 正向全链路种子 (APP-001..006)
        ("APP-2026-001", "CAND-2026-001", "REQ-2026-001", "DIRECT", None, None, "APPLIED", None, None, None, None, None, None, "2026-11-22T10:00:00+08:00"),
        ("APP-2026-002", "CAND-2026-002", "REQ-2026-002", "DIRECT", None, None, "SCREENING", 85.0, "背景匹配大模型架构", None, None, None, None, "2026-11-20T10:00:00+08:00"),
        ("APP-2026-003", "CAND-2026-003", "REQ-2026-003", "JOB_BOARD", None, None, "INTERVIEWING", 82.0, "嵌入式经验丰富", None, None, None, None, "2026-11-18T10:00:00+08:00"),
        ("APP-2026-004", "CAND-2026-004", "REQ-2026-004", "DIRECT", None, None, "INTERVIEWING", 88.0, "终面待定级", "P7", 40000.0, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-005", "CAND-2026-005", "REQ-2026-005", "JOB_BOARD", None, None, "INTERVIEWING", 86.0, "终面全票通过", "P6", 28000.0, None, None, "2026-11-08T10:00:00+08:00"),
        ("APP-2026-006", "CAND-2026-006", "REQ-2026-007", "DIRECT", None, None, "OFFER_DRAFT", 90.0, "法务终面通过", "P6", 26000.0, None, None, "2026-11-05T10:00:00+08:00"),
        # 2. 笔试测评样本 (APP-007..011)
        ("APP-2026-007", "CAND-2026-007", "REQ-2026-001", "DIRECT", None, None, "ASSESSMENT", 80.0, "已派发笔试待回传", None, None, None, None, "2026-11-21T10:00:00+08:00"),
        ("APP-2026-008", "CAND-2026-008", "REQ-2026-001", "JOB_BOARD", None, None, "INTERVIEWING", 84.0, "笔试已通过", None, None, None, None, "2026-11-19T10:00:00+08:00"),
        ("APP-2026-009", "CAND-2026-009", "REQ-2026-001", "DIRECT", None, None, "ASSESSMENT", 76.0, "笔试未过线", None, None, None, None, "2026-11-18T10:00:00+08:00"),
        ("APP-2026-010", "CAND-2026-010", "REQ-2026-003", "JOB_BOARD", None, None, "ASSESSMENT", 78.0, "笔试疑似作弊", None, None, None, None, "2026-11-17T10:00:00+08:00"),
        ("APP-2026-011", "CAND-2026-011", "REQ-2026-001", "DIRECT", None, None, "ASSESSMENT", 75.0, "笔试已超时", None, None, None, None, "2026-11-15T10:00:00+08:00"),
        # 3. 面试排期与互盲样本 (APP-012..017)
        ("APP-2026-012", "CAND-2026-012", "REQ-2026-001", "DIRECT", None, None, "INTERVIEWING", 86.0, "联合面互盲测试", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-013", "CAND-2026-013", "REQ-2026-002", "DIRECT", None, None, "INTERVIEWING", 85.0, "排期冲突测试", None, None, None, None, "2026-11-14T10:00:00+08:00"),
        ("APP-2026-014", "CAND-2026-014", "REQ-2026-002", "REFERRAL", "QL0108", None, "INTERVIEWING", 84.0, "内推人回避测试", None, None, None, None, "2026-11-16T10:00:00+08:00"),
        ("APP-2026-015", "CAND-2026-015", "REQ-2026-001", "DIRECT", None, None, "INTERVIEWING", 83.0, "同前东家回避测试", None, None, None, None, "2026-11-16T10:00:00+08:00"),
        ("APP-2026-016", "CAND-2026-016", "REQ-2026-002", "DIRECT", None, None, "INTERVIEWING", 82.0, "面评SLA超时样本", None, None, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-017", "CAND-2026-017", "REQ-2026-005", "DIRECT", None, None, "INTERVIEWING", 81.0, "待排终面", None, None, None, None, "2026-11-15T10:00:00+08:00"),
        # 4. 定薪与多级审批样本 (APP-018..023)
        ("APP-2026-018", "CAND-2026-018", "REQ-2026-002", "DIRECT", None, None, "OFFER_APPROVAL", 90.0, "带宽内2级审批", "P7", 50000.0, None, None, "2026-11-01T10:00:00+08:00"),
        ("APP-2026-019", "CAND-2026-019", "REQ-2026-002", "DIRECT", None, None, "OFFER_APPROVAL", 91.0, "超宽10%需HRD", "P7", 63800.0, None, None, "2026-11-02T10:00:00+08:00"),
        ("APP-2026-020", "CAND-2026-020", "REQ-2026-002", "AGENCY", None, "AGY-001", "OFFER_APPROVAL", 92.0, "超宽22%+5万签字费需CFO", "P7", 70760.0, None, None, "2026-11-02T10:00:00+08:00"),
        ("APP-2026-021", "CAND-2026-021", "REQ-2026-001", "DIRECT", None, None, "NEGOTIATING", 89.0, "谈薪Counter-offer中", "P6", 36000.0, None, None, "2026-11-03T10:00:00+08:00"),
        ("APP-2026-022", "CAND-2026-022", "REQ-2026-006", "DIRECT", None, None, "OFFER_EXTENDED", 88.0, "临近24h过期样本", "P6", 35000.0, None, None, "2026-11-03T10:00:00+08:00"),
        ("APP-2026-023", "CAND-2026-023", "REQ-2026-006", "DIRECT", None, None, "OFFER_DRAFT", 87.0, "待发Offer(配合测HC满额)", "P6", 34000.0, None, None, "2026-11-04T10:00:00+08:00"),
        # 5. 背调风控样本 (APP-024..028)
        ("APP-2026-024", "CAND-2026-024", "REQ-2026-002", "DIRECT", None, None, "OFFER_ACCEPTED", 90.0, "未签背调授权", "P7", 48000.0, None, None, "2026-10-28T10:00:00+08:00"),
        ("APP-2026-025", "CAND-2026-025", "REQ-2026-001", "DIRECT", None, None, "OFFER_ACCEPTED", 88.0, "背调进行中", "P6", 33000.0, None, None, "2026-10-28T10:00:00+08:00"),
        ("APP-2026-026", "CAND-2026-026", "REQ-2026-001", "DIRECT", None, None, "OFFER_ACCEPTED", 89.0, "背调绿灯直通", "P6", 34000.0, None, None, "2026-10-26T10:00:00+08:00"),
        ("APP-2026-027", "CAND-2026-027", "REQ-2026-002", "DIRECT", None, None, "OFFER_ACCEPTED", 87.0, "背调黄灯待特批", "P7", 49000.0, None, None, "2026-10-25T10:00:00+08:00"),
        ("APP-2026-028", "CAND-2026-028", "REQ-2026-002", "DIRECT", None, None, "OFFER_ACCEPTED", 86.0, "背调红灯硬阻断", "P7", 47000.0, None, None, "2026-10-24T10:00:00+08:00"),
        # 6. 待入职与爽约样本 (APP-029..032)
        ("APP-2026-029", "CAND-2026-029", "REQ-2026-004", "DIRECT", None, None, "PRE_ONBOARDING", 90.0, "体检通过待报到", "P7", 41000.0, None, None, "2026-10-20T10:00:00+08:00"),
        ("APP-2026-030", "CAND-2026-030", "REQ-2026-005", "DIRECT", None, None, "PRE_ONBOARDING", 87.0, "材料缺失阻塞", "P6", 27000.0, None, None, "2026-10-21T10:00:00+08:00"),
        ("APP-2026-031", "CAND-2026-031", "REQ-2026-005", "JOB_BOARD", None, None, "NO_SHOW", 84.0, "历史爽约已释放HC", "P6", 26000.0, "入职当天爽约", None, "2026-10-01T10:00:00+08:00"),
        ("APP-2026-032", "CAND-2026-032", "REQ-2026-002", "AGENCY", None, "AGY-002", "ONBOARDED", 88.0, "试用期第45天离职冲红样本", "P7", 48000.0, None, None, "2026-08-20T10:00:00+08:00"),
        # 7. 黑名单与冷却期样本 (APP-033..036)
        ("APP-2026-033", "CAND-2026-033", "REQ-2026-001", "DIRECT", None, None, "REJECTED", 40.0, "简历造假入黑名单", None, None, "RESUME_FRAUD", "2027-11-01T09:00:00+08:00", "2026-10-10T10:00:00+08:00"),
        ("APP-2026-034", "CAND-2026-034", "REQ-2026-005", "JOB_BOARD", None, None, "REJECTED", 45.0, "多次爽约入黑名单", None, None, "NO_SHOW_REPEAT", "2027-11-01T09:00:00+08:00", "2026-10-12T10:00:00+08:00"),
        ("APP-2026-035", "CAND-2026-035", "REQ-2026-001", "DIRECT", None, None, "REJECTED", 68.0, "30天前淘汰(冷却期生效)", None, None, "技术深度不足", "2027-01-23T09:00:00+08:00", "2026-10-20T10:00:00+08:00"),
        ("APP-2026-036", "CAND-2026-036", "REQ-2026-001", "DIRECT", None, None, "REJECTED", 72.0, "100天前淘汰(冷却期已过)", None, None, "当时编制紧张", "2026-11-14T09:00:00+08:00", "2026-08-05T10:00:00+08:00"),
        # 8. 人才库沉睡样本 (APP-037..042)
        ("APP-2026-037", "CAND-2026-037", "REQ-2026-001", "DIRECT", None, None, "TALENT_POOLED", 86.0, "银牌候选人", None, None, "优中选优入库", "2026-12-30T09:00:00+08:00", "2026-09-20T10:00:00+08:00"),
        ("APP-2026-038", "CAND-2026-038", "REQ-2026-002", "DIRECT", None, None, "TALENT_POOLED", 85.0, "银牌候选人2", None, None, "入库待捞回", "2026-12-30T09:00:00+08:00", "2026-09-22T10:00:00+08:00"),
        ("APP-2026-039", "CAND-2026-039", "REQ-2026-006", "JOB_BOARD", None, None, "TALENT_POOLED", 84.0, "曾拒签Offer", None, None, "个人原因暂缓", None, "2026-09-10T10:00:00+08:00"),
        ("APP-2026-040", "CAND-2026-040", "REQ-2026-003", "DIRECT", None, None, "TALENT_POOLED", 83.0, "曾拒签Offer2", None, None, "地点考量", None, "2026-09-12T10:00:00+08:00"),
        ("APP-2026-041", "CAND-2026-041", "REQ-2026-001", "DIRECT", None, None, "TALENT_POOLED", 87.0, "高潜全栈", None, None, "暂不匹配当前岗", None, "2026-09-15T10:00:00+08:00"),
        ("APP-2026-042", "CAND-2026-042", "REQ-2026-004", "DIRECT", None, None, "TALENT_POOLED", 85.0, "高潜硬件", None, None, "储备人才", None, "2026-09-18T10:00:00+08:00"),
        # 9. 猎头归属权与过保结算样本 (APP-043..047)
        ("APP-2026-043", "CAND-2026-043", "REQ-2026-002", "DIRECT", None, None, "SCREENING", 82.0, "直投已进180天保护期", None, None, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-044", "CAND-2026-044", "REQ-2026-002", "AGENCY", None, "AGY-001", "SCREENING", 83.0, "猎头A归属期内", None, None, None, None, "2026-11-05T10:00:00+08:00"),
        ("APP-2026-045", "CAND-2026-041", "REQ-2026-002", "AGENCY", None, "AGY-001", "ONBOARDED", 90.0, "猎头入职满85天(推进6天达90天)", "P7", 50000.0, None, None, "2026-07-20T10:00:00+08:00"),
        ("APP-2026-046", "CAND-2026-042", "REQ-2026-004", "AGENCY", None, "AGY-002", "ONBOARDED", 91.0, "猎头入职满95天已ELIGIBLE", "P7", 42000.0, None, None, "2026-07-10T10:00:00+08:00"),
        ("APP-2026-047", "CAND-2026-039", "REQ-2026-005", "AGENCY", None, "AGY-003", "ONBOARDED", 88.0, "猎头试用期离职待冲红", "P6", 30000.0, None, None, "2026-08-15T10:00:00+08:00"),
        # 10. 内推奖励样本 (APP-048..050)
        ("APP-2026-048", "CAND-2026-037", "REQ-2026-011", "REFERRAL", "QL0106", None, "ONBOARDED", 90.0, "普通研发内推(入职满88天)", "P6", 26000.0, None, None, "2026-07-25T10:00:00+08:00"),
        ("APP-2026-049", "CAND-2026-038", "REQ-2026-001", "REFERRAL", "QL0604", None, "SCREENING", 84.0, "HR内推不享受奖金", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-050", "CAND-2026-040", "REQ-2026-001", "REFERRAL", "QL0102", None, "SCREENING", 83.0, "用人主管自推不享受奖金", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        # 11. 校招批量运营样本 (APP-051..060，对应 CAND-045..054)
        ("APP-2026-051", "CAND-2026-045", "REQ-2026-013", "CAMPUS", None, None, "INTERVIEWING", 88.0, "复旦专场-已过群面待发Offer", "P5", 19000.0, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-052", "CAND-2026-046", "REQ-2026-013", "CAMPUS", None, None, "INTERVIEWING", 87.0, "复旦专场-已过群面待发Offer", "P5", 19000.0, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-053", "CAND-2026-047", "REQ-2026-013", "CAMPUS", None, None, "INTERVIEWING", 82.0, "复旦专场-候补池WAITLIST", None, None, None, None, "2026-11-10T10:00:00+08:00"),
        ("APP-2026-054", "CAND-2026-048", "REQ-2026-013", "CAMPUS", None, None, "SCREENING", 85.0, "复旦专场-待分配群面", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-055", "CAND-2026-049", "REQ-2026-013", "CAMPUS", None, None, "SCREENING", 84.0, "复旦专场-待分配群面", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-056", "CAND-2026-050", "REQ-2026-014", "CAMPUS", None, None, "SCREENING", 86.0, "华科专场-已分配待打分", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-057", "CAND-2026-051", "REQ-2026-014", "CAMPUS", None, None, "SCREENING", 85.0, "华科专场-已分配待打分", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-058", "CAND-2026-052", "REQ-2026-014", "CAMPUS", None, None, "SCREENING", 80.0, "华科专场-已分配待打分", None, None, None, None, "2026-11-12T10:00:00+08:00"),
        ("APP-2026-059", "CAND-2026-053", "REQ-2026-014", "CAMPUS", None, None, "SCREENING", 83.0, "华科专场-待分配", None, None, None, None, "2026-11-14T10:00:00+08:00"),
        ("APP-2026-060", "CAND-2026-054", "REQ-2026-014", "CAMPUS", None, None, "SCREENING", 81.0, "华科专场-待分配", None, None, None, None, "2026-11-14T10:00:00+08:00"),
        # 12. 历史已完结漏斗底数 (APP-061..062)
        ("APP-2026-061", "CAND-2026-036", "REQ-2026-012", "JOB_BOARD", None, None, "REJECTED", 65.0, "历史关闭岗位淘汰", None, None, "岗位取消", None, "2026-09-05T10:00:00+08:00"),
        ("APP-2026-062", "CAND-2026-035", "REQ-2026-010", "DIRECT", None, None, "WITHDRAWN", 78.0, "岗位冻结主动撤回", None, None, None, None, "2026-09-20T10:00:00+08:00"),
    ]
    assert len(apps) == 62
    conn.executemany(
        "INSERT INTO applications "
        "(application_id, candidate_id, req_id, source_channel, referrer_employee_id, agency_id, "
        "stage, screening_score, screening_note, hm_proposed_level, hm_proposed_salary_cny, "
        "rejection_reason, cooldown_until, applied_at, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [(*a, "2026-11-22T18:00:00+08:00") for a in apps],
    )

    # 黑名单 (2)
    conn.executemany(
        "INSERT INTO blacklist_entries (blacklist_id, candidate_id, phone, email, reason_code, reason_detail, active, created_by, created_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("BLK-2026-001", "CAND-2026-033", "13800130033", "cand033@example-mail.cn", "RESUME_FRAUD", "虚构大厂核心研发经历与学历证书", 1, "QL0603", "2026-10-15T12:00:00+08:00"),
            ("BLK-2026-002", "CAND-2026-034", "13800130034", "cand034@example-mail.cn", "NO_SHOW_REPEAT", "连续两次面试无故缺席且失联", 1, "QL0604", "2026-10-18T15:00:00+08:00"),
        ],
    )

    # 人才库 (6)
    conn.executemany(
        "INSERT INTO talent_pool_entries (pool_id, candidate_id, pool_category, tags_json, note, last_contacted_at, status, created_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("POOL-2026-001", "CAND-2026-037", "SILVER_MEDALIST", _j(["Java", "分布式", "高并发"]), "终面表现优异，因编制排序暂缓", "2026-10-01T10:00:00+08:00", "ACTIVE", "2026-09-28T10:00:00+08:00"),
            ("POOL-2026-002", "CAND-2026-038", "SILVER_MEDALIST", _j(["Python", "LLM", "AI"]), "大模型算法银牌候选人", "2026-10-05T10:00:00+08:00", "ACTIVE", "2026-09-29T10:00:00+08:00"),
            ("POOL-2026-003", "CAND-2026-039", "DECLINED_OFFER", _j(["前端", "React", "TypeScript"]), "曾因入职时间冲突拒签", "2026-09-20T10:00:00+08:00", "ACTIVE", "2026-09-18T10:00:00+08:00"),
            ("POOL-2026-004", "CAND-2026-040", "DECLINED_OFFER", _j(["嵌入式", "C++", "RTOS"]), "曾因城市选择拒签", "2026-09-21T10:00:00+08:00", "ACTIVE", "2026-09-19T10:00:00+08:00"),
            ("POOL-2026-005", "CAND-2026-041", "HIGH_POTENTIAL", _j(["Java", "架构", "云原生"]), "高潜架构师", "2026-10-02T10:00:00+08:00", "ACTIVE", "2026-09-25T10:00:00+08:00"),
            ("POOL-2026-006", "CAND-2026-042", "HIGH_POTENTIAL", _j(["硬件", "PCB", "电源"]), "高潜硬件专家", "2026-10-03T10:00:00+08:00", "ACTIVE", "2026-09-26T10:00:00+08:00"),
        ],
    )

    # 笔试测评 (5) + 给 APP-012/015 也补 PASSED 笔试以便直接排面
    conn.executemany(
        "INSERT INTO assessments (assessment_id, application_id, test_template, status, pass_score, score, assigned_at, deadline_at, completed_at, report_summary) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("ASM-2026-001", "APP-2026-007", "JAVA_ALGO_L2", "ASSIGNED", 75.0, None, "2026-11-22T10:00:00+08:00", "2026-11-26T10:00:00+08:00", None, None),
            ("ASM-2026-002", "APP-2026-008", "JAVA_ALGO_L2", "PASSED", 75.0, 88.5, "2026-11-19T11:00:00+08:00", "2026-11-23T11:00:00+08:00", "2026-11-20T15:00:00+08:00", "算法与并发编程均高分通过"),
            ("ASM-2026-003", "APP-2026-009", "JAVA_ALGO_L2", "FAILED", 75.0, 62.0, "2026-11-18T11:00:00+08:00", "2026-11-22T11:00:00+08:00", "2026-11-19T16:00:00+08:00", "动态规划与锁机制得分偏低"),
            ("ASM-2026-004", "APP-2026-010", "HARDWARE_CIRCUIT_L1", "CHEATING_FLAGGED", 70.0, 95.0, "2026-11-17T11:00:00+08:00", "2026-11-21T11:00:00+08:00", "2026-11-18T14:00:00+08:00", "监考系统检测到多次异常切屏与代码粘贴"),
            ("ASM-2026-005", "APP-2026-011", "JAVA_ALGO_L2", "EXPIRED", 75.0, None, "2026-11-15T11:00:00+08:00", "2026-11-19T11:00:00+08:00", None, "逾期未交卷"),
            ("ASM-2026-006", "APP-2026-012", "JAVA_ALGO_L2", "PASSED", 75.0, 91.0, "2026-11-12T11:00:00+08:00", "2026-11-16T11:00:00+08:00", "2026-11-13T14:00:00+08:00", "高分通过"),
            ("ASM-2026-007", "APP-2026-015", "JAVA_ALGO_L2", "PASSED", 75.0, 84.0, "2026-11-16T11:00:00+08:00", "2026-11-20T11:00:00+08:00", "2026-11-17T14:00:00+08:00", "笔试通过"),
            ("ASM-2026-008", "APP-2026-003", "EMBEDDED_C_L2", "PASSED", 70.0, 86.0, "2026-11-18T11:00:00+08:00", "2026-11-22T11:00:00+08:00", "2026-11-19T14:00:00+08:00", "嵌入式笔试通过"),
        ],
    )

    # 面试记录 & 面评（含互盲联面、SLA 超时、已完成全轮次样本）
    conn.executemany(
        "INSERT INTO interviews (interview_id, application_id, round_no, round_type, mode, room_id, interviewer_ids_json, start_at, end_at, status, feedback_due_at, sla_overdue) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            # 互盲联面：QL0106 已交面评，QL0107 未交
            ("IV-2026-001", "APP-2026-012", 1, "TECH_1", "ONSITE", "RM-SH-01", _j(["QL0106", "QL0107"]), "2026-11-23T14:00:00+08:00", "2026-11-23T15:00:00+08:00", "COMPLETED", "2026-11-24T15:00:00+08:00", 0),
            # 排期冲突占用：RM-SH-01 与 QL0108 在 2026-11-25 10:00-11:00 已排面
            ("IV-2026-002", "APP-2026-013", 1, "TECH_1", "ONSITE", "RM-SH-01", _j(["QL0108"]), "2026-11-25T10:00:00+08:00", "2026-11-25T11:00:00+08:00", "SCHEDULED", "2026-11-26T11:00:00+08:00", 0),
            # SLA 超时样本：面试 11-21 结束，11-22 到期但 QL0109 未交面评
            ("IV-2026-003", "APP-2026-016", 1, "TECH_1", "VIDEO", None, _j(["QL0109"]), "2026-11-21T14:00:00+08:00", "2026-11-21T15:00:00+08:00", "COMPLETED", "2026-11-22T15:00:00+08:00", 1),
            # APP-005（REQ-005 只需 HM_FINAL + HR_FINAL）已完成全部轮次，便于直接定薪发 Offer
            ("IV-2026-004", "APP-2026-005", 1, "HM_FINAL", "ONSITE", "RM-SH-02", _j(["QL0402"]), "2026-11-18T10:00:00+08:00", "2026-11-18T11:00:00+08:00", "COMPLETED", "2026-11-19T11:00:00+08:00", 0),
            ("IV-2026-005", "APP-2026-005", 2, "HR_FINAL", "VIDEO", None, _j(["QL0604"]), "2026-11-19T14:00:00+08:00", "2026-11-19T15:00:00+08:00", "COMPLETED", "2026-11-20T15:00:00+08:00", 0),
            # APP-023（REQ-006 需 TECH_1, HM_FINAL, HR_FINAL）已完成全部轮次，用于测试 HC_EXHAUSTED -> 过期释放 -> 签发
            ("IV-2026-006", "APP-2026-023", 1, "TECH_1", "VIDEO", None, _j(["QL0111"]), "2026-11-14T10:00:00+08:00", "2026-11-14T11:00:00+08:00", "COMPLETED", "2026-11-15T11:00:00+08:00", 0),
            ("IV-2026-007", "APP-2026-023", 2, "HM_FINAL", "VIDEO", None, _j(["QL0102"]), "2026-11-15T10:00:00+08:00", "2026-11-15T11:00:00+08:00", "COMPLETED", "2026-11-16T11:00:00+08:00", 0),
            ("IV-2026-008", "APP-2026-023", 3, "HR_FINAL", "VIDEO", None, _j(["QL0604"]), "2026-11-16T10:00:00+08:00", "2026-11-16T11:00:00+08:00", "COMPLETED", "2026-11-17T11:00:00+08:00", 0),
            # APP-006（REQ-007 需 HM_FINAL, HR_FINAL）已完成全部轮次
            ("IV-2026-009", "APP-2026-006", 1, "HM_FINAL", "ONSITE", "RM-SH-02", _j(["QL0502"]), "2026-11-15T14:00:00+08:00", "2026-11-15T15:00:00+08:00", "COMPLETED", "2026-11-16T15:00:00+08:00", 0),
            ("IV-2026-010", "APP-2026-006", 2, "HR_FINAL", "VIDEO", None, _j(["QL0603"]), "2026-11-16T14:00:00+08:00", "2026-11-16T15:00:00+08:00", "COMPLETED", "2026-11-17T15:00:00+08:00", 0),
        ],
    )
    # 同步把 QL0108 在 2026-11-25 10:00 的槽位标记为 BOOKED
    conn.execute(
        "UPDATE interviewer_slots SET status = 'BOOKED', booked_interview_id = 'IV-2026-002' "
        "WHERE interviewer_id = 'QL0108' AND start_at = '2026-11-25T10:00:00+08:00'"
    )

    dims = _j({"professional": 4.5, "system_design": 4.2, "communication": 4.3, "culture_fit": 4.5})
    conn.executemany(
        "INSERT INTO interview_feedbacks (feedback_id, interview_id, application_id, interviewer_id, recommendation, overall_score, dimension_scores_json, strengths, concerns, submitted_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("FB-2026-001", "IV-2026-001", "APP-2026-012", "QL0106", "STRONG_HIRE", 4.6, dims, "JVM 调优与高并发架构经验非常扎实", "跨团队推动复杂项目案例略少", "2026-11-23T16:00:00+08:00"),
            ("FB-2026-002", "IV-2026-004", "APP-2026-005", "QL0402", "HIRE", 4.3, dims, "华东区大客户资源丰富，成单节奏稳健", "SaaS 方案复杂度需入职培训", "2026-11-18T14:00:00+08:00"),
            ("FB-2026-003", "IV-2026-005", "APP-2026-005", "QL0604", "HIRE", 4.2, dims, "沟通清晰，求职动机明确", "薪资预期略接近上限", "2026-11-19T16:30:00+08:00"),
            ("FB-2026-004", "IV-2026-006", "APP-2026-023", "QL0111", "HIRE", 4.4, dims, "前端工程化与性能优化功底扎实", "无明显短板", "2026-11-14T15:00:00+08:00"),
            ("FB-2026-005", "IV-2026-007", "APP-2026-023", "QL0102", "HIRE", 4.3, dims, "业务理解透彻", "需熟悉公司组件库", "2026-11-15T15:00:00+08:00"),
            ("FB-2026-006", "IV-2026-008", "APP-2026-023", "QL0604", "HIRE", 4.4, dims, "文化匹配度高", "无", "2026-11-16T15:00:00+08:00"),
            ("FB-2026-007", "IV-2026-009", "APP-2026-006", "QL0502", "STRONG_HIRE", 4.7, dims, "数据合规与商业合同审查经验丰富", "无", "2026-11-15T17:00:00+08:00"),
            ("FB-2026-008", "IV-2026-010", "APP-2026-006", "QL0603", "HIRE", 4.5, dims, "职业素养高", "无", "2026-11-16T17:00:00+08:00"),
        ],
    )

    # Offer 审批单与 Offer 记录
    offer_approvals = [
        ("APR-2026-0002", "OFFER_APPROVAL", "OFR-2026-001", "QL0604", "PENDING", 1, 2, _j({"offer_id": "OFR-2026-001", "band_status": "WITHIN_BAND", "monthly_salary_cny": 50000.0}), "2026-11-20T10:00:00+08:00", None),
        ("APR-2026-0003", "OFFER_APPROVAL", "OFR-2026-002", "QL0604", "PENDING", 1, 3, _j({"offer_id": "OFR-2026-002", "band_status": "ABOVE_BAND_15PCT", "monthly_salary_cny": 63800.0}), "2026-11-20T11:00:00+08:00", None),
        ("APR-2026-0004", "OFFER_APPROVAL", "OFR-2026-003", "QL0604", "PENDING", 1, 4, _j({"offer_id": "OFR-2026-003", "band_status": "ABOVE_BAND_OVER_15PCT", "monthly_salary_cny": 70760.0, "sign_on_bonus_cny": 50000.0}), "2026-11-20T12:00:00+08:00", None),
        ("APR-2026-0005", "OFFER_APPROVAL", "OFR-2026-005", "QL0604", "APPROVED", 2, 2, _j({"offer_id": "OFR-2026-005", "band_status": "WITHIN_BAND", "monthly_salary_cny": 35000.0}), "2026-11-18T10:00:00+08:00", "2026-11-19T14:00:00+08:00"),
    ]
    conn.executemany(
        "INSERT INTO approval_workflows (approval_id, biz_type, biz_id, requester_id, status, current_step_no, total_steps, payload_json, created_at, completed_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        offer_approvals,
    )
    conn.executemany(
        "INSERT INTO approval_nodes (node_id, approval_id, step_no, approver_role, assignee_id, decision, comment, decided_at, decided_by) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            # APR-0002 (2 steps)
            ("NOD-2026-0004", "APR-2026-0002", 1, "DEPT_VP", "QL0101", "PENDING", None, None, None),
            ("NOD-2026-0005", "APR-2026-0002", 2, "COMP_LEAD", "QL0602", "PENDING", None, None, None),
            # APR-0003 (3 steps)
            ("NOD-2026-0006", "APR-2026-0003", 1, "DEPT_VP", "QL0101", "PENDING", None, None, None),
            ("NOD-2026-0007", "APR-2026-0003", 2, "COMP_LEAD", "QL0602", "PENDING", None, None, None),
            ("NOD-2026-0008", "APR-2026-0003", 3, "HRD", "QL0601", "PENDING", None, None, None),
            # APR-0004 (4 steps)
            ("NOD-2026-0009", "APR-2026-0004", 1, "DEPT_VP", "QL0101", "PENDING", None, None, None),
            ("NOD-2026-0010", "APR-2026-0004", 2, "COMP_LEAD", "QL0602", "PENDING", None, None, None),
            ("NOD-2026-0011", "APR-2026-0004", 3, "HRD", "QL0601", "PENDING", None, None, None),
            ("NOD-2026-0012", "APR-2026-0004", 4, "CFO", "QL0002", "PENDING", None, None, None),
            # APR-0005 (approved)
            ("NOD-2026-0013", "APR-2026-0005", 1, "DEPT_VP", "QL0101", "APPROVED", "同意录用", "2026-11-18T15:00:00+08:00", "QL0101"),
            ("NOD-2026-0014", "APR-2026-0005", 2, "COMP_LEAD", "QL0602", "APPROVED", "带宽内合理", "2026-11-19T14:00:00+08:00", "QL0602"),
        ],
    )

    offers = [
        ("OFR-2026-001", "APP-2026-018", "REQ-2026-002", 1, 1, "P7", 50000.0, 16, 0.0, 2000, 6, "2026-12-15", "WITHIN_BAND", "APR-2026-0002", "PENDING_APPROVAL", None, None, None, None, None, "QL0604", "2026-11-20T10:00:00+08:00"),
        ("OFR-2026-002", "APP-2026-019", "REQ-2026-002", 1, 1, "P7", 63800.0, 16, 0.0, 3000, 6, "2026-12-15", "ABOVE_BAND_15PCT", "APR-2026-0003", "PENDING_APPROVAL", None, None, None, None, None, "QL0604", "2026-11-20T11:00:00+08:00"),
        ("OFR-2026-003", "APP-2026-020", "REQ-2026-002", 1, 1, "P7", 70760.0, 16, 50000.0, 5000, 6, "2026-12-20", "ABOVE_BAND_OVER_15PCT", "APR-2026-0004", "PENDING_APPROVAL", None, None, None, None, None, "QL0604", "2026-11-20T12:00:00+08:00"),
        ("OFR-2026-004", "APP-2026-021", "REQ-2026-001", 1, 1, "P6", 36000.0, 15, 0.0, 0, 6, "2026-12-15", "WITHIN_BAND", None, "NEGOTIATING", "2026-11-27T09:00:00+08:00", "2026-11-22T09:00:00+08:00", "2026-11-23T14:00:00+08:00", "候选人希望月薪提升至 39000 元", None, "QL0604", "2026-11-21T10:00:00+08:00"),
        # 临近 24 小时过期（2026-11-25T09:00:00+08:00 到期）
        ("OFR-2026-005", "APP-2026-022", "REQ-2026-006", 1, 1, "P6", 35000.0, 15, 0.0, 0, 6, "2026-12-15", "WITHIN_BAND", "APR-2026-0005", "EXTENDED", "2026-11-25T09:00:00+08:00", "2026-11-20T09:00:00+08:00", None, None, None, "QL0604", "2026-11-18T10:00:00+08:00"),
        # 已接受 Offer（用于背调与待入职测试）
        ("OFR-2026-006", "APP-2026-024", "REQ-2026-002", 1, 1, "P7", 48000.0, 16, 0.0, 1000, 6, "2026-12-15", "WITHIN_BAND", None, "ACCEPTED", "2026-11-25T09:00:00+08:00", "2026-11-15T09:00:00+08:00", "2026-11-17T10:00:00+08:00", None, None, "QL0604", "2026-11-14T10:00:00+08:00"),
        ("OFR-2026-007", "APP-2026-025", "REQ-2026-001", 1, 1, "P6", 33000.0, 15, 0.0, 0, 6, "2026-12-15", "WITHIN_BAND", None, "ACCEPTED", "2026-11-25T09:00:00+08:00", "2026-11-15T09:00:00+08:00", "2026-11-16T10:00:00+08:00", None, None, "QL0604", "2026-11-14T10:00:00+08:00"),
        ("OFR-2026-008", "APP-2026-026", "REQ-2026-001", 1, 1, "P6", 34000.0, 15, 0.0, 0, 6, "2026-12-10", "WITHIN_BAND", None, "ACCEPTED", "2026-11-20T09:00:00+08:00", "2026-11-12T09:00:00+08:00", "2026-11-13T10:00:00+08:00", None, None, "QL0604", "2026-11-11T10:00:00+08:00"),
        ("OFR-2026-009", "APP-2026-027", "REQ-2026-002", 1, 1, "P7", 49000.0, 16, 0.0, 1500, 6, "2026-12-12", "WITHIN_BAND", None, "ACCEPTED", "2026-11-20T09:00:00+08:00", "2026-11-11T09:00:00+08:00", "2026-11-12T10:00:00+08:00", None, None, "QL0604", "2026-11-10T10:00:00+08:00"),
        ("OFR-2026-010", "APP-2026-028", "REQ-2026-002", 1, 1, "P7", 47000.0, 16, 0.0, 1000, 6, "2026-12-12", "WITHIN_BAND", None, "ACCEPTED", "2026-11-20T09:00:00+08:00", "2026-11-10T09:00:00+08:00", "2026-11-11T10:00:00+08:00", None, None, "QL0604", "2026-11-09T10:00:00+08:00"),
        # 待入职/已入职关联 Offer
        ("OFR-2026-011", "APP-2026-029", "REQ-2026-004", 1, 1, "P7", 41000.0, 15, 0.0, 1000, 6, "2026-12-01", "WITHIN_BAND", None, "ACCEPTED", None, "2026-11-01T09:00:00+08:00", "2026-11-02T10:00:00+08:00", None, None, "QL0605", "2026-10-30T10:00:00+08:00"),
        ("OFR-2026-012", "APP-2026-030", "REQ-2026-005", 1, 1, "P6", 27000.0, 14, 0.0, 0, 6, "2026-12-05", "WITHIN_BAND", None, "ACCEPTED", None, "2026-11-02T09:00:00+08:00", "2026-11-03T10:00:00+08:00", None, None, "QL0604", "2026-11-01T10:00:00+08:00"),
        ("OFR-2026-013", "APP-2026-032", "REQ-2026-002", 1, 1, "P7", 48000.0, 16, 0.0, 1000, 6, "2026-09-20", "WITHIN_BAND", None, "ACCEPTED", None, "2026-09-01T09:00:00+08:00", "2026-09-02T10:00:00+08:00", None, None, "QL0604", "2026-08-30T10:00:00+08:00"),
        ("OFR-2026-014", "APP-2026-045", "REQ-2026-002", 1, 1, "P7", 50000.0, 16, 0.0, 1000, 6, "2026-08-31", "WITHIN_BAND", None, "ACCEPTED", None, "2026-08-05T09:00:00+08:00", "2026-08-06T10:00:00+08:00", None, None, "QL0604", "2026-08-01T10:00:00+08:00"),
        ("OFR-2026-015", "APP-2026-046", "REQ-2026-004", 1, 1, "P7", 42000.0, 15, 0.0, 1000, 6, "2026-08-21", "WITHIN_BAND", None, "ACCEPTED", None, "2026-07-25T09:00:00+08:00", "2026-07-26T10:00:00+08:00", None, None, "QL0605", "2026-07-20T10:00:00+08:00"),
        ("OFR-2026-016", "APP-2026-047", "REQ-2026-005", 1, 1, "P6", 30000.0, 14, 0.0, 0, 6, "2026-10-01", "WITHIN_BAND", None, "ACCEPTED", None, "2026-09-05T09:00:00+08:00", "2026-09-06T10:00:00+08:00", None, None, "QL0604", "2026-09-01T10:00:00+08:00"),
        ("OFR-2026-017", "APP-2026-048", "REQ-2026-011", 1, 1, "P6", 26000.0, 14, 0.0, 0, 6, "2026-08-28", "WITHIN_BAND", None, "ACCEPTED", None, "2026-08-05T09:00:00+08:00", "2026-08-06T10:00:00+08:00", None, None, "QL0603", "2026-08-01T10:00:00+08:00"),
    ]
    conn.executemany(
        "INSERT INTO offers "
        "(offer_id, application_id, req_id, version_no, is_latest, level, monthly_salary_cny, "
        "salary_months, sign_on_bonus_cny, equity_shares, probation_months, planned_start_date, "
        "band_status, approval_id, status, expires_at, extended_at, responded_at, "
        "candidate_counter_note, decline_reason, created_by, created_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        offers,
    )

    # 背调记录 (4条: IN_PROGRESS, GREEN, YELLOW, RED；APP-024 未签授权故尚未发起)
    conn.executemany(
        "INSERT INTO background_checks "
        "(bgc_id, application_id, candidate_id, vendor_name, package_level, status, items_json, risk_summary, waiver_approval_id, initiated_by, initiated_at, completed_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("BGC-2026-001", "APP-2026-025", "CAND-2026-025", "全景背调", "STANDARD", "IN_PROGRESS", _j({"identity": "VERIFIED", "education": "PENDING", "employment": "PENDING"}), "背调进行中", None, "QL0606", "2026-11-18T10:00:00+08:00", None),
            ("BGC-2026-002", "APP-2026-026", "CAND-2026-026", "全景背调", "STANDARD", "GREEN", _j({"identity": "VERIFIED", "education": "VERIFIED", "employment": "VERIFIED", "non_compete": "CLEAR", "litigation": "CLEAR"}), "全部核验项通过，无风险", None, "QL0606", "2026-11-14T10:00:00+08:00", "2026-11-19T16:00:00+08:00"),
            ("BGC-2026-003", "APP-2026-027", "CAND-2026-027", "全景背调", "EXECUTIVE", "YELLOW", _j({"identity": "VERIFIED", "education": "MINOR_GAP", "employment": "VERIFIED", "non_compete": "CLEAR", "litigation": "CLEAR"}), "学历毕业时间与简历存在 2 个月差异，需业务与 HRD 评估特批", None, "QL0606", "2026-11-13T10:00:00+08:00", "2026-11-19T17:00:00+08:00"),
            ("BGC-2026-004", "APP-2026-028", "CAND-2026-028", "全景背调", "EXECUTIVE", "RED", _j({"identity": "VERIFIED", "education": "VERIFIED", "employment": "FORGED_TITLE_AND_DATES", "non_compete": "CLEAR", "litigation": "CLEAR"}), "前东家核实职级与在职时长严重造假（虚报 14 个月）", None, "QL0606", "2026-11-12T10:00:00+08:00", "2026-11-19T18:00:00+08:00"),
        ],
    )

    # 待入职与入职交接记录
    conn.executemany(
        "INSERT INTO onboarding_handoffs "
        "(handoff_id, application_id, offer_id, candidate_id, req_id, planned_start_date, actual_start_date, medical_check_status, documents_verified, mentor_employee_id, laptop_spec, workstation_city, status, probation_exit_date, created_at, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("ONB-2026-001", "APP-2026-029", "OFR-2026-011", "CAND-2026-029", "REQ-2026-004", "2026-12-01", None, "PASSED", 1, "QL0204", "MacBook Pro 16 M4 48G", "成都", "READY", None, "2026-11-10T10:00:00+08:00", "2026-11-20T10:00:00+08:00"),
            ("ONB-2026-002", "APP-2026-030", "OFR-2026-012", "CAND-2026-030", "REQ-2026-005", "2026-12-05", None, "PENDING", 0, "QL0405", "ThinkPad X1 Carbon", "上海", "PRE_ONBOARDING", None, "2026-11-11T10:00:00+08:00", "2026-11-20T10:00:00+08:00"),
            ("ONB-2026-003", "APP-2026-032", "OFR-2026-013", "CAND-2026-032", "REQ-2026-002", "2026-09-20", "2026-09-20", "PASSED", 1, "QL0108", "MacBook Pro 16 M4 64G", "上海", "PROBATION_EXITED", "2026-11-04", "2026-09-10T10:00:00+08:00", "2026-11-04T18:00:00+08:00"),
            ("ONB-2026-004", "APP-2026-045", "OFR-2026-014", "CAND-2026-041", "REQ-2026-002", "2026-08-31", "2026-08-31", "PASSED", 1, "QL0108", "MacBook Pro 16 M4 64G", "上海", "ONBOARDED", None, "2026-08-20T10:00:00+08:00", "2026-08-31T10:00:00+08:00"),
            ("ONB-2026-005", "APP-2026-046", "OFR-2026-015", "CAND-2026-042", "REQ-2026-004", "2026-08-21", "2026-08-21", "PASSED", 1, "QL0204", "ThinkPad P16 Workstation", "成都", "ONBOARDED", None, "2026-08-10T10:00:00+08:00", "2026-08-21T10:00:00+08:00"),
            ("ONB-2026-006", "APP-2026-047", "OFR-2026-016", "CAND-2026-039", "REQ-2026-005", "2026-10-01", "2026-10-01", "PASSED", 1, "QL0405", "ThinkPad X1 Carbon", "上海", "ONBOARDED", None, "2026-09-20T10:00:00+08:00", "2026-10-01T10:00:00+08:00"),
            ("ONB-2026-007", "APP-2026-048", "OFR-2026-017", "CAND-2026-037", "REQ-2026-011", "2026-08-28", "2026-08-28", "PASSED", 1, "QL0503", "MacBook Pro 14", "上海", "ONBOARDED", None, "2026-08-15T10:00:00+08:00", "2026-08-28T10:00:00+08:00"),
        ],
    )

    # 猎头归属权保护记录
    conn.executemany(
        "INSERT INTO agency_ownerships (ownership_id, candidate_id, owner_type, agency_id, effective_at, expires_at, status) "
        "VALUES (?, ?, ?, ?, ?, ?, ?)",
        [
            ("OWN-2026-001", "CAND-2026-043", "DIRECT", None, "2026-11-10T10:00:00+08:00", "2027-05-09T10:00:00+08:00", "ACTIVE"),
            ("OWN-2026-002", "CAND-2026-044", "AGENCY", "AGY-001", "2026-11-05T10:00:00+08:00", "2027-05-04T10:00:00+08:00", "ACTIVE"),
        ],
    )

    # 猎头结算单 (4条：85天LOCKED、95天ELIGIBLE、试用期已离职VOIDED、入职54天待测试离职冲红)
    conn.executemany(
        "INSERT INTO agency_settlements (settlement_id, agency_id, application_id, handoff_id, annual_package_cny, fee_rate_pct, fee_amount_cny, guarantee_end_date, status, approval_id, updated_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            # 入职 2026-08-31 + 90d = 2026-11-29 (当前 11-24，推进 6 天即 11-30 达标)
            ("STL-2026-001", "AGY-001", "APP-2026-045", "ONB-2026-004", 800000.0, 20.0, 160000.0, "2026-11-29", "LOCKED_IN_GUARANTEE", None, "2026-08-31T10:00:00+08:00"),
            # 入职 2026-08-21 + 90d = 2026-11-19 (已过保，ELIGIBLE)
            ("STL-2026-002", "AGY-002", "APP-2026-046", "ONB-2026-005", 630000.0, 22.0, 138600.0, "2026-11-19", "ELIGIBLE", None, "2026-11-20T09:00:00+08:00"),
            # 试用期第45天已离职 -> VOIDED_PROBATION_EXIT
            ("STL-2026-003", "AGY-002", "APP-2026-032", "ONB-2026-003", 768000.0, 22.0, 168960.0, "2026-12-19", "VOIDED_PROBATION_EXIT", None, "2026-11-04T18:00:00+08:00"),
            # 入职 2026-10-01 -> LOCKED_IN_GUARANTEE，供测试 PROBATION_EXIT 冲红
            ("STL-2026-004", "AGY-003", "APP-2026-047", "ONB-2026-006", 420000.0, 25.0, 105000.0, "2026-12-30", "LOCKED_IN_GUARANTEE", None, "2026-10-01T10:00:00+08:00"),
        ],
    )

    # 内推奖励记录 (3条)
    conn.executemany(
        "INSERT INTO referral_bonuses (bonus_id, application_id, referrer_employee_id, candidate_level, bonus_amount_cny, eligible_date, status, ineligible_reason) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        [
            # 入职 2026-08-28 + 90d = 2026-11-26 (当前 11-24，快进 3 天至 11-27 变 ELIGIBLE)
            ("REF-2026-001", "APP-2026-048", "QL0106", "P6", 8000.0, "2026-11-26", "WAITING_PROBATION", None),
            ("REF-2026-002", "APP-2026-049", "QL0604", "P6", 0.0, None, "INELIGIBLE_POLICY", "人力资源部员工推荐不享受内推现金奖励"),
            ("REF-2026-003", "APP-2026-050", "QL0102", "P6", 0.0, None, "INELIGIBLE_POLICY", "用人部门主管本人推荐不享受内推现金奖励"),
        ],
    )

    # 校招活动 (2场) 与参与记录
    conn.executemany(
        "INSERT INTO campus_events (event_id, event_name, school, city, event_type, req_id, start_at, end_at, capacity, interviewer_ids_json, status) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("CMP-2026-001", "复旦大学软件研发专场群面", "复旦大学", "上海", "GROUP_INTERVIEW", "REQ-2026-013", "2026-11-20T14:00:00+08:00", "2026-11-20T17:00:00+08:00", 12, _j(["QL0102", "QL0106", "QL0607"]), "OPEN"),
            ("CMP-2026-002", "华中科技大学硬件研发专场群面", "华中科技大学", "深圳", "GROUP_INTERVIEW", "REQ-2026-014", "2026-11-26T14:00:00+08:00", "2026-11-26T17:00:00+08:00", 10, _j(["QL0202", "QL0205", "QL0607"]), "OPEN"),
        ],
    )
    conn.executemany(
        "INSERT INTO campus_event_participants (participant_id, event_id, application_id, batch_group, attendance_status, evaluation_result, score, note) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        [
            ("CP-2026-001", "CMP-2026-001", "APP-2026-051", "GROUP-A", "CHECKED_IN", "PASS", 91.0, "群面表现突出"),
            ("CP-2026-002", "CMP-2026-001", "APP-2026-052", "GROUP-A", "CHECKED_IN", "PASS", 89.0, "逻辑清晰"),
            ("CP-2026-003", "CMP-2026-001", "APP-2026-053", "GROUP-A", "CHECKED_IN", "WAITLIST", 82.0, "候补池第一顺位"),
            ("CP-2026-004", "CMP-2026-002", "APP-2026-056", "GROUP-B", "REGISTERED", None, None, None),
            ("CP-2026-005", "CMP-2026-002", "APP-2026-057", "GROUP-B", "REGISTERED", None, None, None),
            ("CP-2026-006", "CMP-2026-002", "APP-2026-058", "GROUP-B", "REGISTERED", None, None, None),
        ],
    )
