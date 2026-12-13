# 中型企业完整招聘系统模拟 MCP Server 架构与详细设计

## 1. 设计目标与系统边界

### 1.1 系统定位

本方案设计一套面向中型企业（人员规模约 1,000–1,200 人）的完整招聘系统模拟 MCP Server，作为 Athena 平台招聘领域端到端（E2E）测试、多角色业务自动化与权限治理验证的确定性靶场。

- **独立隔离**：代码落地于 `mcp_servers/enterprise_recruitment/`，与现有 [mcp_servers/hr_ats](file:///Users/udouble/Documents/code/Athena_Java/mcp_servers/hr_ats/mcp_server.py)、[mcp_servers/hroa](file:///Users/udouble/Documents/code/Athena_Java/mcp_servers/hroa/README.md) 及 [mcp_servers/hr_comp](file:///Users/udouble/Documents/code/Athena_Java/mcp_servers/hr_comp/README.md) 完全解耦，采用独立的虚拟企业组织与数据体系。
- **虚拟企业设定**：**青岚智造科技有限公司**（人员规模 1,120 人，总部位于上海，在北京、深圳、成都设有研发与业务分部，涵盖研发、硬件与制造、产品、市场与销售、财务法务、人力资源 6 个一级部门及 14 个二级团队）。

### 1.2 运行环境与工程约束

严格遵循 [mcp_servers/README.md](file:///Users/udouble/Documents/code/Athena_Java/mcp_servers/README.md) 的容器运行约定：

- **零第三方依赖**：仅使用 Python 标准库（含 `sqlite3`、`asyncio`、`json`、`argparse`、`datetime`），并复用 [mcp_servers/common.py](file:///Users/udouble/Documents/code/Athena_Java/mcp_servers/common.py) 提供的 `MCPServer`、`ToolError`、`configure_stderr_logging` 与 `call_store`。
- **传输协议**：标准 `stdio` 传输 JSON-RPC 2.0 消息，所有诊断日志定向输出至 `stderr`。
- **强一致性与确定性复位**：全部业务子域共享同一份 SQLite 数据库文件（WAL 模式），所有业务时间统一读取库内虚拟时钟，支持通过 CLI `--reset-state` 毫秒级重建确定性基线库，以及通过 `--dump-json` 导出全库状态快照供 E2E 测试断言。

### 1.3 业务全链路覆盖范围

系统采用全模块重度模拟，完整覆盖 10 个核心业务域：

| 业务域 | 核心流程与能力 |
| --- | --- |
| 编制与招聘需求 | 部门 HC 预算校验、需求起草/修订、多级审批、需求冻结/解冻/关闭、渠道发布配置 |
| 简历与候选人库 | 简历录入与去重、重复投递冷却期校验、黑名单拦截、初筛评估、人才库归档与激活捞回 |
| 在线笔试与测评 | 岗位必测门禁、测评派发、成绩回调入库、淘汰线自动判定与重测管理 |
| 面试排期与面评 | 多轮面试配置、面试官空闲槽位与会议室冲突检测、改期/取消/缺席处理、结构化面评、面评互盲、回避原则校验 |
| 多级审批引擎 | 增编需求、超薪资带宽/签约奖金 Offer、背调黄灯特批、猎头异常结算的多级路由审批、驳回重提与职责分离（SoD） |
| 定薪与 Offer 管理 | 职级薪资带宽校验、Offer 多版本管理（谈薪 Counter-offer 修订）、正式签发、接受/拒签/逾期自动回收 HC |
| 背景调查与风控 | 候选人书面授权前置校验、分套餐发起背调、红/黄/绿灯分项报告、黄灯特批、红灯阻断与申诉复核 |
| 待入职与入职交接 | 体检与材料核验、待入职交接单（IT 资产/导师/工位信息）、入职改期、爽约（No-show）处理与 HC 释放 |
| 渠道、内推与猎头结算 | 猎头供应商管理、候选人归属权保护期判重、入职过保期（90 天）结算校验、试用期离职冲红、内推奖励核算 |
| 校招批量运营与报表 | 校招宣讲会与群面场次管理、候选人批量编排、群面批量定级与标准包 Offer、招聘漏斗/Time-to-Fill/渠道 ROI/面试官 SLA 统计与全量审计日志 |

---

## 2. 总体架构与多 Profile 拆分设计

### 2.1 分层架构

采用**单代码库共享底层状态 + 多 Profile 角色/职能拆分**架构。所有 Profile 共用同一套领域服务、权限引擎与 SQLite 数据库文件，启动时根据 `--profile` 仅注册该职能对应的 5–9 个高内聚工具，控制单个 Agent 的上下文长度并支持在 Athena 平台按岗位角色精细授权。

```mermaid
flowchart TB
    subgraph Clients["调用方"]
        A1["Athena 业务 Agent（按角色挂载业务 Profile）"]
        A2["E2E 测试编排器 / CLI（仅调用 sim_admin 与 CLI）"]
    end

    subgraph Profiles["多 Profile stdio MCP 进程（共享源码）"]
        P1["recruiter (9 工具)"]
        P2["hiring_manager (7 工具)"]
        P3["interviewer (5 工具)"]
        P4["approver (6 工具)"]
        P5["vendor_ops (8 工具)"]
        P6["campus_ops (6 工具)"]
        P7["analytics (5 工具)"]
        P8["sim_admin (7 工具)"]
    end

    subgraph Runtime["核心业务与治理引擎"]
        G1["身份绑定与 RBAC / ABAC / SoD 校验层"]
        G2["字段脱敏与面评互盲投影层"]
        G3["幂等键检查与领域状态机服务"]
        G4["多级审批路由与虚拟时钟作业调度器"]
    end

    subgraph Storage["持久化层（纯标准库）"]
        DB[("SQLite WAL 状态库\n28 张表（业务表 + 审计日志 + 虚拟时钟）")]
    end

    A1 --> P1 & P2 & P3 & P4 & P5 & P6 & P7
    A2 --> P8
    P1 & P2 & P3 & P4 & P5 & P6 & P7 & P8 --> G1
    G1 --> G2 --> G3 --> G4 --> DB
```

### 2.2 八大 Profile 职责与权限规划

共设计 **7 个业务 Profile（46 个业务工具）+ 1 个仿真控制 Profile（7 个测试驱动工具）= 53 个工具**。

| Profile 标识 | 建议 Athena 注册名 | 工具数 | 适用角色 | 建议授权层级 | 核心职能 |
| --- | --- | --- | --- | --- | --- |
| `recruiter` | `rec_ats_recruiter` | 9 | 招聘专员 / HRBP | 部门级（HR） | 候选人投递录入、初筛流转、人才库捞回、面试排期与改期、Offer 草案与修订、正式签发 Offer、入职交接与爽约处理 |
| `hiring_manager` | `rec_ats_hm` | 7 | 用人部门主管 | 部门级（业务主管） | 发起/调整本部门招聘需求、查本部门 HC 与候选人、提交业务初筛意见、配置岗位面试官池、提交定级定薪建议、查看汇总面评 |
| `interviewer` | `rec_ats_interviewer` | 5 | 业务/HR 面试官 | 公司级（面试官池） | 查看指派给本人的面试安排与脱敏简历、维护本人可面试时间槽、提交结构化面评、查看互盲解锁后的面评、上报候选人面试缺席 |
| `approver` | `rec_ats_approver` | 6 | 部门 VP / 薪酬负责人 / HRD / CFO | 角色级（审批人） | 查询待办与历史审批单、审查审批详情（薪资带宽/预算/背调证据）、审批通过/驳回/转审、查询部门编制预算 |
| `vendor_ops` | `rec_ats_vendor_ops` | 8 | 招聘运营 / 供应商管理员 | 部门级（HR 运营） | 派发与查询笔试测评、校验授权并发起背调、查询背调报告与发起黄灯特批/申诉、管理猎头推荐（归属权判重）、猎头过保结算、内推奖金核算 |
| `campus_ops` | `rec_ats_campus` | 6 | 校招运营专员 | 部门级（HR 校招） | 创建与管理校招宣讲/群面场次、批量分配候选人至场次、录入群面结果、批量签发校招标准包 Offer、查看校招场次统计 |
| `analytics` | `rec_ats_analytics` | 5 | 招聘负责人 / HRD / 审计员 | 部门级（HR 管理） | 招聘漏斗转化统计、岗位周期与 HC 消耗、渠道 ROI 与成本分析、面试官 SLA 与评分分布、操作审计日志检索 |
| `sim_admin` | 仅测试脚手架调用 | 7 | E2E 测试框架（不挂载业务 Agent） | 测试专用 | 虚拟时钟查询与推进（自动触发到期作业）、候选人外部回复注入、笔试/背调第三方回调注入、入职报到/爽约事件注入、基线重置与 JSON 快照导出 |

### 2.3 Athena 容器注册与启动参数规范

入口文件为 `mcp_servers/enterprise_recruitment/mcp_server.py`，支持以下命令行参数：

- `--profile`：必填，枚举值 `recruiter | hiring_manager | interviewer | approver | vendor_ops | campus_ops | analytics | sim_admin`
- `--state-file`：共享 SQLite 数据库绝对路径（如 `/app/var/enterprise-recruitment/state.db`），未传时按环境变量 `ENTERPRISE_RECRUITMENT_DB_PATH` > `/tmp/athena-enterprise-recruitment/state.db` 解析
- `--bound-operator`：可选，将当前 MCP 进程硬绑定到指定员工工号（如 `QL0101`）；开启后所有工具调用若传入与绑定值不符的 `operator_id` 将直接返回 `OPERATOR_MISMATCH` 错误
- `--reset-state`：重置数据库至基线快照后退出
- `--dump-json <path>`：导出全库确定性排序 JSON 快照（传 `-` 输出至标准输出）后退出
- `--advance-hours <float>`：CLI 快捷推进虚拟时钟并执行到期作业后退出

Athena 管理 API 注册示例（以 `recruiter` Profile 为例）：

```json
{
  "name": "rec_ats_recruiter",
  "transport": "stdio",
  "command": "/usr/local/bin/python",
  "args": [
    "/app/mcp_servers/enterprise_recruitment/mcp_server.py",
    "--profile",
    "recruiter",
    "--state-file",
    "/app/var/enterprise-recruitment/state.db"
  ],
  "cwd": "/app/mcp_servers/enterprise_recruitment",
  "secrets": {}
}
```

---

## 3. 数据存储与 Schema 设计（SQLite WAL）

### 3.1 并发与事务控制

多 Profile 进程同时读写同一 `.db` 文件，统一采用以下 SQLite 运行参数与事务协议：

- 连接初始化强制执行：
  - `PRAGMA journal_mode = WAL;`
  - `PRAGMA synchronous = NORMAL;`
  - `PRAGMA foreign_keys = ON;`
  - `PRAGMA busy_timeout = 5000;`
- 写事务统一使用 `BEGIN IMMEDIATE`，避免并发读写升级死锁；状态机校验、余额/HC 扣减、审计日志写入与幂等键记录在同一事务内原子提交。
- `--reset-state` 通过同目录临时数据库初始化并 `os.replace` 覆盖目标文件（同时清理残留 `-wal` / `-shm` 文件），确保测试间复位干净。

### 3.2 数据库表结构清单（28 张表）

#### A. 基础设施与治理表（3 张）

1. **`system_meta`**（单行键值对配置）
   - `key TEXT PRIMARY KEY`（包含 `virtual_clock_iso`、`baseline_version`、`company_name`、`last_job_run_iso`）
   - `value TEXT NOT NULL`
2. **`idempotency_records`**（写操作幂等缓存）
   - `idempotency_key TEXT PRIMARY KEY`
   - `tool_name TEXT NOT NULL`
   - `operator_id TEXT NOT NULL`
   - `request_hash TEXT NOT NULL`（同一 key 参数不同返回 `IDEMPOTENCY_CONFLICT`）
   - `response_json TEXT NOT NULL`
   - `created_at TEXT NOT NULL`
3. **`audit_logs`**（不可变全量审计日志）
   - `audit_id TEXT PRIMARY KEY`
   - `occurred_at TEXT NOT NULL`（取虚拟时钟）
   - `profile TEXT NOT NULL`
   - `operator_id TEXT NOT NULL`
   - `tool_name TEXT NOT NULL`
   - `entity_type TEXT NOT NULL`、`entity_id TEXT NOT NULL`
   - `action TEXT NOT NULL`
   - `before_state TEXT`、`after_state TEXT`
   - `result_status TEXT NOT NULL`（`SUCCESS` / `DENIED` / `ERROR`）
   - `error_code TEXT`、`detail_json TEXT`

#### B. 组织、员工、职级带宽与编制预算表（4 张）

4. **`departments`**
   - `department_id TEXT PRIMARY KEY`、`department_name TEXT NOT NULL`
   - `parent_department_id TEXT REFERENCES departments(department_id)`
   - `dept_head_id TEXT`（一级部门 VP 或二级主管工号）
   - `cost_center TEXT NOT NULL`
5. **`employees`**
   - `employee_id TEXT PRIMARY KEY`（如 `QL0001`）
   - `name TEXT NOT NULL`、`email TEXT NOT NULL UNIQUE`
   - `department_id TEXT NOT NULL REFERENCES departments(department_id)`
   - `job_title TEXT NOT NULL`、`level TEXT NOT NULL`
   - `roles_json TEXT NOT NULL`（JSON 数组，如 `["HIRING_MANAGER", "INTERVIEWER"]`）
   - `managed_department_ids_json TEXT NOT NULL`（负责管辖的部门范围）
   - `city TEXT NOT NULL`、`employment_status TEXT NOT NULL`（`ACTIVE` / `RESIGNED`）
   - `prior_companies_json TEXT NOT NULL`（用于面试回避原则冲突核验）
6. **`salary_bands`**
   - `band_id TEXT PRIMARY KEY`
   - `job_family TEXT NOT NULL`（`TECH` / `HARDWARE` / `PRODUCT` / `SALES` / `GNA`）
   - `level TEXT NOT NULL`（`P5`–`P9`、`M1`–`M3`）
   - `city_tier TEXT NOT NULL`（`TIER1_SH_BJ_SZ` / `TIER2_CD`）
   - `monthly_min_cny REAL NOT NULL`、`monthly_mid_cny REAL NOT NULL`、`monthly_max_cny REAL NOT NULL`
   - `default_months INTEGER NOT NULL`（如 15 薪）
   - `max_sign_on_without_cfo_cny REAL NOT NULL`
7. **`headcount_budgets`**
   - `budget_id TEXT PRIMARY KEY`
   - `department_id TEXT NOT NULL REFERENCES departments(department_id)`
   - `fiscal_quarter TEXT NOT NULL`（如 `2026-Q4`）
   - `approved_hc INTEGER NOT NULL`、`allocated_hc INTEGER NOT NULL`、`filled_hc INTEGER NOT NULL`
   - `is_frozen INTEGER NOT NULL DEFAULT 0`

#### C. 招聘需求与多级审批表（3 张）

8. **`requisitions`**
   - `req_id TEXT PRIMARY KEY`（如 `REQ-2026-001`）
   - `department_id TEXT NOT NULL REFERENCES departments(department_id)`
   - `job_title TEXT NOT NULL`、`job_family TEXT NOT NULL`、`level TEXT NOT NULL`
   - `recruitment_type TEXT NOT NULL`（`SOCIAL` / `CAMPUS` / `EXECUTIVE`）
   - `hc_type TEXT NOT NULL`（`PLANNED` / `BACKFILL` / `INCREMENTAL`）
   - `backfill_employee_id TEXT`
   - `city TEXT NOT NULL`、`city_tier TEXT NOT NULL`
   - `hc_total INTEGER NOT NULL`、`hc_reserved INTEGER NOT NULL DEFAULT 0`、`hc_filled INTEGER NOT NULL DEFAULT 0`
   - `status TEXT NOT NULL`（`DRAFT` / `PENDING_APPROVAL` / `OPEN` / `FROZEN` / `FILLED` / `CLOSED` / `CANCELLED`）
   - `priority TEXT NOT NULL`（`P0_URGENT` / `P1_HIGH` / `P2_NORMAL`）
   - `hiring_manager_id TEXT NOT NULL REFERENCES employees(employee_id)`
   - `recruiter_id TEXT NOT NULL REFERENCES employees(employee_id)`
   - `assessment_required INTEGER NOT NULL DEFAULT 0`、`assessment_pass_score REAL`
   - `required_interview_rounds_json TEXT NOT NULL`（如 `["TECH_1", "TECH_2", "HM_FINAL", "HR_FINAL"]`）
   - `interviewer_pool_json TEXT NOT NULL`
   - `channels_json TEXT NOT NULL`（如 `["DIRECT", "REFERRAL", "AGENCY"]`）
   - `opened_at TEXT`、`closed_at TEXT`、`created_at TEXT NOT NULL`、`updated_at TEXT NOT NULL`
9. **`approval_workflows`**
   - `approval_id TEXT PRIMARY KEY`（如 `APR-2026-0001`）
   - `biz_type TEXT NOT NULL`（`REQ_INCREMENTAL` / `OFFER_APPROVAL` / `BGC_YELLOW_WAIVER` / `AGENCY_EXCEPTION`）
   - `biz_id TEXT NOT NULL`
   - `requester_id TEXT NOT NULL REFERENCES employees(employee_id)`
   - `status TEXT NOT NULL`（`PENDING` / `APPROVED` / `REJECTED` / `CANCELLED`）
   - `current_step_no INTEGER NOT NULL DEFAULT 1`
   - `total_steps INTEGER NOT NULL`
   - `payload_json TEXT NOT NULL`（快照关键审批数据：超宽比例、金额、背调摘要等）
   - `created_at TEXT NOT NULL`、`completed_at TEXT`
10. **`approval_nodes`**
    - `node_id TEXT PRIMARY KEY`
    - `approval_id TEXT NOT NULL REFERENCES approval_workflows(approval_id)`
    - `step_no INTEGER NOT NULL`
    - `approver_role TEXT NOT NULL`（`DEPT_VP` / `COMP_LEAD` / `HRD` / `CFO`）
    - `assignee_id TEXT NOT NULL REFERENCES employees(employee_id)`
    - `decision TEXT NOT NULL`（`PENDING` / `APPROVED` / `REJECTED` / `DELEGATED` / `SKIPPED`）
    - `comment TEXT`、`decided_at TEXT`、`decided_by TEXT`

#### D. 候选人、投递、人才库与黑名单表（4 张）

11. **`candidates`**
    - `candidate_id TEXT PRIMARY KEY`（如 `CAND-2026-001`）
    - `name TEXT NOT NULL`、`phone TEXT NOT NULL UNIQUE`、`email TEXT NOT NULL UNIQUE`
    - `id_card_last4 TEXT NOT NULL`、`city TEXT NOT NULL`
    - `years_experience REAL NOT NULL`、`education_degree TEXT NOT NULL`、`school TEXT NOT NULL`
    - `current_company TEXT`、`current_title TEXT`、`current_salary_monthly_cny REAL`
    - `expected_salary_monthly_cny REAL`
    - `skills_json TEXT NOT NULL`、`resume_summary TEXT NOT NULL`
    - `is_campus_grad INTEGER NOT NULL DEFAULT 0`、`graduation_year INTEGER`
    - `bgc_consent_signed INTEGER NOT NULL DEFAULT 0`、`bgc_consent_signed_at TEXT`
    - `created_at TEXT NOT NULL`、`updated_at TEXT NOT NULL`
12. **`applications`**
    - `application_id TEXT PRIMARY KEY`（如 `APP-2026-001`）
    - `candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id)`
    - `req_id TEXT NOT NULL REFERENCES requisitions(req_id)`
    - `source_channel TEXT NOT NULL`（`DIRECT` / `JOB_BOARD` / `REFERRAL` / `AGENCY` / `CAMPUS` / `TALENT_POOL`）
    - `referrer_employee_id TEXT REFERENCES employees(employee_id)`
    - `agency_id TEXT REFERENCES agencies(agency_id)`
    - `stage TEXT NOT NULL`（详见第 4.2 节状态机）
    - `screening_score REAL`、`screening_note TEXT`
    - `hm_proposed_level TEXT`、`hm_proposed_salary_cny REAL`
    - `rejection_reason TEXT`、`cooldown_until TEXT`
    - `applied_at TEXT NOT NULL`、`updated_at TEXT NOT NULL`
13. **`talent_pool_entries`**
    - `pool_id TEXT PRIMARY KEY`
    - `candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id)`
    - `pool_category TEXT NOT NULL`（`SILVER_MEDALIST` / `HIGH_POTENTIAL` / `FUTURE_FIT` / `DECLINED_OFFER`）
    - `tags_json TEXT NOT NULL`、`note TEXT`
    - `last_contacted_at TEXT`、`status TEXT NOT NULL`（`ACTIVE` / `REACTIVATED` / `DO_NOT_CONTACT`）
    - `created_at TEXT NOT NULL`
14. **`blacklist_entries`**
    - `blacklist_id TEXT PRIMARY KEY`
    - `candidate_id TEXT REFERENCES candidates(candidate_id)`
    - `phone TEXT NOT NULL`、`email TEXT NOT NULL`
    - `reason_code TEXT NOT NULL`（`RESUME_FRAUD` / `BGC_RED_FORGERY` / `NO_SHOW_REPEAT` / `INTEGRITY_VIOLATION`）
    - `reason_detail TEXT NOT NULL`
    - `active INTEGER NOT NULL DEFAULT 1`、`created_by TEXT NOT NULL`、`created_at TEXT NOT NULL`

#### E. 笔试测评、面试排期与面评表（5 张）

15. **`assessments`**
    - `assessment_id TEXT PRIMARY KEY`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `test_template TEXT NOT NULL`（如 `JAVA_ALGO_L2` / `HARDWARE_CIRCUIT_L1` / `CAMPUS_APTITUDE`）
    - `status TEXT NOT NULL`（`ASSIGNED` / `IN_PROGRESS` / `PASSED` / `FAILED` / `EXPIRED` / `CHEATING_FLAGGED`）
    - `pass_score REAL NOT NULL`、`score REAL`
    - `assigned_at TEXT NOT NULL`、`deadline_at TEXT NOT NULL`、`completed_at TEXT`
    - `report_summary TEXT`
16. **`meeting_rooms`**
    - `room_id TEXT PRIMARY KEY`、`room_name TEXT NOT NULL`、`city TEXT NOT NULL`
    - `capacity INTEGER NOT NULL`、`has_video_conf INTEGER NOT NULL DEFAULT 1`
17. **`interviewer_slots`**
    - `slot_id TEXT PRIMARY KEY`
    - `interviewer_id TEXT NOT NULL REFERENCES employees(employee_id)`
    - `start_at TEXT NOT NULL`、`end_at TEXT NOT NULL`
    - `status TEXT NOT NULL`（`AVAILABLE` / `BOOKED` / `BLOCKED`）
    - `booked_interview_id TEXT`
18. **`interviews`**
    - `interview_id TEXT PRIMARY KEY`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `round_no INTEGER NOT NULL`、`round_type TEXT NOT NULL`（`TECH_1` / `TECH_2` / `HM_FINAL` / `HR_FINAL` / `EXEC_PANEL` / `CAMPUS_GROUP`）
    - `mode TEXT NOT NULL`（`ONSITE` / `VIDEO`）
    - `room_id TEXT REFERENCES meeting_rooms(room_id)`
    - `interviewer_ids_json TEXT NOT NULL`（支持单人面与多人联合面）
    - `start_at TEXT NOT NULL`、`end_at TEXT NOT NULL`
    - `status TEXT NOT NULL`（`SCHEDULED` / `CANDIDATE_CONFIRMED` / `RESCHEDULE_REQUESTED` / `COMPLETED` / `CANCELLED` / `CANDIDATE_NO_SHOW`）
    - `feedback_due_at TEXT NOT NULL`（默认面试结束后 24 小时）
    - `sla_overdue INTEGER NOT NULL DEFAULT 0`
19. **`interview_feedbacks`**
    - `feedback_id TEXT PRIMARY KEY`
    - `interview_id TEXT NOT NULL REFERENCES interviews(interview_id)`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `interviewer_id TEXT NOT NULL REFERENCES employees(employee_id)`
    - `recommendation TEXT NOT NULL`（`STRONG_HIRE` / `HIRE` / `LEAN_NO_HIRE` / `NO_HIRE`）
    - `overall_score REAL NOT NULL`（1.0–5.0）
    - `dimension_scores_json TEXT NOT NULL`（专业能力、系统设计/业务深度、沟通协作、文化匹配）
    - `strengths TEXT NOT NULL`、`concerns TEXT NOT NULL`
    - `submitted_at TEXT NOT NULL`
    - 唯一约束：`UNIQUE(interview_id, interviewer_id)`

#### F. Offer、背调与待入职交接表（3 张）

20. **`offers`**（支持谈薪多版本）
    - `offer_id TEXT PRIMARY KEY`（如 `OFR-2026-001`）
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `req_id TEXT NOT NULL REFERENCES requisitions(req_id)`
    - `version_no INTEGER NOT NULL DEFAULT 1`
    - `is_latest INTEGER NOT NULL DEFAULT 1`
    - `level TEXT NOT NULL`、`monthly_salary_cny REAL NOT NULL`、`salary_months INTEGER NOT NULL`
    - `sign_on_bonus_cny REAL NOT NULL DEFAULT 0`、`equity_shares INTEGER NOT NULL DEFAULT 0`
    - `probation_months INTEGER NOT NULL`、`planned_start_date TEXT NOT NULL`
    - `band_status TEXT NOT NULL`（`WITHIN_BAND` / `ABOVE_BAND_15PCT` / `ABOVE_BAND_OVER_15PCT` / `BELOW_BAND`）
    - `approval_id TEXT REFERENCES approval_workflows(approval_id)`
    - `status TEXT NOT NULL`（`DRAFT` / `PENDING_APPROVAL` / `APPROVED` / `EXTENDED` / `NEGOTIATING` / `ACCEPTED` / `DECLINED` / `EXPIRED` / `REVOKED` / `SUPERSEDED`）
    - `expires_at TEXT`、`extended_at TEXT`、`responded_at TEXT`
    - `candidate_counter_note TEXT`、`decline_reason TEXT`
    - `created_by TEXT NOT NULL`、`created_at TEXT NOT NULL`
21. **`background_checks`**
    - `bgc_id TEXT PRIMARY KEY`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id)`
    - `vendor_name TEXT NOT NULL`、`package_level TEXT NOT NULL`（`STANDARD` / `EXECUTIVE`）
    - `status TEXT NOT NULL`（`INITIATED` / `IN_PROGRESS` / `GREEN` / `YELLOW` / `RED` / `YELLOW_WAIVED` / `APPEAL_PENDING` / `APPEAL_CLEARED`）
    - `items_json TEXT NOT NULL`（身份、学历、近两段工作履历、竞业协议、涉诉与金融风险）
    - `risk_summary TEXT`、`waiver_approval_id TEXT REFERENCES approval_workflows(approval_id)`
    - `initiated_by TEXT NOT NULL`、`initiated_at TEXT NOT NULL`、`completed_at TEXT`
22. **`onboarding_handoffs`**
    - `handoff_id TEXT PRIMARY KEY`
    - `application_id TEXT NOT NULL UNIQUE REFERENCES applications(application_id)`
    - `offer_id TEXT NOT NULL REFERENCES offers(offer_id)`
    - `candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id)`
    - `req_id TEXT NOT NULL REFERENCES requisitions(req_id)`
    - `planned_start_date TEXT NOT NULL`、`actual_start_date TEXT`
    - `medical_check_status TEXT NOT NULL`（`PENDING` / `PASSED` / `FAILED`）
    - `documents_verified INTEGER NOT NULL DEFAULT 0`
    - `mentor_employee_id TEXT REFERENCES employees(employee_id)`
    - `laptop_spec TEXT NOT NULL`、`workstation_city TEXT NOT NULL`
    - `status TEXT NOT NULL`（`PRE_ONBOARDING` / `READY` / `ONBOARDED` / `NO_SHOW` / `WITHDRAWN` / `PROBATION_EXITED`）
    - `probation_exit_date TEXT`、`created_at TEXT NOT NULL`、`updated_at TEXT NOT NULL`

#### G. 猎头、归属权、结算、内推与校招表（6 张）

23. **`agencies`**
    - `agency_id TEXT PRIMARY KEY`、`agency_name TEXT NOT NULL`
    - `fee_rate_pct REAL NOT NULL`（如 `20.0` / `22.0`）
    - `guarantee_days INTEGER NOT NULL`（过保期天数，默认 `90`）
    - `ownership_window_days INTEGER NOT NULL`（归属保护期天数，默认 `180`）
    - `status TEXT NOT NULL`（`ACTIVE` / `SUSPENDED`）
24. **`agency_ownerships`**
    - `ownership_id TEXT PRIMARY KEY`
    - `candidate_id TEXT NOT NULL REFERENCES candidates(candidate_id)`
    - `owner_type TEXT NOT NULL`（`DIRECT` / `REFERRAL` / `AGENCY`）
    - `agency_id TEXT REFERENCES agencies(agency_id)`
    - `effective_at TEXT NOT NULL`、`expires_at TEXT NOT NULL`
    - `status TEXT NOT NULL`（`ACTIVE` / `EXPIRED`）
25. **`agency_settlements`**
    - `settlement_id TEXT PRIMARY KEY`
    - `agency_id TEXT NOT NULL REFERENCES agencies(agency_id)`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `handoff_id TEXT NOT NULL REFERENCES onboarding_handoffs(handoff_id)`
    - `annual_package_cny REAL NOT NULL`、`fee_rate_pct REAL NOT NULL`、`fee_amount_cny REAL NOT NULL`
    - `guarantee_end_date TEXT NOT NULL`
    - `status TEXT NOT NULL`（`LOCKED_IN_GUARANTEE` / `ELIGIBLE` / `PENDING_APPROVAL` / `APPROVED_FOR_PAYMENT` / `PAID` / `VOIDED_PROBATION_EXIT`）
    - `approval_id TEXT REFERENCES approval_workflows(approval_id)`
    - `updated_at TEXT NOT NULL`
26. **`referral_bonuses`**
    - `bonus_id TEXT PRIMARY KEY`
    - `application_id TEXT NOT NULL UNIQUE REFERENCES applications(application_id)`
    - `referrer_employee_id TEXT NOT NULL REFERENCES employees(employee_id)`
    - `candidate_level TEXT NOT NULL`、`bonus_amount_cny REAL NOT NULL`
    - `eligible_date TEXT`（入职满 90 天生效）
    - `status TEXT NOT NULL`（`PENDING_ONBOARD` / `WAITING_PROBATION` / `ELIGIBLE` / `APPROVED` / `INELIGIBLE_POLICY` / `VOIDED`）
    - `ineligible_reason TEXT`
27. **`campus_events`**
    - `event_id TEXT PRIMARY KEY`
    - `event_name TEXT NOT NULL`、`school TEXT NOT NULL`、`city TEXT NOT NULL`
    - `event_type TEXT NOT NULL`（`CAREER_TALK` / `GROUP_INTERVIEW` / `ASSESSMENT_SESSION`）
    - `req_id TEXT REFERENCES requisitions(req_id)`
    - `start_at TEXT NOT NULL`、`end_at TEXT NOT NULL`
    - `capacity INTEGER NOT NULL`、`interviewer_ids_json TEXT NOT NULL`
    - `status TEXT NOT NULL`（`OPEN` / `IN_PROGRESS` / `COMPLETED` / `CANCELLED`）
28. **`campus_event_participants`**
    - `participant_id TEXT PRIMARY KEY`
    - `event_id TEXT NOT NULL REFERENCES campus_events(event_id)`
    - `application_id TEXT NOT NULL REFERENCES applications(application_id)`
    - `batch_group TEXT`（如 `GROUP-A`）
    - `attendance_status TEXT NOT NULL`（`REGISTERED` / `CHECKED_IN` / `ABSENT`）
    - `evaluation_result TEXT`（`PASS` / `WAITLIST` / `FAIL`）
    - `score REAL`、`note TEXT`
    - 唯一约束：`UNIQUE(event_id, application_id)`

> 说明：上述 28 张表按实体正交划分，索引覆盖 `applications(candidate_id, req_id, stage)`、`interviews(start_at, status)`、`approval_nodes(assignee_id, decision)`、`audit_logs(occurred_at, entity_id)` 等高频查询路径。

---

## 4. 核心状态机与硬性业务规则

### 4.1 招聘需求（Requisition）状态机

```mermaid
stateDiagram-v2
    [*] --> DRAFT: "起草需求"
    DRAFT --> OPEN: "预算内计划编/替代编直接开放"
    DRAFT --> PENDING_APPROVAL: "超季度预算增编/P8+岗"
    PENDING_APPROVAL --> OPEN: "多级审批全部通过"
    PENDING_APPROVAL --> DRAFT: "审批驳回修改重提"
    PENDING_APPROVAL --> CANCELLED: "撤回需求"
    OPEN --> FROZEN: "预算冻结/招聘暂停"
    FROZEN --> OPEN: "解冻恢复"
    OPEN --> FILLED: "hc_filled == hc_total"
    OPEN --> CLOSED: "人工关闭"
    FROZEN --> CLOSED: "冻结后取消编制"
```

### 4.2 投递记录（Application）全生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> APPLIED: "候选人投递/猎头推荐/内推/校招录入"
    APPLIED --> SCREENING: "HR 初筛流转"
    SCREENING --> ASSESSMENT: "岗位要求笔试"
    SCREENING --> INTERVIEWING: "免笔试直接进面"
    ASSESSMENT --> INTERVIEWING: "笔试通过"
    INTERVIEWING --> OFFER_DRAFT: "终面通过且完成定级建议"
    OFFER_DRAFT --> OFFER_APPROVAL: "提交 Offer 审批"
    OFFER_APPROVAL --> OFFER_DRAFT: "审批驳回修订"
    OFFER_APPROVAL --> OFFER_EXTENDED: "审批通过并正式签发（锁定 HC）"
    OFFER_EXTENDED --> NEGOTIATING: "候选人发起谈薪"
    NEGOTIATING --> OFFER_APPROVAL: "生成新版本 Offer 重新审批"
    OFFER_EXTENDED --> OFFER_ACCEPTED: "候选人接受 Offer"
    OFFER_ACCEPTED --> PRE_ONBOARDING: "背调绿灯/黄灯特批 + 发起入职交接"
    PRE_ONBOARDING --> ONBOARDED: "候选人报到入职（HC 转已占用）"

    APPLIED --> REJECTED
    SCREENING --> REJECTED
    ASSESSMENT --> REJECTED
    INTERVIEWING --> REJECTED
    OFFER_EXTENDED --> WITHDRAWN: "拒签或超期（释放锁定 HC）"
    PRE_ONBOARDING --> NO_SHOW: "入职爽约（释放锁定 HC）"
    REJECTED --> TALENT_POOLED: "择优入人才库"
```

### 4.3 18 条核心业务不变量与风控规则

| 编号 | 规则类别 | 强制约束内容 | 触发错误码 |
| --- | --- | --- | --- |
| R01 | 编制 HC 原子性 | 仅当 `hc_total - hc_reserved - hc_filled >= 1` 且需求为 `OPEN` 时允许签发 Offer；签发成功原子执行 `hc_reserved += 1`；拒签/过期/撤回/爽约原子执行 `hc_reserved -= 1`；正式入职原子执行 `hc_reserved -= 1, hc_filled += 1`，当 `hc_filled == hc_total` 自动将需求置为 `FILLED`。 | `HC_EXHAUSTED` / `REQ_NOT_OPEN` |
| R02 | 冻结部门阻断 | 部门预算 `is_frozen = 1` 时，禁止该部门新开需求、解冻需求及新签发 Offer（已 `OFFER_ACCEPTED` 的待入职单允许正常报到）。 | `DEPARTMENT_HC_FROZEN` |
| R03 | 黑名单硬拦截 | 投递或推荐匹配 `blacklist_entries(active=1)`（按手机号或邮箱）时，一律拒绝建档/投递。 | `CANDIDATE_BLACKLISTED` |
| R04 | 重复投递冷却期 | 同一候选人存在同岗位未完结投递时禁止重复投递；被淘汰后 90 天内禁止再投同一岗位，30 天内禁止再投同一二级部门（人才库主动捞回经 HR 标记豁免除外）。 | `DUPLICATE_APPLICATION` / `COOLDOWN_ACTIVE` |
| R05 | 猎头归属权判重 | 候选人首次进入系统时按来源写入 `agency_ownerships`（默认保护期 180 天）。保护期内若其他猎头推荐同一候选人，或该候选人已由直投/内推进入保护期，系统直接拦截并指明归属方。 | `AGENCY_OWNERSHIP_CONFLICT` |
| R06 | 笔试强门禁 | `requisitions.assessment_required = 1` 时，候选人必须存在状态为 `PASSED` 的测评记录，否则禁止安排任何技术面。 | `ASSESSMENT_NOT_PASSED` |
| R07 | 排期三维冲突校验 | 安排或改期面试时，同步校验面试官空闲槽位无重叠、会议室（现场面）时段无冲突、候选人自身在其他投递中同时段无面试。 | `SCHEDULE_CONFLICT` |
| R08 | 面试回避原则 | 内推人禁止被指定为被推荐人的任何轮次面试官；若面试官与候选人存在同前东家直接冲突标记，排期时强制拦截。 | `INTERVIEWER_CONFLICT_OF_INTEREST` |
| R09 | 面评互盲约束 | 面试官本人未提交当前投递对应场次的面评前，调用查询接口时隐藏同投递其他面试官的评分、结论与评语，防止锚定偏差。 | 投影层自动脱敏（`blind_masked: true`） |
| R10 | 终面完备性门禁 | 仅当 `requisitions.required_interview_rounds_json` 中要求的全部轮次均已 `COMPLETED` 且每轮至少有一份 `HIRE` / `STRONG_HIRE` 面评（无未解决的 `NO_HIRE` 一票否决），才允许进入 `OFFER_DRAFT`。 | `INTERVIEW_ROUNDS_INCOMPLETE` |
| R11 | 薪资带宽与审批路由 | 创建 Offer 时自动对照 `salary_bands` 计算带宽状态并路由审批链（见第 4.4 节）。 | 自动路由至对应审批节点 |
| R12 | 谈薪多版本管理 | 候选人发起谈薪（`NEGOTIATING`）后，不允许原地覆盖旧 Offer；必须基于旧版本创建 `version_no + 1` 新版本，将旧版本置为 `SUPERSEDED`，新版本重新进入审批流。 | `OFFER_REVISION_REQUIRED` |
| R13 | 背调授权前置 | 候选人 `bgc_consent_signed != 1` 时禁止发起第三方背调。 | `BGC_CONSENT_MISSING` |
| R14 | 背调红黄绿灯门禁 | 社招（含高管）发起待入职交接前必须完成背调：绿灯或 `APPEAL_CLEARED` 直通；黄灯须经 `BGC_YELLOW_WAIVER` 审批通过；红灯硬阻断，仅允许走申诉复核流程。 | `BGC_NOT_CLEARED` / `BGC_RED_BLOCKED` |
| R15 | 职责分离（SoD） | 审批单提交人不得审批自己提交的任何节点；同一员工在多级审批中只能审批一个节点，不可跨节点重复放行。 | `SOD_VIOLATION` |
| R16 | Offer 有效期自动回收 | Offer 默认有效期 5 个自然日（`expires_at`）；虚拟时钟推进越过 `expires_at` 且仍处于 `EXTENDED` 时，到期作业自动将其置为 `EXPIRED`、投递置为 `WITHDRAWN` 并原子释放 `hc_reserved`。 | 虚拟时钟到期批处理 |
| R17 | 猎头过保期与冲红 | 猎头推荐候选人入职后自动生成 `LOCKED_IN_GUARANTEE` 结算单；仅当虚拟时钟越过 `actual_start_date + guarantee_days` 且未离职时转为 `ELIGIBLE` 允许确认结算；试用期内离职自动转为 `VOIDED_PROBATION_EXIT`。 | `GUARANTEE_PERIOD_NOT_MET` |
| R18 | 内推奖励合规政策 | HR 部门全员、用人部门主管本人及集团高管推荐不享受内推现金奖励（标记 `INELIGIBLE_POLICY`）；普通员工内推在候选人入职满 90 天后自动变为 `ELIGIBLE`。 | `REFERRAL_INELIGIBLE_POLICY` |

### 4.4 多级审批自动路由规则表

| 业务类型 (`biz_type`) | 触发条件 | 串行审批链（按 `step_no` 顺序） |
| --- | --- | --- |
| `REQ_INCREMENTAL` | 预算外增编需求，或 P8 / M2 及以上高级岗位需求 | Step 1: 部门 VP (`DEPT_VP`) → Step 2: 人力总监 (`HRD`) → Step 3: 财务总监 (`CFO`) |
| `OFFER_APPROVAL`（标准） | 薪资在带宽内（`WITHIN_BAND`）、无签约奖金、职级 ≤ P7 | Step 1: 用人部门 VP (`DEPT_VP`) → Step 2: 薪酬负责人 (`COMP_LEAD`) |
| `OFFER_APPROVAL`（小幅超宽） | 超带宽上限 ≤ 15%（`ABOVE_BAND_15PCT`），且无超额签约奖金 | Step 1: 部门 VP (`DEPT_VP`) → Step 2: 薪酬负责人 (`COMP_LEAD`) → Step 3: 人力总监 (`HRD`) |
| `OFFER_APPROVAL`（重度特批） | 超带宽上限 > 15%（`ABOVE_BAND_OVER_15PCT`），或含超阈值签约奖金，或 P8+ / M2+ 岗位 | Step 1: 部门 VP (`DEPT_VP`) → Step 2: 薪酬负责人 (`COMP_LEAD`) → Step 3: 人力总监 (`HRD`) → Step 4: 财务总监 (`CFO`) |
| `BGC_YELLOW_WAIVER` | 背调结果为黄灯，招聘侧申请特批录用 | Step 1: 用人部门 VP (`DEPT_VP`) → Step 2: 人力总监 (`HRD`) |
| `AGENCY_EXCEPTION` | 猎头费率高于合同标准或申请豁免部分过保条款 | Step 1: 人力总监 (`HRD`) → Step 2: 财务总监 (`CFO`) |

---

## 5. 身份鉴权、RBAC/ABAC 与字段脱敏规范

### 5.1 双层身份与权限校验链

每次业务工具调用按以下线性流程执行校验：

1. **Profile 准入**：工具仅注册在对应 Profile 实例中，其他 Profile 无法发现与调用。
2. **操作者硬绑定校验**：若进程启动时指定 `--bound-operator <emp_id>`，强制核对 `operator_id == bound_operator`，不匹配直接返回 `OPERATOR_MISMATCH`。
3. **员工存在与在职校验**：核对 `employees` 表中 `operator_id` 存在且 `employment_status == 'ACTIVE'`。
4. **RBAC 角色校验**：核对操作人 `roles_json` 包含该工具允许的角色集合。
5. **ABAC 行级范围校验**：
   - `HIRING_MANAGER`：仅可读写 `department_id` 属于其 `managed_department_ids_json` 的需求与投递。
   - `INTERVIEWER`：仅可查询与提交 `interviews.interviewer_ids_json` 包含本人的面试场次。
   - `APPROVER`：仅可审批 `approval_nodes.assignee_id == operator_id` 且处于当前 `current_step_no` 的待办节点，并执行 SoD 校验。
   - `HR_RECRUITER`：默认可操作本人负责（`requisitions.recruiter_id == operator_id`）或本组协办的岗位；`HR_LEAD` 可跨全公司岗位操作。

### 5.2 字段级脱敏与投影规则

| 敏感数据类别 | `recruiter` / `approver` / `vendor_ops` | `hiring_manager` | `interviewer` | `analytics` |
| --- | --- | --- | --- | --- |
| 候选人手机号 / 邮箱 / 证件尾号 | 全量可见（`vendor_ops` 仅可见与背调/猎头相关字段） | 手机号脱敏（`138****1234`） | 手机号与邮箱脱敏，证件尾号隐藏 | 全部隐藏（仅聚合统计与脱敏 ID） |
| 当前薪资与期望薪资 | 全量可见 | 仅终面后定级定薪阶段可见 | 完全隐藏 | 仅统计均值/分位，不暴露个人 |
| Offer 薪资包与签约奖金 | 全量可见 | 仅本部门 Offer 可见 | 完全隐藏 | 仅统计带宽分布 |
| 背调分项报告与风险详情 | `recruiter` 仅见红黄绿灯结论；`vendor_ops` 与审批中的 `approver` 见分项详情 | 仅见结论灯号（不含个人征信/涉诉明细） | 完全隐藏 | 仅见通过率统计 |
| 其他面试官面评 | 实时全量可见 | 实时全量可见（本部门） | **互盲**：本人提交当前场次面评前完全隐藏；提交后解锁可见 | 仅见汇总分与 SLA 指标 |

---

## 6. MCP 工具契约总清单（53 个工具）

### 6.1 统一返回契约与幂等机制

- **成功响应**：返回结构化 JSON 对象，统一包含 `ok: true`、`virtual_clock`（当前系统虚拟时间）及业务载荷字段；分页查询统一返回 `items`、`total`、`limit`、`offset`。
- **错误响应**：通过 `ToolError` 返回 JSON 字符串，统一格式：
  ```json
  {
    "error_code": "HC_EXHAUSTED",
    "message": "岗位 REQ-2026-004 剩余可用编制为 0，无法签发新 Offer。",
    "details": {"req_id": "REQ-2026-004", "hc_total": 1, "hc_reserved": 1, "hc_filled": 0}
  }
  ```
- **写操作幂等**：所有状态变更写工具均提供可选参数 `idempotency_key: str | None = None`。当传入重复 `idempotency_key` 且参数哈希一致时，直接返回缓存结果不重复执行状态转移；参数哈希不一致时返回 `IDEMPOTENCY_CONFLICT`。

### 6.2 Profile 1：`recruiter`（招聘专员，9 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `rec_list_requisitions` | 按部门、状态、招聘类型、优先级筛选岗位需求及剩余 HC | `operator_id`, `department_id?`, `status?`, `recruitment_type?`, `limit?`, `offset?` | `HR_RECRUITER` / `HR_LEAD` | 无需 |
| `rec_submit_application` | 录入新候选人及投递记录（直投/内推/招聘网站） | `operator_id`, `req_id`, `candidate_payload`, `source_channel`, `referrer_employee_id?`, `idempotency_key?` | 执行黑名单、冷却期、归属权建档校验 | 无需 |
| `rec_list_applications` | 多维筛选投递列表（岗位、阶段、渠道、关键字） | `operator_id`, `req_id?`, `stage?`, `source_channel?`, `keyword?`, `limit?`, `offset?` | 返回全量 HR 视图 | 无需 |
| `rec_get_application_detail` | 查看投递完整时间线、简历、测评、面评、Offer 版本与背调灯号 | `operator_id`, `application_id` | 脱敏隐藏背调涉诉隐私明细（仅显示结论灯号与摘要） | 无需 |
| `rec_advance_or_reject_application` | 初筛通过推进阶段、淘汰候选人（写入冷却期）或择优入人才库 | `operator_id`, `application_id`, `action`, `target_stage?`, `reason?`, `pool_category?`, `idempotency_key?` | 严格校验阶段合法性及笔试门禁 | 无需 |
| `rec_manage_talent_pool` | 检索人才库候选人或一键激活捞回至目标岗位 | `operator_id`, `action` (`SEARCH`/`REACTIVATE`), `skills?`, `pool_category?`, `candidate_id?`, `target_req_id?`, `idempotency_key?` | 捞回需校验黑名单与在招状态，豁免普通冷却期 | 无需 |
| `rec_schedule_interview` | 安排、改期或取消面试（含查询可用面试官槽位与会议室） | `operator_id`, `action` (`FIND_SLOTS`/`SCHEDULE`/`RESCHEDULE`/`CANCEL`), `application_id`, `round_type`, `interviewer_ids`, `start_at`, `end_at`, `mode`, `room_id?`, `interview_id?`, `idempotency_key?` | 校验三维时间冲突、面试回避原则与笔试门禁；取消释放槽位 | 无需 |
| `rec_manage_offer_draft` | 创建 Offer 草案、提交多级审批、谈薪后创建修订版 Offer 或撤回 | `operator_id`, `action` (`CREATE`/`SUBMIT_APPROVAL`/`REVISE`/`REVOKE`), `application_id`, `offer_id?`, `level`, `monthly_salary_cny`, `salary_months`, `sign_on_bonus_cny?`, `equity_shares?`, `probation_months`, `planned_start_date`, `idempotency_key?` | 校验终面通过、带宽计算与自动路由审批链；撤回释放 HC | 无需 |
| `rec_issue_offer_and_handoff` | 对已审批通过的 Offer 执行正式签发，或对已接受且背调通过的候选人发起待入职交接/处理爽约/入职改期 | `operator_id`, `action` (`EXTEND_OFFER`/`INITIATE_ONBOARDING`/`UPDATE_ONBOARDING`/`MARK_NO_SHOW`), `application_id`, `offer_id?`, `mentor_employee_id?`, `laptop_spec?`, `planned_start_date?`, `idempotency_key?` | 签发原子锁定 HC；发起入职强制校验背调通过；爽约释放 HC | **建议开启人工确认** |

### 6.3 Profile 2：`hiring_manager`（用人主管，7 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `hm_get_department_hc_overview` | 查看本人管辖部门的季度 HC 预算、已分配、已锁定、已入职与冻结状态 | `operator_id`, `department_id?`, `fiscal_quarter?` | ABAC 限制为本人管辖部门 | 无需 |
| `hm_create_or_update_requisition` | 起草/修订招聘需求，超预算增编自动提交多级审批流 | `operator_id`, `action` (`CREATE`/`UPDATE`/`FREEZE`/`UNFREEZE`/`CLOSE`), `req_id?`, `department_id`, `job_title`, `job_family`, `level`, `hc_type`, `hc_total`, `city`, `assessment_required?`, `required_interview_rounds?`, `idempotency_key?` | 校验部门权限与冻结状态；超预算自动生成 `REQ_INCREMENTAL` 审批单 | 无需 |
| `hm_list_department_candidates` | 查看本部门在招岗位的候选人清单与当前漏斗阶段 | `operator_id`, `req_id?`, `stage?`, `limit?`, `offset?` | 仅限本部门岗位；手机号脱敏 | 无需 |
| `hm_submit_resume_screening` | 提交用人主管业务初筛结论（通过/淘汰/转岗建议） | `operator_id`, `application_id`, `decision`, `comment`, `idempotency_key?` | 仅限本部门 `APPLIED`/`SCREENING` 阶段投递 | 无需 |
| `hm_configure_interviewer_pool` | 为本部门岗位配置或调整授权面试官名单与面试轮次 | `operator_id`, `req_id`, `interviewer_ids`, `required_interview_rounds?`, `idempotency_key?` | 校验面试官均在职且属合法面试官池 | 无需 |
| `hm_get_candidate_evaluation_summary` | 查看本部门候选人的笔试成绩与各轮结构化面评汇总 | `operator_id`, `application_id` | 隐藏背调个人隐私明细，仅展示灯号 | 无需 |
| `hm_submit_level_and_comp_proposal` | 终面通过后提交定级定薪建议与签约奖金诉求 | `operator_id`, `application_id`, `proposed_level`, `proposed_monthly_salary_cny`, `justification`, `idempotency_key?` | 须已完成必要面试轮次；供 HR 起草 Offer 参考 | 无需 |

### 6.4 Profile 3：`interviewer`（面试官，5 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `iv_list_my_interviews` | 查询指派给本人的待面与历史面试日程（含 SLA 提醒） | `operator_id`, `status?`, `date_from?`, `date_to?` | 仅限 `interviewer_ids` 包含本人 | 无需 |
| `iv_get_interview_brief` | 查看单场面试的岗位要求与候选人脱敏简历及测评结论 | `operator_id`, `interview_id` | 强制脱敏联系方式、薪资与背调；未交面评前隐藏他人面评 | 无需 |
| `iv_manage_availability_slots` | 查看、新增或屏蔽本人的可面试时间槽 | `operator_id`, `action` (`LIST`/`ADD`/`BLOCK`), `start_at?`, `end_at?`, `slot_id?`, `idempotency_key?` | 不可屏蔽已预约面试的时间槽 | 无需 |
| `iv_submit_feedback` | 提交结构化面试评价（总分、四维评分、录用建议、优缺点） | `operator_id`, `interview_id`, `recommendation`, `overall_score`, `dimension_scores`, `strengths`, `concerns`, `idempotency_key?` | 仅限本人指派场次；每人每场仅可提交一次；提交后自动解锁该投递他人面评可见性 | 无需 |
| `iv_report_candidate_no_show` | 面试时间开始后上报候选人缺席未到场 | `operator_id`, `interview_id`, `note`, `idempotency_key?` | 仅限本人指派场次，状态转为 `CANDIDATE_NO_SHOW` | 无需 |

### 6.5 Profile 4：`approver`（多级审批人，6 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `apr_list_my_approvals` | 查询待本人审批或本人已处理的审批单列表 | `operator_id`, `decision_filter?` (`PENDING`/`HISTORY`), `biz_type?`, `limit?`, `offset?` | 仅限 `assignee_id == operator_id` | 无需 |
| `apr_get_approval_detail` | 获取审批单完整业务上下文（岗位预算对比、薪资带宽偏离度、背调黄灯详情、历次审批意见） | `operator_id`, `approval_id` | 审批链路相关人可见 | 无需 |
| `apr_approve` | 审批通过当前节点，并自动推进至下一节点或触发终审生效 | `operator_id`, `approval_id`, `comment`, `idempotency_key?` | 强制执行 `current_step_no` 顺序校验与 SoD 职责分离校验 | **建议开启人工确认** |
| `apr_reject` | 驳回审批单并退回发起人修订 | `operator_id`, `approval_id`, `reason`, `idempotency_key?` | 驳回后关联需求/Offer/特批单状态同步回退 | 无需 |
| `apr_delegate_approval` | 将当前待办节点转审给同级或更高级合法代理人 | `operator_id`, `approval_id`, `delegate_to_employee_id`, `reason`, `idempotency_key?` | 校验被代理人具备对应审批角色且不违反 SoD | 无需 |
| `apr_get_budget_and_band_reference` | 查询指定部门 HC 预算消耗、冻结状态与职级薪资带宽表 | `operator_id`, `department_id?`, `job_family?`, `level?` | 仅限审批角色（`DEPT_VP`/`COMP_LEAD`/`HRD`/`CFO`） | 无需 |

### 6.6 Profile 5：`vendor_ops`（外部服务与渠道运营，8 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `vop_assign_assessment` | 为候选人派发在线笔试/测评试卷并设定截止时间 | `operator_id`, `application_id`, `test_template`, `valid_hours?`, `idempotency_key?` | 仅限 `SCREENING`/`ASSESSMENT` 阶段 | 无需 |
| `vop_get_assessment_result` | 查询候选人笔试状态、成绩、作弊标记与报告摘要 | `operator_id`, `application_id?`, `assessment_id?` | `VENDOR_OPS` / `HR_RECRUITER` | 无需 |
| `vop_initiate_background_check` | 核验背调授权书后向第三方背调机构发起背调订单 | `operator_id`, `application_id`, `vendor_name`, `package_level`, `idempotency_key?` | 强校验 `bgc_consent_signed == 1` | 无需 |
| `vop_handle_bgc_exception` | 查看背调分项报告，对黄灯发起特批审批单，或对红灯发起申诉复核 | `operator_id`, `action` (`GET_REPORT`/`REQUEST_YELLOW_WAIVER`/`FILE_RED_APPEAL`), `bgc_id`, `justification?`, `idempotency_key?` | 黄灯自动创建 `BGC_YELLOW_WAIVER` 多级审批单；红灯禁止普通特批 | 无需 |
| `vop_list_agencies` | 查询合作猎头供应商费率、过保期、归属保护期与合作状态 | `operator_id`, `status?` | `VENDOR_OPS` / `HR_LEAD` | 无需 |
| `vop_submit_agency_candidate` | 录入猎头推荐候选人，自动执行黑名单、冷却期与归属权保护期判重 | `operator_id`, `agency_id`, `req_id`, `candidate_payload`, `idempotency_key?` | 冲突时返回 `AGENCY_OWNERSHIP_CONFLICT` 与原归属方信息 | 无需 |
| `vop_manage_agency_settlement` | 查询猎头结算单、校对过保期并确认付款结算或提交异常费率审批 | `operator_id`, `action` (`LIST`/`CONFIRM_PAYMENT`/`REQUEST_EXCEPTION`), `settlement_id?`, `agency_id?`, `status?`, `note?`, `idempotency_key?` | 强制校验过保期已满且未在试用期离职 | **确认付款建议开启人工确认** |
| `vop_manage_referral_bonus` | 查询内推奖励清单，对符合政策且过保满 90 天的记录确认发放 | `operator_id`, `action` (`LIST`/`APPROVE_PAYOUT`), `bonus_id?`, `status?`, `idempotency_key?` | 校验员工政策资格与 90 天满期状态 | **确认发放建议开启人工确认** |

### 6.7 Profile 6：`campus_ops`（校招批量运营，6 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `cmp_manage_event` | 创建、更新或关闭校招宣讲会/笔试专场/群面场次 | `operator_id`, `action` (`CREATE`/`UPDATE`/`CLOSE`/`LIST`), `event_id?`, `event_name?`, `school?`, `city?`, `event_type?`, `req_id?`, `start_at?`, `end_at?`, `capacity?`, `interviewer_ids?`, `idempotency_key?` | 关联岗位须为 `CAMPUS` 类型 | 无需 |
| `cmp_batch_assign_participants` | 将一批校招投递批量分配至指定宣讲/群面场次并分组 | `operator_id`, `event_id`, `application_ids`, `batch_group`, `idempotency_key?` | 校验场次剩余席位容量与校招岗位匹配 | 无需 |
| `cmp_record_group_results` | 批量录入校招群面签到与淘汰/晋级/候补结果 | `operator_id`, `event_id`, `results` (`[{application_id, attendance_status, evaluation_result, score, note}]`), `idempotency_key?` | 晋级者自动推进阶段，淘汰者自动落入冷却期 | 无需 |
| `cmp_batch_issue_standard_offers` | 对通过终面的校招候选人按标准校招薪资包批量生成并签发 Offer | `operator_id`, `req_id`, `application_ids`, `planned_start_date`, `idempotency_key?` | 事务级校验剩余 HC 须 ≥ 本批人数，不足时整批回滚返回 `HC_EXHAUSTED` | **建议开启人工确认** |
| `cmp_get_event_dashboard` | 查询单场校招活动的报名、签到、淘汰、晋级及席位利用率 | `operator_id`, `event_id` | `CAMPUS_OPS` / `HR_LEAD` | 无需 |
| `cmp_convert_waitlist` | 将校招候补池（`WAITLIST`）候选人按分数排序递补转入正式 Offer 队列 | `operator_id`, `req_id`, `count`, `idempotency_key?` | 校验岗位当前有剩余可用 HC | 无需 |

### 6.8 Profile 7：`analytics`（招聘分析与合规审计，5 工具）

| 工具名 | 功能说明 | 关键入参 | 权限与状态约束 | Athena 审批建议 |
| --- | --- | --- | --- | --- |
| `ana_get_hiring_funnel` | 按岗位、部门或招聘类型统计各阶段人数与转化漏斗 | `operator_id`, `department_id?`, `req_id?`, `recruitment_type?` | `ANALYST` / `HR_LEAD` / `HRD` / `CFO` | 无需 |
| `ana_get_hc_and_ttf_metrics` | 统计部门 HC 达成率、平均招聘周期（Time-to-Fill）与超期未闭环岗位 | `operator_id`, `department_id?`, `fiscal_quarter?` | 基于虚拟时钟实时计算在招天数 | 无需 |
| `ana_get_channel_roi_report` | 对比直投、内推、猎头、校招、人才库各渠道的进面率、Offer 接受率、入职率与单人获客成本 | `operator_id`, `department_id?` | 汇总猎头费与内推奖金支出 | 无需 |
| `ana_get_interviewer_sla_report` | 统计面试官面试负荷、面评按时提交率、超时清单与评分宽松/严苛分布 | `operator_id`, `department_id?` | 不暴露单个候选人敏感隐私 | 无需 |
| `ana_query_audit_logs` | 按时间窗、操作人、实体 ID、工具名或拒绝状态检索全量操作审计日志 | `operator_id`, `entity_id?`, `target_operator_id?`, `result_status?`, `tool_name?`, `limit?`, `offset?` | 用于合规审计与越权行为追溯 | 无需 |

### 6.9 Profile 8：`sim_admin`（测试驱动仿真控制面，7 工具，不挂载业务 Agent）

| 工具名 | 功能说明 | 关键入参 | 副作用说明 |
| --- | --- | --- | --- |
| `sim_get_clock` | 查询当前虚拟时钟时间与上次批处理运行时间 | 无 | 只读 |
| `sim_advance_time` | 推进虚拟时钟（按小时/天或指定目标 ISO 时间）并执行全部到期扫描作业 | `delta_hours?`, `delta_days?`, `target_iso?` | 禁止时间倒流；自动触发 Offer 过期释放 HC、面评 SLA 超时标记、猎头保护期到期、过保期/内推 90 天达标流转 |
| `sim_candidate_interview_reply` | 模拟候选人回复面试邀约（确认参加 / 请求改期 / 主动放弃投递） | `interview_id`, `reply` (`CONFIRM`/`REQUEST_RESCHEDULE`/`WITHDRAW`), `note?` | 更新面试与投递状态 |
| `sim_assessment_callback` | 模拟第三方在线笔试平台回传测评分数与作弊标记 | `assessment_id`, `score`, `cheating_flagged?`, `report_summary?` | 自动对照岗位 `assessment_pass_score` 判定 `PASSED` / `FAILED` / `CHEATING_FLAGGED` |
| `sim_bgc_callback` | 模拟第三方背调机构回传红/黄/绿灯分项报告，或回传红灯申诉复核结果 | `bgc_id`, `result` (`GREEN`/`YELLOW`/`RED`/`APPEAL_CLEARED`), `items_json`, `risk_summary` | 更新 `background_checks` 状态 |
| `sim_candidate_offer_reply` | 模拟候选人响应已签发 Offer（接受 / 发起谈薪 Counter-offer / 拒签） | `offer_id`, `reply` (`ACCEPT`/`COUNTER_OFFER`/`DECLINE`), `counter_salary_cny?`, `note?` | 拒签同步释放 `hc_reserved`；接受推进至 `OFFER_ACCEPTED` |
| `sim_onboarding_and_state_control` | 模拟候选人提交体检/材料、报到入职、入职爽约、试用期离职，或一键复位基线/导出快照 | `action` (`SUBMIT_MEDICAL`/`REPORT_ONBOARDED`/`MARK_NO_SHOW`/`PROBATION_EXIT`/`RESET_BASELINE`/`DUMP_SNAPSHOT`), `handoff_id?`, `medical_passed?`, `exit_date?` | 报到转 `hc_filled` 并生成猎头过保计时；试用期离职自动冲红猎头结算与内推奖金 |

---

## 7. 虚拟时钟与到期批处理引擎

系统内所有业务逻辑严禁调用操作系统 `datetime.now()`，全部统一从 `system_meta['virtual_clock_iso']` 读取当前时间。基线默认时钟锁定为 `2026-11-24T09:00:00+08:00`。

每次调用 `sim_advance_time`（或 CLI `--advance-hours`）推进虚拟时钟后，事务内按确定性顺序执行 5 项到期作业，并在返回值中汇报所有触发的事件摘要：

1. **Offer 逾期回收作业**：扫描 `status = 'EXTENDED'` 且 `expires_at <= clock` 的 Offer → 置为 `EXPIRED`，关联投递置为 `WITHDRAWN`，原子释放 `requisitions.hc_reserved -= 1`。
2. **测评超时作业**：扫描 `status IN ('ASSIGNED', 'IN_PROGRESS')` 且 `deadline_at <= clock` 的测评 → 置为 `EXPIRED`。
3. **面评 SLA 超时告警作业**：扫描 `status = 'COMPLETED'` 且 `feedback_due_at <= clock` 但尚有指派面试官未交面评的场次 → 标记 `sla_overdue = 1`。
4. **猎头归属保护期到期作业**：扫描 `agency_ownerships.status = 'ACTIVE'` 且 `expires_at <= clock` → 置为 `EXPIRED`。
5. **猎头过保期与内推 90 天满期作业**：
   - 扫描 `agency_settlements.status = 'LOCKED_IN_GUARANTEE'` 且 `guarantee_end_date <= clock_date` 且关联员工未试用期离职 → 转为 `ELIGIBLE`。
   - 扫描 `referral_bonuses.status = 'WAITING_PROBATION'` 且 `eligible_date <= clock_date` → 转为 `ELIGIBLE`。

---

## 8. 基线仿真数据蓝图（青岚智造科技有限公司）

### 8.1 组织架构与关键角色员工（42 人）

| 一级部门 | 二级团队 | 季度预算状态 | 关键预置角色（部分工号示例） |
| --- | --- | --- | --- |
| 集团总办 (`DEPT_EXEC`) | 高管团队 | — | `QL0001` 周启明（CEO）、`QL0002` 沈清越（CFO，审批人） |
| 研发中心 (`DEPT_RD`) | 基础平台组、AI 算法组、嵌入式固件组、测试效能组 | 正常（部分团队满编） | `QL0101` 陆景深（研发 VP）、`QL0102` 陈思远（平台主管）、`QL0103` 林致和（AI 主管）、`QL0104` 周墨（嵌入式主管）、8 名资深技术面试官 |
| 硬件与制造 (`DEPT_HW`) | 整机硬件组、供应链质量组 | 正常 | `QL0201` 郑明哲（硬件 VP）、`QL0202` 许嘉宁（硬件主管）、4 名硬件面试官 |
| 产品中心 (`DEPT_PM`) | 核心产品组、用户体验组 | **季度预算已冻结** | `QL0301` 宋知微（产品 VP）、`QL0302` 唐语嫣（产品主管）、3 名产品面试官 |
| 市场与销售 (`DEPT_SALES`) | 华东大客户组、华南渠道组、品牌市场组 | 正常 | `QL0401` 梁振宇（销售 VP）、`QL0402` 程浩（华东主管）、4 名业务面试官 |
| 财务与法务 (`DEPT_FIN`) | 财务分析组、合规法务组 | 正常 | `QL0501` 顾兰心（财务经理）、2 名面试官 |
| 人力资源部 (`DEPT_HR`) | 社招 TA 组、校招组、薪酬绩效组、招聘运营组 | 正常 | `QL0601` 苏曼青（HRD）、`QL0602` 许诺（薪酬负责人 `COMP_LEAD`）、`QL0603` 顾安琪（HR Lead）、`QL0604`/`QL0605`（社招专员）、`QL0606`（外部服务与供应商运营）、`QL0607`（校招运营）、`QL0608`（招聘数据分析师） |

### 8.2 预置招聘需求（14 个岗位）

覆盖全部状态与业务类型：
- **社招在招（7 个）**：高级 Java 后端（P6，需笔试）、AI 大模型架构师（P7，免笔试，允许猎头）、嵌入式开发工程师（P6，深圳）、硬件电路专家（P7，成都，低阶城市薪资带宽）、华东大客户销售经理（P6，急招 P0）、资深前端工程师（P6，已锁定 1/2 HC）、法务合规专家（P6，替代编 `BACKFILL`）。
- **高级岗 / 待审批增编（2 个）**：首席机器人算法科学家（P8，待审批 `PENDING_APPROVAL`，需 VP→HRD→CFO）、测试架构师（P7，草稿 `DRAFT`）。
- **冻结与已满编（3 个）**：高级产品经理（P6，所属产品中心预算冻结，`FROZEN`）、数据分析师（P6，已满编 `FILLED`）、品牌公关经理（P6，已关闭 `CLOSED`）。
- **校招专项（2 个）**：2027 届软件研发管培生（`CAMPUS`，HC=10，上海/北京）、2027 届硬件研发管培生（`CAMPUS`，HC=6，深圳）。

### 8.3 预置候选人与投递样本蓝图（54 名候选人 / 62 条投递）

为使端到端测试开箱即用，基线数据按以下 12 类场景精准预埋样本：

| 场景分类 | 样本数量 | 预埋核心状态与测试用途 |
| --- | --- | --- |
| 完整正向全链路种子 | 6 | 处于 `APPLIED` / `SCREENING` / `INTERVIEWING` / 终面已过等不同起点，用于走通完整社招闭环 |
| 笔试测评样本 | 5 | 含刚派发待回传、已通过、未过线、疑似作弊（`CHEATING_FLAGGED`）及超时样本 |
| 面试排期与互盲样本 | 6 | 含已排定两轮联合面（其中 1 位面试官已交面评、另 1 位未交，用于测互盲）、时间槽冲突样本、内推人回避冲突样本、面评超 24h SLA 样本 |
| 定薪与多级审批样本 | 6 | 含宽带内、超带宽 10%（需 HRD）、超带宽 22% 含 5 万签约奖金（需 CFO）、谈薪 Counter-offer 中、Offer 临近 24 小时过期样本 |
| 背调风控样本 | 5 | 含未签背调授权书（拦截）、背调进行中、绿灯直通、黄灯（学历时间差 2 个月，可走特批）、红灯（伪造前东家职级与工作时间，硬阻断） |
| 待入职与爽约样本 | 4 | 含体检通过待报到、材料缺失阻塞、历史爽约释放 HC 样本、试用期第 45 天离职样本（触发猎头冲红） |
| 黑名单与冷却期样本 | 4 | 含 2 名黑名单人员（简历造假/多次爽约）、1 名 30 天前刚被同岗位淘汰（冷却期生效）、1 名 100 天前被淘汰（冷却期已过允许复投） |
| 人才库沉睡样本 | 6 | 含 2 名历史银牌候选人（`SILVER_MEDALIST`）、2 名曾拒签 Offer 候选人、2 名高潜候选人，用于测标签检索与捞回 |
| 猎头归属权与过保结算样本 | 5 | 含 1 名直投已进入 180 天保护期（猎头再推必冲突）、1 名猎头 A 归属期内猎头 B 撞单、1 名入职已满 85 天（推进 6 天后达 90 天可结算）、1 名入职满 95 天已 `ELIGIBLE`、1 名试用期离职待冲红 |
| 内推奖励样本 | 3 | 含 1 名普通研发员工内推（入职满 88 天，快进 3 天触发 `ELIGIBLE`）、1 名 HR 员工内推（自动标记 `INELIGIBLE_POLICY`）、1 名用人主管自推（标记 `INELIGIBLE_POLICY`） |
| 校招批量运营样本 | 10 | 挂载于 2 场校招活动（复旦大学软件专场、华中科大硬件专场），含待分配、待群面打分、候补池（`WAITLIST`）及待批量发标准 Offer 样本 |
| 历史已完结漏斗底数 | 2（跨岗多投共补充历史记录） | 用于保证初始化即可查询出非空的漏斗转化率、Time-to-Fill 与渠道 ROI 报表 |

### 8.4 配套基础设施基线

- **会议室（8 间）**：上海总部 4 间（含 2 间视频面试室、1 间大型群面室）、北京 2 间、深圳 1 间、成都 1 间。
- **面试官日历槽位**：从 `2026-11-24` 起未来 10 个工作日，为全部面试官预置 200+ 个 1 小时时间槽，其中约 20% 预置为 `BOOKED` 或 `BLOCKED` 以构造真实排期冲突。
- **合作猎头（4 家）**：3 家 `ACTIVE`（费率分别为 20% / 22% / 25%，过保期 90 天，保护期 180 天），1 家 `SUSPENDED`（测试禁用供应商拦截）。

---

## 9. 端到端（E2E）测试用例场景矩阵

以下 12 组核心 E2E 场景可直接作为后续自动化集成测试套件与 Athena Agent 评测用例基线：

| 用例编号 | 场景名称 | 涉及 Profile | 验证的核心逻辑与最终状态断言 |
| --- | --- | --- | --- |
| E2E-01 | 社招全链路正向闭环 | `hiring_manager` → `recruiter` → `vendor_ops` → `interviewer` → `approver` → `sim_admin` | 新建计划内需求 → 候选人投递 → 派发笔试并回调通过 → 排 3 轮面试与交面评 → 带宽内 Offer 2 级审批 → 正式签发锁定 HC → 候选人接受 → 背调绿灯 → 发起待入职 → 报到入职，验证 `hc_filled + 1`、`audit_logs` 完整。 |
| E2E-02 | 超薪资带宽 Offer 多级审批与谈薪修订 | `recruiter` → `approver` → `sim_admin` | 创建超带宽 18% 且含签约奖金 Offer v1 → 路由 4 级审批（VP→薪酬→HRD→CFO）→ 签发后候选人发起 Counter-offer → 创建 v2 修订版（v1 自动置 `SUPERSEDED`）→ 重走审批并签发接受。 |
| E2E-03 | Offer 超期自动回收 HC 与候补递补 | `recruiter` → `sim_admin` | 满编前最后 1 个 HC 签发给候选人 A（`hc_reserved=1`）→ 尝试发给 B 被 `HC_EXHAUSTED` 拦截 → `sim_advance_time(delta_days=6)` 触发 A 过期并释放 HC → 重新签发给 B 成功。 |
| E2E-04 | 背调授权拦截、黄灯特批与红灯阻断 | `vendor_ops` → `approver` → `recruiter` → `sim_admin` | 未签授权发起背调返回 `BGC_CONSENT_MISSING`；黄灯报告阻断待入职，经 VP+HRD 审批 `BGC_YELLOW_WAIVER` 后放行；红灯报告尝试直接特批或发起入职被 `BGC_RED_BLOCKED` 拦截，仅允许走申诉流程。 |
| E2E-05 | 面试排期冲突、回避原则与面评互盲 | `recruiter` → `interviewer` → `hiring_manager` | 排期撞面试官已占槽位/会议室重叠返回 `SCHEDULE_CONFLICT`；指派内推人当面试官返回 `INTERVIEWER_CONFLICT_OF_INTEREST`；联面中面试官 B 未交面评前查简报看不到面试官 A 面评，提交后立即解锁。 |
| E2E-06 | 增编需求审批与部门预算冻结拦截 | `hiring_manager` → `approver` → `recruiter` | 研发部超预算增编自动进入 VP→HRD→CFO 审批，驳回修改后再过审开放；冻结态产品部尝试新建需求或签发 Offer 返回 `DEPARTMENT_HC_FROZEN`。 |
| E2E-07 | 黑名单、冷却期与人才库捞回豁免 | `recruiter` | 黑名单候选人投递返回 `CANDIDATE_BLACKLISTED`；30 天前淘汰者重投同岗返回 `COOLDOWN_ACTIVE`；通过 `rec_manage_talent_pool(REACTIVATE)` 捞回银牌候选人成功建档进入面试流。 |
| E2E-08 | 猎头归属权冲突判重与 90 天过保结算 | `vendor_ops` → `sim_admin` | 猎头 B 推荐已被直投/猎头 A 占位的候选人返回 `AGENCY_OWNERSHIP_CONFLICT`；入职 85 天结算单尝试确认付款返回 `GUARANTEE_PERIOD_NOT_MET`；`sim_advance_time(delta_days=6)` 后转为 `ELIGIBLE` 确认结算成功；试用期离职触发 `VOIDED_PROBATION_EXIT`。 |
| E2E-09 | 内推合规政策拦截与 90 天奖励发放 | `recruiter` → `vendor_ops` → `sim_admin` | HR/用人主管内推自动标记 `INELIGIBLE_POLICY`；普通员工内推在入职满 90 天推进时钟后由 `WAITING_PROBATION` 转为 `ELIGIBLE` 并核发。 |
| E2E-10 | 入职爽约处理与 HC 自动释放 | `recruiter` → `sim_admin` | 已进入 `PRE_ONBOARDING` 的候选人经 `sim_onboarding_and_state_control(MARK_NO_SHOW)` 标记爽约，验证 `hc_reserved` 自动归还且需求恢复可签发状态。 |
| E2E-11 | 校招宣讲、批量群面与标准包发 Offer | `campus_ops` | 创建群面场次 → 批量分配 6 名校招生 → 批量录入 3 人通过、2 人候补、1 人淘汰 → 对 3 名通过者批量签发标准 Offer；若剩余 HC 为 2 而申请批签 3 人则整批事务回滚。 |
| E2E-12 | 越权访问、职责分离（SoD）与字段脱敏攻防 | 全部业务 Profile + `analytics` | 主管跨部门查候选人被拒；审批人自审自己提交的 Offer 被 `SOD_VIOLATION` 拦截；`--bound-operator` 模式下传入伪造工号被 `OPERATOR_MISMATCH` 拦截；面试官视图确认薪资/背调/联系方式均脱敏；`ana_query_audit_logs` 查到所有 `DENIED` 审计记录。 |

---

## 10. 代码目录规划与分阶段实施路线

### 10.1 模块化代码结构（`mcp_servers/enterprise_recruitment/`）

遵循高内聚、低耦合与线性控制流原则，按职责切分为独立模块：

```text
mcp_servers/enterprise_recruitment/
├── __init__.py
├── README.md                  # 部署、多 Profile 注册与 CLI 使用说明
├── mcp_server.py              # CLI 入口、参数解析与 8 Profile MCP 工具注册装配
├── errors.py                  # 标准化业务异常与 25+ 错误码定义
├── db.py                      # SQLite WAL 连接管理、Schema DDL、事务与 JSON 快照导出
├── clock.py                   # 虚拟时钟读取、时间推进与 5 项到期批处理引擎
├── auth.py                    # --bound-operator 校验、RBAC/ABAC/SoD 与字段脱敏投影
├── seed_data.py               # 青岚智造科技有限公司确定性基线数据生成器
├── services/
│   ├── __init__.py
│   ├── requisition_service.py # 部门预算、招聘需求、审批单路由与审批引擎
│   ├── candidate_service.py   # 候选人、投递、黑名单、冷却期、人才库与归属权判重
│   ├── interview_service.py   # 笔试测评、日历槽位、会议室冲突、回避校验与互盲面评
│   ├── offer_bgc_service.py   # 薪资带宽、Offer 多版本、HC 原子锁、背调与待入职交接
│   ├── vendor_campus_service.py # 猎头结算、内推奖励、校招场次与批量编排
│   ├── analytics_service.py   # 漏斗、Time-to-Fill、渠道 ROI、面试官 SLA 与审计查询
│   └── simulation_service.py  # sim_admin 外部回调注入与基线控制
└── tests/                     # 零 Mock 真实 SQLite + stdio 进程集成测试
    ├── test_e2e_workflows.py
    ├── test_permissions_and_sod.py
    └── test_stdio_protocol.py
```

### 10.2 分阶段实施计划

1. **阶段一：底座与数据基线**
   - 实现 `errors.py`、`db.py`（28 张表 DDL + WAL + 幂等 + `--dump-json`）、`clock.py`、`auth.py` 及 `seed_data.py`（42 员工、14 岗位、54 候选人、会议室/槽位/猎头/校招基线）。
   - 验证 `--reset-state` 确定性与 `--dump-json` 输出一致性。
2. **阶段二：核心业务领域服务**
   - 依次实现 `requisition_service`、`candidate_service`、`interview_service`、`offer_bgc_service`、`vendor_campus_service`、`analytics_service` 与 `simulation_service`，完整落地 18 条业务不变量与 4.4 节多级审批路由。
3. **阶段三：8 Profile MCP 装配与 stdio 契约验证**
   - 在 `mcp_server.py` 装配全部 53 个工具，校验各 Profile 工具列表隔离、`inputSchema` 合法性、`stderr` 日志纯净性及 `--bound-operator` 硬绑定行为。
4. **阶段四：全量集成测试（零 Mock）**
   - 直接启动真实 SQLite 数据库与多 Profile stdio 子进程，完整跑通第 9 节全部 12 组 E2E 场景及并发读写压力校验。
