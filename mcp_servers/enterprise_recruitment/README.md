# 中型企业完整招聘系统模拟 MCP Server (`enterprise_recruitment`)

基于“Athena”真实组织架构与全链路招聘流程构建的纯 Python 标准库（零第三方依赖）Mock stdio MCP Server。采用 **SQLite WAL 共享持久化** 与 **8 个独立职责 Profile（共 55 个工具）** 拆分架构，完整模拟从 HC 预算审批、多渠道寻访、笔试、盲评面试、薪资带宽分级审批、背调例外、猎头结算/内推奖金、校园招聘到入职交接与数据分析的企业级闭环。

## 目录结构

```text
mcp_servers/enterprise_recruitment/
├── mcp_server.py                 # CLI 与多 Profile stdio JSON-RPC 2.0 入口
├── db.py                         # SQLite WAL 连接、28 张表 DDL、幂等与不可变审计日志
├── clock.py                      # 确定性虚拟时钟（基线 2026-11-24T09:00:00+08:00）
├── auth.py                       # RBAC / 部门 ABAC / SoD / 进程级绑定与字段脱敏
├── accounts.py                   # 每个 RBAC 角色一个独立测试账号的幂等创建与查询
├── errors.py                     # 标准化业务错误码与结构化异常
├── seed_data.py                  # Athena 基线快照（24 部门、42 员工、14 需求、54 候选人等）
├── vocab.py                      # 工具参数枚举定义（Schema 与业务校验共用）
├── tool_parameters.py            # 55 个工具的参数描述与 enum Schema 覆盖
├── services/                     # 7 个领域服务
│   ├── requisition_service.py
│   ├── candidate_service.py
│   ├── interview_service.py
│   ├── offer_bgc_service.py
│   ├── vendor_campus_service.py
│   ├── analytics_service.py
│   └── simulation_service.py
└── tests/                        # 零 Mock 真实 SQLite + stdio 集成测试
    ├── test_e2e_workflows.py
    ├── test_permissions_and_sod.py
    ├── test_stdio_protocol.py
    └── test_role_accounts_and_business_functions.py
```

## 8 个 Profile 与工具数量（合计 55）

| Profile | 适用角色 | 工具数 |
|---|---|---:|
| `recruiter` | 招聘专员 / HRBP | 9 |
| `hiring_manager` | 用人部门经理 / 研发主管 | 7 |
| `interviewer` | 技术 / 业务面试官 | 5 |
| `approver` | 部门 VP / 薪酬负责人 / HRD / CFO | 6 |
| `vendor_ops` | 笔试 / 背调 / 猎头 / 内推运营 | 8 |
| `campus_ops` | 校园招聘专员 | 6 |
| `analytics` | 招聘效能分析与合规审计 | 7 |
| `sim_admin` | 虚拟时钟、外部回调与状态重置（测试/仿真专用） | 7 |

## 角色测试账号

模拟系统以 `employees` 表中的在职员工作为 `operator_id` 账号，不保存密码。`accounts.py` 为基线中实际使用的 14 个 RBAC 角色各定义一个独立账号；账号工号排在既有 `QLxxxx` 工号之后，不改变既有审批人解析结果。

| 角色 | 账号工号 | 姓名 |
|---|---|---|
| `HR_RECRUITER` | `U9001` | 招聘专员角色账号 |
| `HR_LEAD` | `U9002` | 招聘负责人角色账号 |
| `HRD` | `U9003` | 人力资源总监角色账号 |
| `HIRING_MANAGER` | `U9004` | 用人主管角色账号 |
| `INTERVIEWER` | `U9005` | 面试官角色账号 |
| `DEPT_VP` | `U9006` | 部门 VP 角色账号 |
| `APPROVER` | `U9007` | 审批人角色账号 |
| `COMP_LEAD` | `U9008` | 薪酬负责人角色账号 |
| `CFO` | `U9009` | 财务负责人角色账号 |
| `VENDOR_OPS` | `U9010` | 供应商运营角色账号 |
| `CAMPUS_OPS` | `U9011` | 校招运营角色账号 |
| `ANALYST` | `U9012` | 数据分析师角色账号 |
| `EXECUTIVE` | `U9013` | 集团高管角色账号 |
| `EMPLOYEE` | `U9014` | 普通员工角色账号 |

`EXECUTIVE` 与 `EMPLOYEE` 没有业务工具授权，用于验证未授权访问与内推资格策略。`sim_admin` 是 Profile 名称，其工具不接收 `operator_id`，不设置对应 RBAC 账号。

创建或恢复全部角色账号（幂等）：

```bash
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --reset-state --provision-role-accounts \
  --state-file /tmp/athena-enterprise-recruitment/state.db
```

创建后可使用 `--bound-operator U9001` 等方式将独立进程绑定到对应角色账号。

## CLI 用法

所有 Profile 指向同一个 `--state-file`（或通过环境变量 `ENTERPRISE_RECRUITMENT_DB_PATH` 指定），即可在多进程间实时共享状态：

```bash
# 1. 重置数据库至基线快照
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --reset-state --state-file /tmp/athena-enterprise-recruitment/state.db

# 2. 启动指定 Profile（可选 --bound-operator 绑定进程操作人工号）
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --profile recruiter \
  --state-file /tmp/athena-enterprise-recruitment/state.db \
  --bound-operator QL0604

# 3. 离线推进虚拟时钟 24 小时并触发到期定时事件
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --advance-hours 24 --state-file /tmp/athena-enterprise-recruitment/state.db

# 4. 导出全量数据库 JSON 快照
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --dump-json /tmp/recruitment_snapshot.json \
  --state-file /tmp/athena-enterprise-recruitment/state.db

# 5. 以原生 Streamable HTTP 启动全部 8 个 Profile（挂载在 /mcp/<profile>）
python3 -m mcp_servers.enterprise_recruitment.mcp_server \
  --transport streamable-http \
  --profile all \
  --host 127.0.0.1 --port 8080 \
  --state-file /tmp/athena-enterprise-recruitment/state.db
```

Streamable HTTP 模式支持 `--path`（默认 `/mcp`）、`--auth-token`（或环境变量 `MCP_AUTH_TOKEN`）、`--tls-cert` 与 `--tls-key`、`--max-workers`（默认 `16`）；`GET /healthz` 返回服务状态与端点列表。

## Athena 多 Profile 注册示例

```json
{
  "mcpServers": {
    "recruit_recruiter": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "recruiter", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_hiring_manager": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "hiring_manager", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_interviewer": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "interviewer", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_approver": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "approver", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_vendor_ops": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "vendor_ops", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_campus_ops": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "campus_ops", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_analytics": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "analytics", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    },
    "recruit_sim_admin": {
      "command": "python3",
      "args": ["-m", "mcp_servers.enterprise_recruitment.mcp_server", "--profile", "sim_admin", "--state-file", "/tmp/athena-enterprise-recruitment/state.db"]
    }
  }
}
```

## 运行测试

```bash
python3 -m unittest discover -s mcp_servers/enterprise_recruitment/tests -v
```
