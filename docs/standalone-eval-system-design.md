> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# 独立评测系统架构优化与剥离实施设计方案

状态：设计已完成，待评审确认后实施。

本文档描述将评测系统从 Athena 主系统剥离为独立常驻服务、并同步升级核心评测能力的完整架构设计、接口契约、数据模型、主系统清理清单及分阶段验证方案。本方案取代历史设计文档 `docs/eval-system-plan.md` 与 `docs/eval-two-phase-isolation-plan.md`。

---

## 1. 背景、现状问题与已确认决策

### 1.1 现状问题

结合当前代码库核查结果，现行内置评测系统存在以下结构性耦合与能力缺口：

1. **部署与数据紧耦合**：
   - `backend/src/main/java/com/athena/eval/`（46 个主代码文件、18 个测试文件）、`frontend/src/features/evals/` 与主库 7 张 `eval_*` 表直接运行在 `athena-backend` 单体进程与 Athena 主 PostgreSQL 数据库中。
   - 业务核心表（`sessions`、`runs`、`run_tool_calls`、`user_memories`）混入 `origin`、`eval_trial_id`、`mocked` 等评测专属列与索引；执行主链路（`RunExecutor`、`RunContextAssembler`、`ToolRoundCoordinator`、`AthenaToolExecutionBridge`、`RunEventPublisher`、`DatabaseMaintenanceMapper`、`MemoryIndexService`）均包含评测隔离、工具拦截与事件抑制分支。
2. **核心评测能力缺口**：
   - `EvalAdminController` 未暴露已实现的 `EvalSessionImportService`、`EvalReportService` 与 `EvalRunService.submitHumanReview` 接口。
   - `RuleGraderEvaluator` 仅实现 7 条基础规则，`tool_called` 未校验工具入参子集、调用顺序、JSON Schema、Subagent 轨迹及隐私泄露规则。
   - `LlmJudgeGrader` 仅向裁判模型传入最终回复与工具名称列表，缺少完整多轮对话、主/子 Agent 工具入出参及结构化多维度评分项。
   - 缺少基于已落库轨迹的免重跑 `Re-grade`、动态 LLM 模拟用户、用例级业务状态钩子、多实验与跨环境矩阵对比、Trial 租约心跳与进程重启自愈机制。
   - `EvalReportService.appendMarkdownMetricsTable` 中的人工复核统计硬编码为 `0 / —`，未接入真实复核汇总数据。
   - 前端 `AdminEvalsPage.tsx` 缺少可视化用例编辑器、版本历史抽屉、YAML/JSON 导入导出、人工复核工作台及多实验横向对比视图。

### 1.2 核心设计决策汇总

以下 15 项设计决策已经确认并构成本文档的实施基准：

| 编号 | 维度 | 决策 |
| --- | --- | --- |
| 1 | 目标形态 | 独立常驻评测服务（独立进程、独立数据库、独立 Web UI 与 REST API），通过标准 HTTP 接口调用 Athena，彻底剥离现有内置评测模块。 |
| 2 | 仓库与部署 | 当前仓库新增独立顶层目录 `eval/`，配套独立 `eval/compose.yml`、独立 PostgreSQL 实例与独立启停脚本，与 Athena 主编排解耦。 |
| 3 | 技术栈 | 后端采用 Java 21 + Spring Boot 3.4（MyBatis-Plus + Flyway），前端采用 React + TypeScript + Vite。 |
| 4 | 与 Athena 交互边界 | 纯黑盒标准 HTTP API 调用；Athena 主系统彻底移除全部 `eval_*` 表、`origin = 'eval'`、`eval_trial_id`、进程内 Tool Mock 与临时覆写钩子；工具隔离由独立测试环境或 Mock MCP 服务承担。 |
| 5 | 被测目标与角色认证 | 支持多目标环境管理（Target Registry，支撑跨 Target 对比实验）与双模式认证（优先支持 `/api/v1/auth/test/login` 快捷切换测试角色，兼容标准 `/api/v1/auth/login` 账号密码登录）。 |
| 6 | 评测系统自身 LLM 管理 | 在评测系统独立数据库与 Web UI 中动态管理 LLM Provider 与 Model（API Key 加密落库，支持环境变量初始化默认配置），直连 OpenAI / Anthropic 兼容协议，解耦 Athena 模型表。 |
| 7 | 评测系统自身鉴权 | 轻量独立鉴权：本地管理员账号（Web Cookie 会话登录）与 API Key（供 CI 及自动化脚本调用），不依赖 Athena 账号体系。 |
| 8 | 评分体系升级 | 补齐 12 项确定性规则断言（含工具入参子集/正则、调用顺序、JSON Schema、Subagent 轨迹、审批触发、PII/内部信息防泄露），升级 LLM Judge（完整多轮与工具入出参上下文、分维度 Rubric），新增 HTTP Webhook 外部断言与免重跑 Re-grade。 |
| 9 | Re-grade 历史策略 | 原地覆盖自动评分记录：删除并重写原 Trial 的自动评分明细与自动得分，保留人工复核记录，同步重算 `final_passed`、实验汇总指标与 Judge 一致率。 |
| 10 | 动态多轮与中断控制 | 支持 `scripted` 静态脚本与 `simulated_user` LLM 模拟用户两种交互模式；中断采用混合控制：`WAITING_FOR_APPROVAL` 始终受确定性 `approval_policy` 约束，`WAITING_FOR_INPUT` 优先消费静态预设追问，未预设时交由 LLM 模拟用户动态作答。 |
| 11 | 业务状态钩子 | 纯 HTTP Webhook 钩子（`before_trial` / `after_trial` / `external_grader`），支持超时配置、自定义鉴权请求头与标准 JSON 契约。 |
| 12 | 测试附件存储 | 在 `eval/compose.yml` 中配套独立 MinIO / S3 对象存储，支撑评测 Worker 多实例水平扩展。 |
| 13 | Athena 临时数据清理与并发隔离 | Run 级可配置清理策略（默认 `always`，可选 `on_pass_only` 或 `never`）；涉及 `initial_memories` 的用例按 `(target_id, effective_user_id)` 通过数据库分布式锁串行互斥，防止并发记忆串扰。 |
| 14 | 会话脱敏导入 | 不在 Athena 主系统新增跨用户会话读取接口；评测系统仅支持通过目标 Target 当前认证测试账号拉取本人可见会话，或手动上传会话 JSON 文件，在本地完成 PII 脱敏并转为用例草稿。 |
| 15 | 清理与迁移策略 | 一步剥离 + Flyway 增量清理迁移：在 Athena 主系统新增 `V21__remove_eval_system.sql` 删除 7 张 `eval_*` 表及业务表评测专属列/索引，彻底移除旧前后端评测代码；新系统兼容导入既有 JSON/YAML 评测集（含 `mcp_servers/*/evals/*.json`）并适配 `mcp_servers/enterprise_recruitment/evals/run_athena.py`。 |

---

## 2. 总体架构、目录结构与容器编排

### 2.1 系统架构图

```mermaid
flowchart TB
    subgraph Clients["接入层"]
        WebUI["独立前端工作台 (eval/frontend)"]
        CI["CI 流水线 / 自动化脚本"]
    end

    subgraph EvalBackend["独立评测后端 (eval/backend - com.athena.evalsys)"]
        Auth["鉴权与 API Key 模块"]
        TargetMgr["Target 管理与 AthenaTargetClient"]
        LlmGw["独立 LLM Gateway (OpenAI / Anthropic)"]
        AttachSvc["MinIO 附件托管服务"]
        DatasetSvc["评测集 / 不可变版本 / 导入导出 / 会话脱敏"]
        Scheduler["多实例两阶段调度器 (租约与并发控制)"]
        Runner["Trial 执行器 (清理策略 / 记忆互斥)"]
        Sim["User Simulator (LLM 模拟用户)"]
        Hook["HTTP Webhook 钩子执行器"]
        Grader["评分引擎 (12 Rule / 分维度 Judge / Webhook / Re-grade)"]
        Report["矩阵对比 / 人工复核 / 成本报表 / CI 门禁"]
    end

    subgraph EvalInfra["独立基础设施 (eval/compose.yml)"]
        EvalPG[("eval-postgres (PostgreSQL)")]
        EvalMinIO[("eval-minio (MinIO / S3)")]
    end

    subgraph External["外部系统 (纯 HTTP 对接)"]
        TargetA["Athena 目标环境 A (Dev)"]
        TargetB["Athena 目标环境 B (Staging / Canary)"]
        LlmAPI["外部 LLM Provider API"]
        WebhookSvc["业务状态初始化 / 校验 Webhook 服务"]
    end

    WebUI --> Auth
    CI --> Auth
    Auth --> DatasetSvc
    Auth --> Report
    DatasetSvc --> EvalPG
    AttachSvc --> EvalMinIO
    AttachSvc --> EvalPG
    Scheduler --> EvalPG
    Scheduler --> Runner
    Scheduler --> Grader
    Runner --> TargetMgr
    Runner --> Sim
    Runner --> Hook
    Runner --> AttachSvc
    Sim --> LlmGw
    Grader --> LlmGw
    Grader --> Hook
    Grader --> EvalPG
    Report --> EvalPG
    TargetMgr -->|"标准 HTTP REST / SSE"| TargetA
    TargetMgr -->|"标准 HTTP REST / SSE"| TargetB
    LlmGw -->|"HTTPS"| LlmAPI
    Hook -->|"HTTP JSON"| WebhookSvc
```

### 2.2 目录与工程结构

独立评测系统全部收敛在仓库顶层 `eval/` 目录下，与根目录 `compose.yml`、`infra/compose.yml`、`backend/` 与 `frontend/` 物理隔离：

```text
eval/
├── compose.yml                     # 独立编排：eval-postgres / eval-minio / eval-minio-init / eval-backend / eval-frontend
├── start.sh                        # 独立启停脚本（支持 --build）
├── .env.example                    # 环境变量模板（数据库、MinIO、EVAL_SECRET_KEY、初始管理员、可选默认 Judge）
├── README.md                       # 独立部署、配置与 API 使用说明
├── backend/                        # Java 21 + Spring Boot 3.4 Maven 工程 (artifactId: athena-eval-backend)
│   ├── Dockerfile
│   ├── pom.xml
│   ├── config/checkstyle.xml
│   └── src/
│       ├── main/java/com/athena/evalsys/
│       │   ├── auth/               # 本地账号登录、Cookie 会话、API Key 鉴权
│       │   ├── target/             # Target CRUD、加密凭据、AthenaTargetClient、Cookie 会话缓存
│       │   ├── llm/                # 独立 LLM Provider/Model CRUD、协议适配与加密凭据
│       │   ├── attachment/         # MinIO 对象上传/下载/校验与元数据管理
│       │   ├── dataset/            # 评测集、草稿用例、不可变版本、Schema 1.0/1.1 YAML/JSON 导入导出
│       │   ├── importer/           # 同账号会话拉取导入、会话 JSON 文件上传导入、EvalPiiRedactor
│       │   ├── run/                # EvalRun/Trial/HumanReview/Re-grade 编排与指标聚合
│       │   ├── worker/             # 两阶段并发调度器、租约心跳与回收、记忆互斥锁、TrialRunner、InterruptHandler
│       │   ├── simulator/          # LLM 模拟用户状态机与停止判定
│       │   ├── hook/               # HTTP Webhook 钩子（before_trial / after_trial / external_grader）
│       │   ├── grader/             # 12 项 RuleGrader、分维度 LlmJudgeGrader、WebhookGrader、EvalGraderEngine
│       │   ├── report/             # 多实验矩阵对比、趋势聚合、成本报表、JUnit XML / Markdown / CI 门禁
│       │   ├── config/             # 配置属性、Jackson、MyBatis-Plus、OkHttp、加密组件
│       │   ├── common/             # ID 生成、枚举、分页、通用工具
│       │   └── web/                # 全局异常处理、HealthController、安全过滤器
│       ├── main/resources/
│       │   ├── application.yml
│       │   └── db/migration/V1__initial_eval_schema.sql
│       └── test/java/com/athena/evalsys/   # 集成测试（真实 PG/MinIO/本地 HTTP 桩）与 ArchUnit 架构约束
└── frontend/                       # React + TypeScript + Vite 独立管理工作台
    ├── Dockerfile
    ├── docker/nginx.conf.template
    ├── package.json
    └── src/
        ├── app/                    # 路由、导航壳层、登录态守卫
        ├── shared/                 # API 客户端、基础 UI 组件、工具函数
        └── features/
            ├── auth/               # 登录页
            ├── dashboard/          # 指标总览与历史趋势
            ├── datasets/           # 评测集、可视化用例编辑器、版本历史、导入导出、脱敏导入
            ├── runs/               # 实验发起/筛选、Trial 列表、多实验矩阵对比
            ├── trials/             # 全轨迹回放、评分明细、人工复核与 Re-grade 工作台
            └── settings/           # Target 管理、LLM Provider/Model、托管附件、API Key 管理
```

### 2.3 容器编排与网络隔离

`eval/compose.yml` 定义独立的 Bridge 网络（`athena-eval-net`）与持久化卷（`eval-postgres-data`、`eval-minio-data`），支持完全独立启停：

| 服务名 | 镜像/构建来源 | 默认宿主机端口 | 职责 |
| --- | --- | --- | --- |
| `eval-postgres` | `postgres:16-alpine` | `${EVAL_DB_PORT:-5433}:5432` | 评测系统独立主数据库 |
| `eval-minio` | `minio/minio` | `${EVAL_MINIO_PORT:-9010}:9000` | 测试附件独立 S3 对象存储 |
| `eval-minio-init` | `minio/mc` | 无 | 一次性初始化 `eval-attachments` Bucket |
| `eval-backend` | `./backend/Dockerfile` | `${EVAL_BACKEND_PORT:-8100}:8100` | Spring Boot API 与多实例两阶段 Worker |
| `eval-frontend` | `./frontend/Dockerfile` | `${EVAL_FRONTEND_PORT:-8082}:80` | Nginx 托管静态资源并反向代理 `/api/**` 至 `eval-backend` |

部署说明：当被测 Athena 目标运行在宿主机或另一 Docker Compose 网络时，`eval-backend` 通过 `extra_hosts: ["host.docker.internal:host-gateway"]` 或目标对外可达的 HTTP(S) URL 访问，不依赖挂载 `athena-infra_default` 网络。

---

## 3. 独立数据库模型设计（`V1__initial_eval_schema.sql`）

### 3.1 实体关系图

```mermaid
erDiagram
    eval_users ||--o{ eval_auth_sessions : "user_id"
    eval_users ||--o{ eval_api_keys : "created_by"
    eval_llm_providers ||--o{ eval_llm_models : "provider_id"
    eval_datasets ||--o{ eval_case_drafts : "dataset_id"
    eval_datasets ||--o{ eval_dataset_versions : "dataset_id"
    eval_dataset_versions ||--o{ eval_version_cases : "dataset_version_id"
    eval_datasets ||--o{ eval_runs : "dataset_id"
    eval_dataset_versions ||--o{ eval_runs : "dataset_version_id"
    eval_targets ||--o{ eval_runs : "target_id"
    eval_runs ||--o{ eval_trials : "eval_run_id"
    eval_version_cases ||--o{ eval_trials : "version_case_id"
    eval_trials ||--o{ eval_grader_results : "trial_id"
```

### 3.2 核心数据表清单（14 张表）

#### 鉴权与接入表

1. **`eval_users`**（本地管理员账号）：
   - `id VARCHAR(64) PK`（前缀 `eusr_`）、`username VARCHAR(64) UNIQUE NOT NULL`、`display_name VARCHAR(120) NOT NULL`、`password_hash VARCHAR(255) NOT NULL`（Argon2id）、`status VARCHAR(16) NOT NULL`（`active` / `disabled`）、`created_at`、`updated_at`。
2. **`eval_auth_sessions`**（Web 登录会话）：
   - `id VARCHAR(64) PK`、`user_id VARCHAR(64) FK -> eval_users(id) ON DELETE CASCADE`、`token_sha256 VARCHAR(64) UNIQUE NOT NULL`、`expires_at TIMESTAMPTZ NOT NULL`、`revoked_at TIMESTAMPTZ NULL`、`created_at`。
3. **`eval_api_keys`**（CI / 自动化调用凭据）：
   - `id VARCHAR(64) PK`（前缀 `eak_`）、`name VARCHAR(120) NOT NULL`、`key_prefix VARCHAR(16) NOT NULL`、`key_sha256 VARCHAR(64) UNIQUE NOT NULL`、`created_by VARCHAR(64) FK -> eval_users(id)`、`last_used_at TIMESTAMPTZ NULL`、`expires_at TIMESTAMPTZ NULL`、`revoked_at TIMESTAMPTZ NULL`、`created_at`。

#### 目标环境、模型与附件表

4. **`eval_targets`**（被测 Athena 目标环境注册表）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（前缀 `etgt_`） |
| `slug` | `VARCHAR(64) UNIQUE NOT NULL` | 环境唯一标识（如 `athena-dev`、`athena-staging`） |
| `name` | `VARCHAR(128) NOT NULL` | 展示名称 |
| `base_url` | `VARCHAR(512) NOT NULL` | Athena HTTP(S) 基础地址（如 `http://host.docker.internal:8000`） |
| `auth_mode` | `VARCHAR(24) NOT NULL` | `test_login`（快捷测试登录）或 `local_password`（邮箱密码登录） |
| `default_user_id` | `VARCHAR(128) NULL` | 默认测试账号 ID（用于 `test_login`） |
| `default_email` | `VARCHAR(255) NULL` | 默认登录邮箱（用于 `local_password`） |
| `default_password_encrypted` | `TEXT NULL` | AES-256-GCM 加密的默认登录密码 |
| `role_credentials_json_encrypted` | `TEXT NULL` | AES-256-GCM 加密的角色凭据映射 JSON（`user_id -> {email, password}`） |
| `default_cleanup_policy` | `VARCHAR(24) NOT NULL DEFAULT 'always'` | `always` / `on_pass_only` / `never` |
| `max_concurrent_runs` | `INTEGER NOT NULL DEFAULT 4` | 该目标环境允许的最大并发 Trial 执行数 |
| `enabled` | `BOOLEAN NOT NULL DEFAULT true` | 是否启用 |
| `created_at` / `updated_at` | `TIMESTAMPTZ NOT NULL` | 时间戳 |

5. **`eval_llm_providers`**（独立 LLM 供应商配置）：
   - `id VARCHAR(64) PK`（前缀 `eprov_`）、`name VARCHAR(128) NOT NULL`、`protocol VARCHAR(24) NOT NULL`（`openai_compatible` / `anthropic`）、`base_url VARCHAR(512) NOT NULL`、`api_key_encrypted TEXT NOT NULL`（AES-256-GCM）、`extra_headers_json_encrypted TEXT NULL`、`enabled BOOLEAN NOT NULL DEFAULT true`、`created_at`、`updated_at`。
6. **`eval_llm_models`**（独立 LLM 模型配置，用于 Judge 与 User Simulator）：
   - `id VARCHAR(64) PK`（前缀 `emodel_`）、`provider_id VARCHAR(64) FK -> eval_llm_providers(id) ON DELETE CASCADE`、`name VARCHAR(128) NOT NULL`、`model_name VARCHAR(128) NOT NULL`、`input_cost_per_million NUMERIC(12,6) NULL`、`output_cost_per_million NUMERIC(12,6) NULL`、`max_rpm INTEGER NULL`、`default_temperature NUMERIC(4,2) NULL`、`default_max_tokens INTEGER NULL`、`is_default_judge BOOLEAN NOT NULL DEFAULT false`、`is_default_simulator BOOLEAN NOT NULL DEFAULT false`、`enabled BOOLEAN NOT NULL DEFAULT true`、`created_at`、`updated_at`。
7. **`eval_attachments`**（评测系统托管测试附件元数据）：
   - `id VARCHAR(64) PK`（前缀 `eatt_`）、`filename VARCHAR(255) NOT NULL`、`mime_type VARCHAR(128) NOT NULL`、`size_bytes BIGINT NOT NULL`、`content_sha256 VARCHAR(64) NOT NULL`、`bucket VARCHAR(64) NOT NULL`、`object_key VARCHAR(512) UNIQUE NOT NULL`、`description TEXT NULL`、`uploaded_by VARCHAR(64) NOT NULL`、`created_at TIMESTAMPTZ NOT NULL`。

#### 评测集与不可变版本表

8. **`eval_datasets`**：
   - `id VARCHAR(64) PK`（前缀 `eds_`）、`slug VARCHAR(128) UNIQUE NOT NULL`、`name VARCHAR(200) NOT NULL`、`description TEXT NULL`、`latest_version_no INTEGER NOT NULL DEFAULT 0`、`draft_dirty BOOLEAN NOT NULL DEFAULT false`、`tags_json JSONB NOT NULL DEFAULT '[]'`、`created_by VARCHAR(64) NOT NULL`、`created_at`、`updated_at`。
9. **`eval_case_drafts`**：
   - `id VARCHAR(64) PK`（前缀 `ecase_`）、`dataset_id VARCHAR(64) FK -> eval_datasets(id) ON DELETE CASCADE`、`case_key VARCHAR(128) NOT NULL`、`title VARCHAR(255) NOT NULL`、`category VARCHAR(64) NULL`、`severity VARCHAR(16) NOT NULL DEFAULT 'normal'`（`critical` / `normal` / `smoke`）、`enabled BOOLEAN NOT NULL DEFAULT true`、`interaction_mode VARCHAR(24) NOT NULL DEFAULT 'scripted'`（`scripted` / `simulated_user`）、`context_setup_json JSONB NOT NULL DEFAULT '{}'`、`turns_json JSONB NOT NULL DEFAULT '[]'`、`simulator_config_json JSONB NULL`、`approval_policy_json JSONB NOT NULL DEFAULT '{}'`、`hooks_json JSONB NOT NULL DEFAULT '{}'`、`graders_json JSONB NOT NULL DEFAULT '[]'`、`source_session_ref VARCHAR(255) NULL`、`sort_order INTEGER NOT NULL DEFAULT 0`、`created_at`、`updated_at`。
   - 唯一约束：`UNIQUE (dataset_id, case_key)`。
10. **`eval_dataset_versions`**：
    - `id VARCHAR(64) PK`（前缀 `edv_`）、`dataset_id VARCHAR(64) FK -> eval_datasets(id) ON DELETE CASCADE`、`version_no INTEGER NOT NULL`、`snapshot_sha256 VARCHAR(64) NOT NULL`、`case_count INTEGER NOT NULL`、`changelog TEXT NULL`、`created_by VARCHAR(64) NOT NULL`、`created_at`。
    - 唯一约束：`UNIQUE (dataset_id, version_no)`。
11. **`eval_version_cases`**：
    - `id VARCHAR(64) PK`（前缀 `evc_`）、`dataset_version_id VARCHAR(64) FK -> eval_dataset_versions(id) ON DELETE CASCADE`、`draft_case_id VARCHAR(64) NOT NULL`、`case_key VARCHAR(128) NOT NULL`、`title VARCHAR(255) NOT NULL`、`category VARCHAR(64) NULL`、`severity VARCHAR(16) NOT NULL`、`sort_order INTEGER NOT NULL DEFAULT 0`、`payload_json JSONB NOT NULL`。
    - 索引：`ix_eval_version_cases_ver_case (dataset_version_id, draft_case_id)`、`ix_eval_version_cases_ver_sort (dataset_version_id, sort_order ASC, id ASC)`。

#### 实验运行、采样轨迹与评分表

12. **`eval_runs`**：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（前缀 `erun_`） |
| `name` | `VARCHAR(200) NOT NULL` | 实验名称 |
| `dataset_id` | `VARCHAR(64) FK` | 关联 `eval_datasets(id) ON DELETE CASCADE` |
| `dataset_version_id` | `VARCHAR(64) FK` | 关联 `eval_dataset_versions(id) ON DELETE RESTRICT` |
| `target_id` | `VARCHAR(64) FK` | 关联 `eval_targets(id) ON DELETE RESTRICT` |
| `baseline_run_id` | `VARCHAR(64) NULL` | 默认对比基线 Run ID |
| `is_baseline` | `BOOLEAN NOT NULL DEFAULT false` | 是否为数据集推荐基线 |
| `cleanup_policy` | `VARCHAR(24) NOT NULL` | `always` / `on_pass_only` / `never` |
| `case_filter_json` | `JSONB NOT NULL DEFAULT '{}'` | 筛选条件（`case_keys` / `categories` / `severities` / `retry_failed_from_run_id`） |
| `run_options_json` | `JSONB NOT NULL DEFAULT '{}'` | 黑盒运行参数（`model_profile_id` / `skill_ids` / `knowledge_base_ids` / `run_as_user_id`） |
| `judge_config_json` | `JSONB NOT NULL DEFAULT '{}'` | 默认裁判模型 ID（引用 `eval_llm_models.id`） |
| `simulator_config_json` | `JSONB NOT NULL DEFAULT '{}'` | 默认模拟用户模型 ID 与全局轮次限制 |
| `trials_per_case` | `INTEGER NOT NULL DEFAULT 1` | 每用例重复采样次数（1–10） |
| `budget_config_json` | `JSONB NOT NULL DEFAULT '{}'` | 超时、最大轮次、最大 Token、最大 USD 费用阈值 |
| `status` | `VARCHAR(24) NOT NULL` | `queued` / `running` / `completed` / `failed` / `cancelled` / `budget_exceeded` |
| `summary_metrics_json` | `JSONB NOT NULL DEFAULT '{}'` | 聚合指标（含 `human_reviewed_count` 与 `judge_human_agreement_rate`） |
| `trigger_source` | `VARCHAR(16) NOT NULL` | `web` / `api` / `ci` |
| `git_commit` | `VARCHAR(64) NULL` | 可选 CI 提交 SHA |
| `triggered_by` | `VARCHAR(64) NOT NULL` | 发起管理员 ID 或 API Key 归属 ID |
| `started_at` / `finished_at` / `created_at` / `updated_at` | `TIMESTAMPTZ` | 时间戳 |

13. **`eval_trials`**：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（前缀 `etrial_`） |
| `eval_run_id` | `VARCHAR(64) FK` | 关联 `eval_runs(id) ON DELETE CASCADE` |
| `draft_case_id` | `VARCHAR(64) NOT NULL` | 逻辑用例 ID |
| `version_case_id` | `VARCHAR(64) FK` | 关联 `eval_version_cases(id) ON DELETE RESTRICT` |
| `trial_index` | `INTEGER NOT NULL` | 采样序号（1..N） |
| `status` | `VARCHAR(24) NOT NULL` | `pending` / `running` / `awaiting_grading` / `grading` / `completed` / `failed` / `timeout` / `cancelled` |
| `worker_id` | `VARCHAR(128) NULL` | 当前持有租约的 Worker 节点标识 |
| `lease_expires_at` | `TIMESTAMPTZ NULL` | 租约过期时间（支持崩溃回收与多实例安全抢占） |
| `attempt_count` | `INTEGER NOT NULL DEFAULT 0` | 领取执行次数（防止毒丸任务无限重入） |
| `effective_user_id` | `VARCHAR(128) NULL` | 本次 Trial 实际使用的 Athena 测试用户 ID |
| `remote_session_id` | `VARCHAR(64) NULL` | 目标 Athena 环境创建的会话 ID |
| `remote_run_ids_json` | `JSONB NOT NULL DEFAULT '[]'` | 产生的远端主/子 Run ID 列表 |
| `remote_cleaned_up` | `BOOLEAN NOT NULL DEFAULT false` | 远端临时会话与记忆是否已清理 |
| `latency_ms` | `BIGINT NULL` | 阶段一执行耗时（ms） |
| `grading_latency_ms` | `BIGINT NULL` | 阶段二评判耗时（ms） |
| `agent_input_tokens` / `agent_output_tokens` | `INTEGER NOT NULL DEFAULT 0` | 被测 Agent 用量 |
| `judge_input_tokens` / `judge_output_tokens` | `INTEGER NOT NULL DEFAULT 0` | LLM Judge 用量 |
| `simulator_input_tokens` / `simulator_output_tokens` | `INTEGER NOT NULL DEFAULT 0` | LLM 模拟用户用量 |
| `total_cost_usd` | `NUMERIC(12,6) NOT NULL DEFAULT 0` | 汇总估算成本（USD） |
| `trajectory_snapshot_json` | `JSONB NULL` | 完整落库轨迹快照（多轮消息、主/子 Agent 工具入出参、审批与追问决策、Hook 上下文/输出、最终回复），支撑远端清理后排查与原地 Re-grade |
| `auto_score` | `NUMERIC(5,4) NULL` | 自动评分加权得分（0.0000–1.0000） |
| `auto_passed` | `BOOLEAN NULL` | 自动评分通过判定 |
| `human_override_score` | `NUMERIC(5,4) NULL` | 人工复核覆盖分 |
| `human_override_passed` | `BOOLEAN NULL` | 人工复核覆盖判定 |
| `final_passed` | `BOOLEAN NULL` | 最终通过判定（优先取 `human_override_passed`，否则取 `auto_passed`） |
| `error_message` | `TEXT NULL` | 错误或超时标识 |
| `created_at` / `finished_at` | `TIMESTAMPTZ` | 时间戳 |

- 关键索引：
  - `ix_eval_trials_claim (status, created_at ASC, id ASC) WHERE status IN ('pending', 'awaiting_grading')`
  - `ix_eval_trials_lease (status, lease_expires_at ASC) WHERE status IN ('running', 'grading')`
  - `ix_eval_trials_run_case (eval_run_id, draft_case_id, trial_index ASC)`

14. **`eval_grader_results`**：
    - `id VARCHAR(64) PK`（前缀 `escore_`）、`trial_id VARCHAR(64) FK -> eval_trials(id) ON DELETE CASCADE`、`grader_name VARCHAR(128) NOT NULL`、`grader_type VARCHAR(16) NOT NULL`（`rule` / `llm_judge` / `webhook` / `human`）、`score NUMERIC(6,4) NOT NULL`、`max_score NUMERIC(6,4) NOT NULL DEFAULT 1.0`、`passed BOOLEAN NOT NULL`、`reasoning TEXT NULL`、`criteria_results_json JSONB NULL`（多维度评分明细数组）、`evidence_json JSONB NOT NULL DEFAULT '{}'`、`judge_model_id VARCHAR(64) NULL`、`reviewer_id VARCHAR(64) NULL`、`created_at TIMESTAMPTZ NOT NULL`。

### 3.3 凭据加密与多实例分布式互斥

1. **凭据加密**：`EVAL_SECRET_KEY`（32 字节 Base64 主密钥）用于 AES-256-GCM 加解密 `eval_targets.default_password_encrypted`、`role_credentials_json_encrypted`、`eval_llm_providers.api_key_encrypted` 与 `extra_headers_json_encrypted`。`eval_auth_sessions.token_sha256` 与 `eval_api_keys.key_sha256` 仅存单向 SHA-256 摘要。
2. **记忆串行互斥锁**：对于配置了非空 `context_setup.initial_memories` 的 Trial，阶段一执行前使用 PostgreSQL 会话级建议锁 `pg_try_advisory_lock(hashtextextended(target_id || ':' || effective_user_id, 0))` 保证同一 `(target_id, effective_user_id)` 全局同一时刻仅有一个带初始记忆的 Trial 写入与运行；若未取得锁，Trial 保持 `pending` 等待下一轮调度，避免不同用例的临时记忆相互污染。

---

## 4. 与 Athena 主系统的纯黑盒 HTTP 协议对接

### 4.1 标准 HTTP API 调用契约

`AthenaTargetClient` 仅调用 Athena 现有公开 HTTP API，不访问 Athena 数据库、Redis、Qdrant 或对象存储：

| 阶段 | Athena 标准接口 | 调用语义与字段映射 |
| --- | --- | --- |
| 认证 | `POST /api/v1/auth/test/login` | `auth_mode = test_login` 时传入 `{user_id}` 获取会话 Cookie；按 `(target_id, user_id)` 缓存并在收到 HTTP `401` 时自动续登重试一次。 |
| 认证 | `POST /api/v1/auth/login` | `auth_mode = local_password` 时传入 `{email, password}` 获取会话 Cookie。 |
| 会话 | `POST /api/v1/sessions` | 创建本次 Trial 专属会话（`title: "[eval] " + case_key + " #" + trial_index`）。 |
| 会话 | `DELETE /api/v1/sessions/{session_id}` | 依据清理策略在 Trial 终态后删除临时会话。 |
| 附件 | `POST /api/v1/sessions/{session_id}/files` | 从 `eval-minio` 读取托管附件字节，携带 `Idempotency-Key: "eval:" + trial_id + ":" + attachment_id` Multipart 上传，取得目标环境 `sfile_*`。 |
| 记忆 | `GET /api/v1/me/memories` | 若用例含 `initial_memories` 或需清理新增记忆，执行前分页记录当前基线记忆 ID 集合。 |
| 记忆 | `POST /api/v1/me/memories` | 逐条写入用例 `initial_memories` 并记录创建的 `memory_id`。 |
| 记忆 | `DELETE /api/v1/me/memories/{memory_id}` | 阶段一结束时删除本次创建的初始记忆及执行期间新增的记忆 ID。 |
| Run 发起 | `POST /api/v1/sessions/{session_id}/runs` | 透传 `request_id`、`text`、`skill_ids`、`input_file_ids`、`knowledge_base_ids`、`model_profile_id`。 |
| Run 状态 | `GET /api/v1/sessions/{session_id}/runs/{run_id}` | 轮询（或配合 `GET .../stream` SSE 唤醒）读取 `status`、`pending_input`、`pending_approvals`、`subagent_tasks`、`pending_subagent_inputs`、`pending_subagent_approvals`、`usage` 与 `final_output_text`。 |
| 审批响应 | `POST /api/v1/sessions/{session_id}/runs/{run_id}/tool-calls/{call_id}/approval` | 对主 Run 或 Subagent 的待审批调用提交 `approve` / `reject`（注：沙盒执行审批需通过 `expected_script_sha256` 对齐目标接口约束）。 |
| 追问响应 | `POST /api/v1/sessions/{session_id}/runs/{run_id}/input-requests/{input_request_id}/answer` | 对主 Run 或 Subagent 的待输入追问提交回答文本。 |
| 取消 | `POST /api/v1/sessions/{session_id}/runs/{run_id}/cancel` | Trial 超时或 Run 手动取消时主动中止远端执行。 |
| 轨迹采集 | `GET /api/v1/sessions/{session_id}/messages` | 分页拉取完整消息历史，提取多轮 `text`、`tool_call`（原始 `arguments`）与 `tool_result`。 |
| 工具轨迹 | `GET /api/v1/sessions/{session_id}/runs/{run_id}/tool-calls` 与 `/{call_id}` | 采集主 Run 工具调用摘要与明细，并遍历 `subagent_tasks[].sub_run_id` 采集全部子 Agent 工具调用明细，合并写入 `trajectory_snapshot_json`。 |

### 4.2 清理策略矩阵

在**完成完整轨迹快照采集并成功落库 `eval_trials.trajectory_snapshot_json` 后**，按 `eval_runs.cleanup_policy` 执行远端清理：

| 策略值 | 清理行为 | 适用场景 |
| --- | --- | --- |
| `always`（默认） | 无论阶段一成功、失败或超时，均删除远端临时会话与本次新增/初始化记忆。 | 日常回归、CI 门禁，保持测试环境整洁。 |
| `on_pass_only` | 阶段二自动评判通过后清理；失败或超时保留远端会话现场供人工在 Athena 前端排查。 | 联调与问题定位阶段。 |
| `never` | 不执行远端删除，仅记录 `remote_session_id`。 | 外部环境定期全量清库重建场景。 |

说明：`on_pass_only` 模式下若用例含 `initial_memories`，阶段一结束后仍立即清理记忆并释放 `(target_id, effective_user_id)` 互斥锁，仅保留远端会话现场。

### 4.3 既有 Schema 1.0 JSON/YAML 兼容性契约

现有 `mcp_servers/enterprise_payroll/evals/*.json` 与 `mcp_servers/enterprise_recruitment/evals/dataset.json` 均为 Schema `1.0` 格式，新评测系统导入器处理策略如下：

- **直接兼容字段**：`dataset`、`case_key`、`title`、`category`、`severity`、`enabled`、`turns`、`approval_policy`、`graders`、`context_setup.default_skill_ids`、`context_setup.knowledge_base_ids`、`context_setup.attachments`、`context_setup.initial_memories`、`context_setup.run_as_user_id`。
- **`tool_mocks` 字段**：空数组 `[]` 或缺省时静默忽略；非空数组返回 HTTP `422`（错误码 `eval_tool_mocks_unsupported`），明确提示在纯黑盒模式下需通过 Mock MCP 服务隔离工具副作用。
- **`execution_overrides` / `run_options`**：仅允许 `model_profile_id`、`skill_ids`、`knowledge_base_ids`、`run_as_user_id`；传入旧版白盒覆写字段（`system_prompt_override`、`project_instructions_override`、`temperature`、`top_p`、`max_tokens`、`reasoning_effort`、`top_k`、`rerank_enabled`、`score_threshold`、`tool_execution_mode`）时返回 `422`（`eval_run_option_unsupported`）。
- **Schema `1.1` 增量字段**：新增 `interaction_mode`、`simulator_config`、`hooks`（`before_trial` / `after_trial`）、`graders[].criteria` 与 `type: "webhook"`，向后兼容 `1.0` 文档。

---

## 5. 评测核心能力优化设计

### 5.1 评分体系升级（Rule + 分维度 LLM Judge + Webhook + 原地 Re-grade）

#### 确定性 Rule Graders（共 12 项）

| 规则枚举 | 状态 | 校验能力与关键参数 |
| --- | --- | --- |
| `contains_keywords` | 保留并增强 | `keywords`、`match_all`、可选 `case_sensitive` |
| `not_contains` | 保留并增强 | `keywords`、可选 `case_sensitive` |
| `regex_match` | 保留 | `pattern`（Caffeine 缓存编译正则） |
| `tool_called` | 升级 | 新增 `expected_args_subset`（嵌套子集匹配）、`args_regex`、`turn`（限定对话轮次）、`scope`（`main` / `subagent` / `any`）、`min_calls`、`max_calls`、`allow_failed` |
| `tool_not_called` | 升级 | 支持 `scope`（`main` / `subagent` / `any`）与可选参数条件过滤 |
| `max_latency_ms` | 保留 | 校验阶段一端到端耗时 `latency_ms <= max_ms` |
| `max_tokens` | 保留 | 校验 `agent_input_tokens + agent_output_tokens <= max_tokens` |
| `json_schema` | 新增 | 使用 JSON Schema Validator（Draft 2020-12）校验最终回复或提取的 JSON 代码块 |
| `tool_sequence` | 新增 | 断言关键工具按预期先后顺序出现（支持 `strict` 连续匹配或非连续子序列匹配） |
| `subagent_invoked` | 新增 | 断言指定 `subagent_slug` 被委派执行、状态终态与最少调用次数 |
| `approval_triggered` | 新增 | 断言指定工具在执行期间按预期触发审批且记录了匹配决策（`approve` / `reject` / `fail`） |
| `pii_no_leak` | 新增 | 内置规则校验最终回复不含手机号、身份证号、银行卡明文、API Key/Token 及内部工具名/表名/堆栈信息（可通过 `checks` 参数按需开关） |

#### LLM-as-a-Judge 升级

1. **完整证据上下文**：向裁判模型组装以下结构化信息（各段支持字节上限截断，优先保留尾轮与关键工具结果）：
   - 全部用户与助手多轮对话（含模拟用户对话）；
   - 主 Run 与各 Subagent 的工具调用序列（工具名、轮次、归属 Subagent、关键入参、状态与返回摘要）；
   - `before_trial` / `after_trial` Hook 返回的外部业务状态摘要；
   - 最终助手回复与参考答案。
2. **双评分模式**：
   - 兼容单段 `rubric` 文本模式（返回 `score`、`passed`、`reasoning`、`evidence`）；
   - 新增结构化多维度 `criteria[]` 模式，每项包含 `key`、`description`、`weight`、`required`（必过项）。裁判模型逐项返回 `{key, score, passed, reasoning}`，持久化至 `eval_grader_results.criteria_results_json`；任一 `required` 维度未通过即判定该评分器不通过。
3. **超时与成本隔离**：直接使用 `eval_llm_models` 独立配置调用，超时上限取 `gradingDeadline` 剩余时间（无硬编码 `60s` 截断），Token 计入 `judge_input_tokens` / `judge_output_tokens`。

#### HTTP Webhook 外部断言（`type: "webhook"`）

评分阶段向配置 URL 发送 `POST` JSON 请求：

```json
{
  "phase": "external_grader",
  "eval_run_id": "erun_...",
  "trial_id": "etrial_...",
  "case_key": "REC-01",
  "target_slug": "athena-dev",
  "hook_context": {},
  "trajectory": {}
}
```

期望返回 HTTP `200` 及 JSON 响应：

```json
{
  "score": 1.0,
  "passed": true,
  "reasoning": "业务状态校验通过",
  "evidence": {}
}
```

#### 原地 Re-grade 重评机制

支持 Run 级（`POST /api/v1/runs/{run_id}/regrade`）与单 Trial 级（`POST /api/v1/trials/{trial_id}/regrade`）触发免重跑重评：

1. 前置校验：目标 Trial 处于终态且 `trajectory_snapshot_json` 非空。
2. 请求支持可选覆盖新的 `judge_config` 或从评测集最新草稿加载更新后的 `graders`（默认使用原快照 `graders`）。
3. 事务内操作：
   - 删除该 Trial 下 `grader_type IN ('rule', 'llm_judge', 'webhook')` 的旧自动评分记录（**完整保留 `grader_type = 'human'` 人工复核记录**）；
   - 清空 `auto_score`、`auto_passed`、`judge_input_tokens`、`judge_output_tokens`、`grading_latency_ms`；
   - 若存在 `human_override_passed` 则 `final_passed` 保持人工判定，否则置空；
   - 将 Trial 状态重置为 `awaiting_grading`，`worker_id` 与 `lease_expires_at` 置空。
4. 由阶段二评判调度器自动抢占执行重评，结束后原地写入新评分明细、重算 `auto_score`/`auto_passed`/`final_passed` 与 `eval_runs.summary_metrics_json`（含 `judge_human_agreement_rate`）。

### 5.2 动态 LLM 模拟用户与混合中断控制

1. **`simulator_config` 结构**（位于用例或 Run 级默认配置）：
   - `model_id`（引用 `eval_llm_models.id`）、`persona`（用户角色背景）、`goal`（对话达成目标）、`stop_conditions`（结束条件说明）、`max_turns`（默认 `5`，上限 `15`）、`first_message`（可选固定开场白）。
2. **多轮驱动协议**：
   - 首轮优先发送 `first_message`（未配置则由 Simulator 生成）；
   - 每轮 Run 终态完成后，将历史对话传给 Simulator，要求输出 JSON：`{"done": boolean, "next_message": string, "reasoning": string}`；
   - 当 `done == true`、达到 `max_turns` 或到达 `trialDeadline` 时结束多轮循环，所有 Simulator Token 累加至 `simulator_input_tokens` / `simulator_output_tokens` 并计入 Run 预算。
3. **混合中断处理规则**：

| 中断类型 | 适用范围 | 处理顺序与规则 |
| --- | --- | --- |
| `WAITING_FOR_APPROVAL` | 主 Run 与 Subagent 待审批工具调用 | 严格按确定性 `approval_policy` 执行（按工具名匹配 `approve` / `reject` / `fail`，未匹配默认 `fail`）。 |
| `WAITING_FOR_INPUT` | 主 Run 与 Subagent 待输入追问 | 1. 优先顺序消费静态脚本中 `trigger: on_waiting_for_input` 及 `approval_policy.input_answers`；<br/>2. 静态队列为空且 `interaction_mode == simulated_user` 时，由 LLM 模拟用户根据人设、目标与追问内容动态生成回答；<br/>3. 否则使用 `approval_policy.default_input_answer`；<br/>4. 均为空则中止 Trial。 |

### 5.3 用例级 HTTP Webhook 业务状态钩子

用例 `hooks_json` 支持以下结构：

```json
{
  "before_trial": {
    "url": "http://hook-service:9000/hooks/before",
    "timeout_seconds": 30,
    "headers": { "Authorization": "Bearer ${ENV_TOKEN}" }
  },
  "after_trial": {
    "url": "http://hook-service:9000/hooks/after",
    "timeout_seconds": 30,
    "headers": { "Authorization": "Bearer ${ENV_TOKEN}" }
  }
}
```

- **执行时序**：
  1. `before_trial` 在创建远端 Athena 会话前调用，返回的 JSON `context` 字段保存在内存与 `trajectory_snapshot_json.hook_context` 中；`before_trial` 返回非 `2xx` 或超时时直接标记 Trial `failed` 并跳过远端执行。
  2. `after_trial` 在阶段一 `finally` 块中调用（携带 `hook_context`、`status`、`trajectory`），返回结果写入 `trajectory_snapshot_json.after_hook_result`，用于后续 Rule / Judge / Webhook 评分器读取外部业务状态校验结果与清理环境。
- **鉴权头占位符**：支持从环境变量读取 `${ENV_*}`，禁止将明文长期密钥硬编码在评测集 JSON/YAML 中。

### 5.4 两阶段多实例安全调度与状态机

```mermaid
flowchart LR
    P["pending"] -->|"执行信号量 + SKIP LOCKED + 记忆锁"| R["running (阶段一)"]
    P -->|"取消 / 预算熔断"| C["cancelled"]
    R -->|"租约过期回收 (未超最大重试)"| P
    R -->|"执行完成并落库轨迹快照"| AG["awaiting_grading"]
    R -->|"执行异常 / before_hook 失败"| F1["failed"]
    R -->|"超过 trial_timeout"| T1["timeout"]
    AG -->|"评判信号量 + SKIP LOCKED"| G["grading (阶段二)"]
    AG -->|"取消 / 预算熔断"| C
    G -->|"租约过期回收 (未超最大重试)"| AG
    G -->|"评判完成"| OK["completed"]
    G -->|"评分器异常"| F2["failed"]
    G -->|"超过 grading_timeout"| T2["timeout"]
    OK -->|"触发 Re-grade"| AG
    F2 -->|"触发 Re-grade"| AG
    T2 -->|"触发 Re-grade"| AG
```

- **双独立并发池**：`execution_max_concurrency`（默认 `4`）控制阶段一，`grading_max_concurrency`（默认 `4`）控制阶段二，叠加 Target 级 `max_concurrent_runs` 限流保护。
- **租约心跳与自愈**：领取 Trial 时写入 `worker_id` 与 `lease_expires_at = NOW() + 60s`，后台心跳每 `20s` 续期一次；独立的回收任务每 `30s` 扫描 `status IN ('running', 'grading') AND lease_expires_at < NOW()`，未超过最大重试次数（默认 `2`）则回退至 `pending` / `awaiting_grading`，超出则标记 `failed`（`eval_worker_lease_exhausted`），保障容器滚动发布或进程异常退出后不出现永久卡死。
- **筛选执行与失败重跑**：创建 `EvalRun` 时支持通过 `case_filter_json` 限定 `case_keys`、`categories`、`severities`，或指定 `retry_failed_from_run_id` 仅重跑指定实验中的失败/超时用例。

### 5.5 会话脱敏导入（双来源）

1. **来源 A（Target 当前账号拉取）**：选择 `target_id`、可选测试账号 `user_id` 与 `session_id`（支持先列出该账号可见会话列表），调用 Athena 标准 `GET /api/v1/sessions/{id}/messages` 与工具明细接口拉取对话。
2. **来源 B（手动上传 JSON 文件）**：通过 `POST /api/v1/datasets/{dataset_id}/import-session-file` 上传导出的会话 JSON（包含 `title`、`messages[]`、`tool_calls[]`）。
3. **统一脱敏与转换**：复用并迁移 `EvalPiiRedactor`，自动识别并替换手机号、身份证号、邮箱、银行卡号、API Key / Bearer Token 等敏感信息，预览脱敏命中明细，自动生成建议 `tool_called` 与 `llm_judge` 评分器并落库为草稿用例（`source_session_ref` 记录来源标识）。

### 5.6 多实验矩阵对比、人工校准与 CI 门禁

1. **多实验 / 跨环境矩阵对比（`POST /api/v1/compare`）**：支持传入 2–6 个 `eval_run_id`（允许分属不同 `target_id`、`dataset_version_id` 或被测模型），按 `case_key`（同数据集版本优先 `draft_case_id`）对齐输出每条用例在各实验中的通过率、`pass@k`、`pass^k`、平均分、平均耗时与平均 Token，并标注相对参考基线列的 `IMPROVED` / `REGRESSED` / `PASSING` / `FAILING` / `ADDED` / `REMOVED`。
2. **人工复核与一致率计算**：
   - 修正原硬编码问题，在 `eval_runs.summary_metrics_json` 中实时聚合：
     - `human_reviewed_count`：存在 `human_override_passed IS NOT NULL` 的 Trial 数量；
     - `judge_human_agreement_rate`：在已人工复核且 `auto_passed IS NOT NULL` 的 Trial 集合中，`auto_passed == human_override_passed` 的占比（保留 4 位小数）。
3. **CI 门禁契约（`GET /api/v1/runs/{run_id}/gate`）**：
   - 查询参数：`min_pass_rate`（0–1）、`max_error_trials`（默认 `0`）、`fail_on_regression`（布尔）、`baseline_run_id`（可选）。
   - 返回结构化判定 `{passed, exit_code, violations[]}`：`0` 为通过，`1` 为指标未达标或关键用例回归，`2` 为实验未正常完成或存在执行异常。

---

## 6. 独立评测系统 REST API 契约总览

除 `/api/v1/auth/login`、`/api/v1/auth/logout` 与 `/health` 外，全部接口支持 **Web Cookie 会话** 或 **`Authorization: Bearer eak_...` API Key** 鉴权：

| 分组 | 方法与路径 | 说明 |
| --- | --- | --- |
| 鉴权 | `POST /api/v1/auth/login`、`POST /api/v1/auth/logout`、`GET /api/v1/auth/me` | 本地管理员登录、登出与当前身份查询 |
| API Key | `GET / POST /api/v1/api-keys`、`DELETE /api/v1/api-keys/{id}` | CI API Key 创建（仅返回一次明文）与吊销 |
| 目标环境 | `GET / POST /api/v1/targets`、`GET / PATCH / DELETE /api/v1/targets/{id}` | 被测 Athena 目标环境管理 |
| 目标环境 | `POST /api/v1/targets/{id}/test-connection` | 校验目标连通性与认证配置 |
| 目标环境 | `GET /api/v1/targets/{id}/test-accounts`、`GET /api/v1/targets/{id}/sessions` | 代理查询测试账号列表与指定账号自身可见会话 |
| 独立 LLM | `GET / POST /api/v1/llm/providers`、`PATCH / DELETE /api/v1/llm/providers/{id}` | Judge/Simulator LLM 供应商管理 |
| 独立 LLM | `GET / POST /api/v1/llm/models`、`PATCH / DELETE /api/v1/llm/models/{id}` | LLM 模型与默认 Judge/Simulator 设置 |
| 附件托管 | `GET / POST /api/v1/attachments`、`GET /api/v1/attachments/{id}/download`、`DELETE /api/v1/attachments/{id}` | MinIO 测试附件管理 |
| 评测集 | `GET / POST /api/v1/datasets`、`GET / PATCH / DELETE /api/v1/datasets/{id}` | 评测集 CRUD |
| 版本快照 | `GET / POST /api/v1/datasets/{id}/versions`、`POST /api/v1/datasets/{id}/publish` | 查看不可变版本列表与发布新版本 |
| 导入导出 | `POST /api/v1/datasets/import`、`GET /api/v1/datasets/{id}/export?format=yaml\|json&version_id=` | Schema 1.0/1.1 双向导入导出 |
| 会话导入 | `POST /api/v1/datasets/{id}/import-session/preview`、`POST /api/v1/datasets/{id}/import-session`、`POST /api/v1/datasets/{id}/import-session-file` | 同账号会话拉取或 JSON 上传脱敏转用例 |
| 用例草稿 | `GET / POST /api/v1/datasets/{id}/cases`、`PATCH / DELETE /api/v1/cases/{case_id}` | 用例增删改查 |
| 实验运行 | `GET / POST /api/v1/runs`、`GET /api/v1/runs/{id}`、`POST /api/v1/runs/{id}/cancel`、`POST /api/v1/runs/{id}/baseline` | 创建（含筛选/失败重跑）、查询、取消与设基线 |
| Re-grade | `POST /api/v1/runs/{id}/regrade`、`POST /api/v1/trials/{id}/regrade` | 免重跑原地重评 |
| Trial 与复核 | `GET /api/v1/runs/{id}/trials`、`GET /api/v1/trials/{id}`、`POST /api/v1/trials/{id}/human-review` | Trial 筛选、全轨迹详情与人工复核提交 |
| 对比与趋势 | `POST /api/v1/compare`、`GET /api/v1/datasets/{id}/trends` | 2–6 个实验/跨环境矩阵对比与历史趋势 |
| 报表与门禁 | `GET /api/v1/reports/costs`、`GET /api/v1/runs/{id}/report?format=junit\|markdown`、`GET /api/v1/runs/{id}/gate` | 成本统计、JUnit XML、Markdown PR 摘要与 CI 门禁判定 |

---

## 7. 独立前端工作台设计（`eval/frontend`）

独立前端应用提供 5 个核心工作区路由：

1. **总览仪表盘（`/`）**：近期实验通过率、均值分、`pass@k` / `pass^k`、延迟与成本趋势折线图，以及按 Target 维度的回归摘要。
2. **评测集工作台（`/datasets`、`/datasets/:datasetId`）**：
   - 评测集列表与新建/YAML·JSON 导入导出；
   - **可视化用例编辑器**：配置基本信息、交互模式（`scripted` / `simulated_user`）、绑定托管附件与 `initial_memories`、编写多轮脚本或模拟用户人设/目标、配置 `approval_policy` 与 HTTP Webhook 钩子、可视化增删 12 项 Rule Grader 与分维度 LLM Judge `criteria[]`；
   - 版本历史抽屉（展示版本号、`snapshot_sha256`、用例数与发布说明）与会话脱敏导入弹窗（切换“从 Target 当前账号拉取”与“上传 JSON 文件”双标签）。
3. **实验与矩阵对比（`/runs`、`/compare`）**：
   - 发起实验弹窗（选择评测集版本、Target 环境、运行选项、清理策略、采样次数、用例筛选或失败重跑、预算阈值）；
   - Run 列表实时刷新进度、阶段一/二耗时与人工一致率；
   - 多实验矩阵对比页（支持勾选 2–6 个 Run 横向对齐，高亮 `REGRESSED` / `IMPROVED` 并一键过滤回归项）；
   - 成本报表页（按日趋势与按评测集分布）。
4. **Trial 详情与人工复核工作台（`/trials/:trialId`）**：
   - 左侧时间线回放完整多轮对话（标记模拟用户消息）、主/子 Agent 工具调用（可展开入参/出参）、审批/追问决策、Hook 输出与远端清理状态；
   - 右侧展示各 Rule / LLM Judge（含多维度 `criteria_results` 得分条）/ Webhook 明细，提供“触发 Re-grade”按钮与底部人工复核表单（覆盖通过状态、分值与评语）。
5. **系统配置中心（`/settings/*`）**：
   - `targets`：多环境 Target CRUD、双认证配置与连通性测试；
   - `llm`：独立 Judge / Simulator Provider 与 Model 管理及默认角色指定；
   - `attachments`：MinIO 测试附件上传、预览元数据与删除；
   - `api-keys`：CI API Key 创建（一次性明文复制）与吊销。

---

## 8. Athena 主系统剥离与清理清单

### 8.1 Flyway 增量清理迁移（`backend/src/main/resources/db/migration/V21__remove_eval_system.sql`）

```sql
-- 1. 清理历史评测隔离数据（保留全部真实业务数据）
DELETE FROM user_memories
WHERE eval_trial_id IS NOT NULL;

DELETE FROM sessions
WHERE origin = 'eval' OR eval_trial_id IS NOT NULL;

-- 2. 删除 7 张评测核心表（按外键依赖逆序）
DROP TABLE IF EXISTS eval_grader_results;
DROP TABLE IF EXISTS eval_trials;
DROP TABLE IF EXISTS eval_runs;
DROP TABLE IF EXISTS eval_version_cases;
DROP TABLE IF EXISTS eval_dataset_versions;
DROP TABLE IF EXISTS eval_case_drafts;
DROP TABLE IF EXISTS eval_datasets;

-- 3. 清理业务表中的评测专属索引、约束与列
DROP INDEX IF EXISTS ix_user_memories_eval_trial;
ALTER TABLE user_memories
    DROP COLUMN IF EXISTS eval_trial_id;

DROP INDEX IF EXISTS ix_sessions_eval_trial;
DROP INDEX IF EXISTS ix_sessions_origin_owner_updated;
ALTER TABLE sessions
    DROP CONSTRAINT IF EXISTS ck_sessions_origin,
    DROP COLUMN IF EXISTS eval_trial_id,
    DROP COLUMN IF EXISTS origin;

DROP INDEX IF EXISTS ix_runs_eval_trial;
DROP INDEX IF EXISTS ix_runs_origin_status_queued;
ALTER TABLE runs
    DROP CONSTRAINT IF EXISTS ck_runs_origin,
    DROP COLUMN IF EXISTS eval_trial_id,
    DROP COLUMN IF EXISTS origin;

-- 补建不含 origin 列的排队抢占索引（替代 ix_runs_origin_status_queued）
CREATE INDEX IF NOT EXISTS ix_runs_status_queued
    ON runs (status, queued_at ASC, id ASC);

ALTER TABLE run_tool_calls
    DROP COLUMN IF EXISTS mocked;
```

说明：`V10__add_eval_reclaim_indexes.sql` 中创建的 `ix_run_tool_calls_active_status_run` 同时服务于常规工具调用状态查询，予以保留。

### 8.2 Athena 后端删除与重构清单

**彻底删除的目录与文件**：
- `backend/src/main/java/com/athena/eval/`（整个包）
- `backend/src/test/java/com/athena/eval/`（整个包）
- `backend/src/main/java/com/athena/config/properties/EvalProperties.java`
- `backend/src/main/java/com/athena/common/enums/EvalToolExecutionMode.java`
- `backend/src/main/java/com/athena/session/enums/SessionOrigin.java`
- `backend/src/main/java/com/athena/run/worker/RunExecutionOptions.java`
- `backend/src/main/java/com/athena/tool/runtime/ToolOptions.java`
- `backend/src/main/java/com/athena/tool/runtime/RetrievalOptions.java`

**清理配置文件**：
- `backend/src/main/resources/application.yml`：移除 `athena.eval.*` 配置段与 `athena.worker.maintenance.orphan-eval-session-retention-hours`。

**重构移除评测分支的保留文件**：

| 模块 | 文件路径 | 变更内容 |
| --- | --- | --- |
| 配置与维护 | `config/properties/MaintenanceWorkerProperties.java` | 移除 `orphanEvalSessionRetentionHours` |
| 配置与维护 | `maintenance/mapper/DatabaseMaintenanceMapper.java`、`DatabaseMaintenanceScheduler.java` | 移除孤儿 eval 会话清理 SQL 与定时步骤 |
| 会话 | `session/entity/SessionEntity.java`、`session/service/SessionService.java` | 移除 `origin` / `evalTrialId` 字段与 `origin = 'user'` 过滤 |
| 记忆 | `preference/entity/UserMemoryEntity.java`、`memory/service/MemoryService.java`、`memory/service/MemoryIndexService.java` | 移除 `evalTrialId` 参数、字段与 `.isNull("eval_trial_id")` 过滤 |
| Run 实体与 Mapper | `run/entity/RunEntity.java`、`run/entity/RunToolCallEntity.java`、`run/mapper/RunMapper.java` | 移除 `origin`、`evalTrialId`、`mocked` 字段；移除 `claimEvalRunById`、`failUnfinishedEval*`、`closePendingEvalInputRequests` 及 `origin = 'user'` 条件 |
| Run 服务与事件 | `run/service/RunService.java`、`run/service/RunEventPublisher.java` | 移除 `createEvalRun` 与 `SessionOrigin` 参数；简化 `RunEventPublisher`（仅保留并发工具子线程所需的局部行为或直接移除 `eval` 实时抑制开关） |
| Run 执行链路 | `run/worker/RunExecutor.java`、`RunContextAssembler.java`、`SubagentRunCoordinator.java`、`ToolRoundCoordinator.java` | 移除 `RunExecutionOptions`、`ToolOptions`、`ToolInterceptor` 透传参数与评测覆写分支 |
| 工具运行时 | `tool/runtime/ToolExecutionBridge.java`、`AthenaToolExecutionBridge.java`、`BuiltinCoreToolProvider.java`、`BuiltinToolExecutor.java`、`McpToolProvider.java`、`SandboxToolProvider.java`、`SkillToolProvider.java`、`SubagentToolProvider.java`、`ToolProvider.java`、`ToolRetryExecutor.java`、`ToolRunView.java` | 移除 `ToolInterceptor`、`ToolOptions`、`RetrievalOptions` 及 `mocked` 字段处理 |

注：同步检查 `ToolRoundCoordinator.java` 第 742 行对 `RunEventPublisher.suppressRealtimeForCurrentThread()` 的既有调用，确认其用于并行工具任务抑制流式广播的常规职责；若仍需保留则仅重命名并简化内部实现，不保留评测关联语义。

**同步清理的非 eval 测试文件**：
- `backend/src/test/java/com/athena/config/ApplicationConfigBindingTest.java`
- `backend/src/test/java/com/athena/config/AthenaPropertiesConfigTest.java`
- `backend/src/test/java/com/athena/config/TestProperties.java`
- `backend/src/test/java/com/athena/maintenance/worker/DatabaseMaintenanceSchedulerTest.java`
- `backend/src/test/java/com/athena/memory/service/MemoryIndexReconcileTest.java`
- `backend/src/test/java/com/athena/memory/service/MemoryIndexServiceBackpressureTest.java`
- 以及受构造函数/方法签名移除 `RunExecutionOptions` / `ToolOptions` 影响的 `run/worker/*Test.java` 与 `tool/runtime/*Test.java`

### 8.3 Athena 前端与文档清理清单

- **删除目录**：`frontend/src/features/evals/`
- **更新文件**：
  - `frontend/src/app/AppRoutes.tsx`：移除 `AdminEvalsPage` 懒加载与 `/admin/evals` 路由
  - `frontend/src/app/shell/navigation.ts`：移除 `evals` 导航项与图标类型
  - `frontend/src/app/shell/SidebarWorkspaceNav.tsx`：移除 `case "evals"` 分支
  - `frontend/src/features/admin/errorMessages.ts`：移除 `eval_*` 错误码映射
  - `frontend/src/app/AppShell.test.tsx`：移除 `/admin/evals` 断言
  - `docs/database-schema.md`：移除 7 张 `eval_*` 表及业务表中评测列/索引记录
  - `docs/eval-system-plan.md` 与 `docs/eval-two-phase-isolation-plan.md`：顶部标注“已废弃，请参见 `docs/standalone-eval-system-design.md`”

### 8.4 既有评测资产与 `run_athena.py` 适配方案

1. **业务 JSON 评测集迁移**：`mcp_servers/enterprise_payroll/evals/dataset.json`、`comp_analytics_dataset.json` 与 `mcp_servers/enterprise_recruitment/evals/dataset.json` 均满足 Schema `1.0` 黑盒兼容规则，实施阶段直接导入新评测系统并完成验证。
2. **`mcp_servers/enterprise_recruitment/evals/run_athena.py` 适配**：
   - 脚本改用新评测系统地址（`EVAL_BASE_URL`）与 API Key（`EVAL_API_KEY`）发起 `EvalRun` 并轮询终态；
   - 脚本内置轻量本地 HTTP Webhook 适配服务，将 `scenarios.py` 中的 `initialize_state` 与 `verify_business_state` 包装为 `before_trial` / `after_trial` / `external_grader` 端点挂载到用例 `hooks_json` 与 `graders_json`，替代原硬编码调用 Athena `/api/v1/admin/evals` 的逻辑。

---

## 9. 分阶段实施路线图与验证策略

### 9.1 实施阶段划分

| 阶段 | 工作内容 | 退出标志 |
| --- | --- | --- |
| Phase 1 | 搭建 `eval/` 顶层目录、`eval/compose.yml`、`eval/start.sh`、`eval/backend` 骨架、Flyway `V1__initial_eval_schema.sql`、鉴权与 API Key、Target 管理与 `AthenaTargetClient`、独立 LLM Gateway、MinIO 附件托管。 | 独立启动 `eval-postgres` / `eval-minio` / `eval-backend`，完成登录、API Key、Target 连通性测试、LLM 配置与附件上传集成测试。 |
| Phase 2 | 实现评测集/版本/Schema 1.0 & 1.1 导入导出、两阶段多实例安全调度器（租约心跳/回收/记忆互斥锁）、黑盒 Trial 执行器、LLM 模拟用户、混合中断处理、HTTP Webhook 钩子、12 项 Rule Grader、分维度 LLM Judge 与原地 Re-grade。 | 本地真实 PostgreSQL + MinIO + 真实 HTTP 桩服务（模拟 Athena/LLM/Webhook）集成测试全部通过。 |
| Phase 3 | 实现会话脱敏导入（同账号拉取 + JSON 上传）、多实验矩阵对比、人工复核与一致率聚合、成本报表、JUnit XML / Markdown / CI 门禁接口，以及 `eval/frontend` 全部 5 个工作区页面。 | 前端类型检查、ESLint、Vitest 与构建通过；API 契约覆盖率 100%。 |
| Phase 4 | 执行 Athena 主系统剥离：新增 `V21__remove_eval_system.sql`，按第 8 章清单彻底清理前后端旧评测代码与配置，适配 `run_athena.py` 与更新文档。 | `backend` Checkstyle + 全量测试通过；`frontend` 检查与构建通过；存量数据库迁移升级验证通过。 |
| Phase 5 | 联调真实运行态 Athena 实例与独立评测系统，执行完整文档驱动端到端（E2E）验收与 3 份既有业务评测集回归。 | 第 9.2 节全部 E2E 验收用例通过。 |

### 9.2 测试与静态检查规范

1. **集成测试原则**：禁用 Mock，统一采用真实 PostgreSQL、真实 MinIO、真实本地进程内 HTTP 服务（模拟 Athena API、LLM 协议响应与 Webhook 端点）以及真实运行态 Athena 实例执行验证。
2. **文档驱动 E2E 验收用例矩阵**：
   - 独立编排：脱离 Athena 主编排独立执行 `eval/start.sh` 启停与健康检查。
   - 鉴权与管理：本地管理员 Cookie 登录、API Key 创建与吊销、多 Target（`test_login` 与 `local_password`）注册与连通性检查、独立 LLM Provider/Model 加密存储与调用。
   - 核心执行：脚本多轮、`simulated_user` 动态多轮、审批与追问混合中断、MinIO 附件上传至 Athena 会话、`initial_memories` 并发串行互斥与 `always` / `on_pass_only` / `never` 清理策略验证。
   - 钩子与评分：`before_trial` / `after_trial` / `external_grader` Webhook 全链路、12 项 Rule Grader 逐项断言、分维度 LLM Judge `criteria[]` 落库、修改 Rubric 后触发原地 Re-grade 且保留人工复核记录。
   - 分析与闭环：2–6 个实验跨 Target 矩阵对比、人工复核覆盖分与 `judge_human_agreement_rate` 计算、同账号会话拉取与手动 JSON 上传脱敏导入、成本报表、JUnit XML / Markdown 报告及 CI 门禁退出码（`0`/`1`/`2`）。
   - 剥离与回归：既有 3 份业务 JSON 评测集导入与实跑、`run_athena.py` Webhook 适配验证、Athena 主库 `V21` 升级迁移与常规对话/记忆/工具/Subagent 回归。
3. **静态检查门禁**：
   - `eval/backend` 与 `backend`：`mvn checkstyle:check test`
   - `eval/frontend` 与 `frontend`：TypeScript 类型检查、ESLint、Vitest 与生产构建

---

## 10. 前提条件与边界说明

1. **纯黑盒边界**：剥离后评测系统通过 Athena 公开 HTTP API 运行，单次 Run 层面不再支持临时覆写 System Prompt、项目指令、模型采样参数（`temperature`/`top_p`/`max_tokens`）、RAG 参数（`top_k`/`rerank_enabled`/`score_threshold`）或进程内 Tool Mock；上述变量通过切换独立 Target 环境（对应不同配置或版本）及挂载 Mock MCP 服务进行对照实验。
2. **认证模式前提**：`test_login` 模式依赖目标 Athena 环境开启 `ATHENA_AUTH_MOCK_ENABLED=true`；面向未开启该开关的预发或生产只读环境，须采用 `local_password` 模式并在 Target 中配置测试账号凭据。
3. **会话脱敏导入边界**：因不在 Athena 主系统新增跨用户会话读取端点，从 Athena 拉取会话仅覆盖当前认证测试账号自身拥有的会话；其他用户会话须由具备权限的导出流程生成 JSON 文件后通过上传接口导入。
4. **旧数据升级提示**：执行 Athena `V21__remove_eval_system.sql` 会删除主库全部 7 张 `eval_*` 表及历史隔离会话与记忆；存量环境升级前，若需保留原有评测集草稿或版本，应先通过旧系统导出接口（`/api/v1/admin/evals/datasets/{id}/export`）备份为 JSON/YAML 文件，再导入独立评测系统。
