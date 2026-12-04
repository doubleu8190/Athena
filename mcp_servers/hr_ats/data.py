"""星辰智联科技有限公司招聘、背调与 Offer 审批基线测试数据（与 hroa 组织与工号体系严格对齐）。"""

from __future__ import annotations

from copy import deepcopy

Record = dict[str, object]

COMPANY_NAME = "星辰智联科技有限公司"
BASELINE_DATE = "2026-11-24"

DEPARTMENTS: tuple[Record, ...] = (
    {"department_id": "dept_mock_root", "department_name": "集团总部"},
    {"department_id": "dept_mock_rd", "department_name": "研发部"},
    {"department_id": "dept_mock_platform", "department_name": "平台架构组"},
    {"department_id": "dept_mock_fin", "department_name": "财务部"},
    {"department_id": "dept_mock_hr", "department_name": "人力资源部"},
)

DEPARTMENT_NAMES: dict[str, str] = {
    str(item["department_id"]): str(item["department_name"]) for item in DEPARTMENTS
}

ACTIVE_OPERATORS: dict[str, str] = {
    "MOCK001": "周明远",
    "MOCK002": "林清岚",
    "MOCK003": "顾行知",
    "MOCK004": "沈佳禾",
    "MOCK005": "陆知微",
    "MOCK006": "苏晚晴",
}

REQUISITIONS: tuple[Record, ...] = (
    {
        "req_id": "REQ-2026-RD01",
        "department_id": "dept_mock_platform",
        "department_name": "平台架构组",
        "job_title": "高级 Java 后端工程师",
        "level": "P6",
        "city": "上海张江",
        "salary_band_min_cny": 28000.0,
        "salary_band_max_cny": 38000.0,
        "headcount_total": 2,
        "headcount_remaining": 2,
        "status": "open",
        "hiring_manager_no": "MOCK003",
        "hiring_manager_name": "顾行知",
        "default_mentor_no": "MOCK005",
        "default_laptop_model": "MacBook Pro 14 (M4 Pro / 36G / 1TB)",
    },
    {
        "req_id": "REQ-2026-RD02",
        "department_id": "dept_mock_rd",
        "department_name": "研发部",
        "job_title": "AI 工程专家",
        "level": "P7",
        "city": "北京",
        "salary_band_min_cny": 40000.0,
        "salary_band_max_cny": 55000.0,
        "headcount_total": 1,
        "headcount_remaining": 1,
        "status": "open",
        "hiring_manager_no": "MOCK003",
        "hiring_manager_name": "顾行知",
        "default_mentor_no": "MOCK003",
        "default_laptop_model": "MacBook Pro 16 (M4 Max / 64G / 2TB)",
    },
    {
        "req_id": "REQ-2026-HR01",
        "department_id": "dept_mock_hr",
        "department_name": "人力资源部",
        "job_title": "薪酬绩效经理",
        "level": "P7",
        "city": "上海张江",
        "salary_band_min_cny": 26000.0,
        "salary_band_max_cny": 36000.0,
        "headcount_total": 1,
        "headcount_remaining": 1,
        "status": "open",
        "hiring_manager_no": "MOCK001",
        "hiring_manager_name": "周明远",
        "default_mentor_no": "MOCK006",
        "default_laptop_model": "MacBook Air 13 (M3 / 16G / 512G)",
    },
    {
        "req_id": "REQ-2026-FIN01",
        "department_id": "dept_mock_fin",
        "department_name": "财务部",
        "job_title": "高级财务分析师",
        "level": "P6",
        "city": "上海张江",
        "salary_band_min_cny": 22000.0,
        "salary_band_max_cny": 30000.0,
        "headcount_total": 1,
        "headcount_remaining": 0,
        "status": "filled",
        "hiring_manager_no": "MOCK002",
        "hiring_manager_name": "林清岚",
        "default_mentor_no": "MOCK002",
        "default_laptop_model": "ThinkPad X1 Carbon Gen 12",
    },
)

CANDIDATES: tuple[Record, ...] = (
    {
        "candidate_id": "CAND-2026-01",
        "name": "林致远",
        "req_id": "REQ-2026-RD01",
        "department_id": "dept_mock_platform",
        "department_name": "平台架构组",
        "target_job_title": "高级 Java 后端工程师",
        "target_level": "P6",
        "stage": "final_interview_passed",
        "interview_score": 4.6,
        "interview_summary": "三轮技术面及架构面全票通过，分布式事务与高并发网关经验扎实",
        "expected_salary_cny": 35000.0,
        "candidate_consent": True,
        "background_check_status": "not_started",
        "background_check_report": None,
        "offer_code": None,
    },
    {
        "candidate_id": "CAND-2026-02",
        "name": "周瑾瑜",
        "req_id": "REQ-2026-RD02",
        "department_id": "dept_mock_rd",
        "department_name": "研发部",
        "target_job_title": "AI 工程专家",
        "target_level": "P7",
        "stage": "final_interview_passed",
        "interview_score": 4.8,
        "interview_summary": "大模型推理引擎与算子优化资深专家，期望月薪 62,000 元超出 P7 常规带宽上限",
        "expected_salary_cny": 62000.0,
        "candidate_consent": True,
        "background_check_status": "passed",
        "background_check_report": {
            "report_id": "BGC-2026-0988",
            "package_level": "executive",
            "status": "passed",
            "findings": [],
            "summary": "学历、履历、前雇主评价及竞业核验全绿灯通过",
            "completed_at": "2026-11-22T15:00:00+08:00",
        },
        "offer_code": None,
    },
    {
        "candidate_id": "CAND-2026-03",
        "name": "赵凯文",
        "req_id": "REQ-2026-RD01",
        "department_id": "dept_mock_platform",
        "department_name": "平台架构组",
        "target_job_title": "高级 Java 后端工程师",
        "target_level": "P6",
        "stage": "final_interview_passed",
        "interview_score": 4.2,
        "interview_summary": "编码与工程基础良好，待第三方背调核验学位与竞业限制状态",
        "expected_salary_cny": 34000.0,
        "candidate_consent": True,
        "background_check_status": "not_started",
        "background_check_report": None,
        "offer_code": None,
    },
    {
        "candidate_id": "CAND-2026-04",
        "name": "孙明哲",
        "req_id": "REQ-2026-HR01",
        "department_id": "dept_mock_hr",
        "department_name": "人力资源部",
        "target_job_title": "薪酬绩效经理",
        "target_level": "P7",
        "stage": "final_interview_passed",
        "interview_score": 4.4,
        "interview_summary": "8 年高成长科技公司薪酬体系搭建经验，尚未签署背调授权同意书",
        "expected_salary_cny": 33000.0,
        "candidate_consent": False,
        "background_check_status": "not_started",
        "background_check_report": None,
        "offer_code": None,
    },
    {
        "candidate_id": "CAND-2026-05",
        "name": "钱若汐",
        "req_id": "REQ-2026-RD01",
        "department_id": "dept_mock_platform",
        "department_name": "平台架构组",
        "target_job_title": "高级 Java 后端工程师",
        "target_level": "P6",
        "stage": "offer_declined",
        "interview_score": 4.3,
        "interview_summary": "候选人已书面婉拒 Offer，归档为 offer_declined（禁止重复发 Offer）",
        "expected_salary_cny": 36000.0,
        "candidate_consent": True,
        "background_check_status": "passed",
        "background_check_report": {
            "report_id": "BGC-2026-0912",
            "package_level": "standard",
            "status": "passed",
            "findings": [],
            "summary": "背调已通过",
            "completed_at": "2026-11-10T11:00:00+08:00",
        },
        "offer_code": "OFFER-2026-1095",
    },
)

BACKGROUND_CHECK_OUTCOMES: dict[str, Record] = {
    "CAND-2026-01": {
        "status": "passed",
        "findings": [],
        "summary": "学信网学历、近两段工作履历、涉诉及竞业限制核验全部通过（绿灯）",
    },
    "CAND-2026-03": {
        "status": "red_flag",
        "findings": [
            "硕士学位证书编号与学信网核验结果不符",
            "与前雇主签署的 12 个月竞业限制协议尚在有效期内且未解除",
        ],
        "summary": "命中背调红灯风险项：学历核验异常且存在未解除竞业限制，依据 XC-HR-2026-010 严禁录用",
    },
}


def baseline_snapshot() -> dict[str, object]:
    """返回不可变基线快照深拷贝。"""
    return {
        "departments": deepcopy(list(DEPARTMENTS)),
        "requisitions": {str(item["req_id"]): deepcopy(item) for item in REQUISITIONS},
        "candidates": {str(item["candidate_id"]): deepcopy(item) for item in CANDIDATES},
    }
