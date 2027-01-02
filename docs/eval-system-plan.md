> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 端到端 Agent 评测系统架构设计方案

状态：设计草案（待评审）。

---

## 1. 定位与核心决策汇总

本评测系统旨在为 Athena 企业级 Agent 平台提供**全链路自动化回归、实验对比、质量门禁与人工校准能力**。以下为已确认的 9 项核心设计决策：

| 维度 | 决策内容 |
| --- | --- |
| **1. 核心定位** | 面向 Athena 平台的**端到端 Agent 评测**，覆盖多轮对话、工具/Skill/Subagent/MCP 调用、知识库 RAG 问答、记忆读写（`memory_*`）与沙盒产物。 |
| **2. 交互形态** | **混合形态**：内置于 Athena 管理后台（Web UI 维护评测集、查看报告/Diff 与人工复核）+ **Admin REST API 接口**（`/api/v1/admin/evals/...`，供 CI/自动化脚本远程触发与轮询，由 `EvalWorkerScheduler` 统一调度执行）。 |
| **3. 权限边界** | **仅管理员（`admin` / `super_admin`）可见与操作**：评测管理、运行、人工复核及线上会话脱敏导入统一归口管理后台，防止普通用户越权访问他人会话或触发高额 Token 费用。 |
| **4. 用例形态** | **单轮 + 固定脚本多轮对话**：支持为每条用例配置测试项目、关联知识库、默认 Skill、输入附件与预设用户记忆（`initial_memories`）。 |
| **5. 工具与审批** | **分层受控真实执行 + Fail-Closed Tool Mock**：平台内置且已隔离工具（`knowledge_search`、`memory_*`、沙盒、Skill/Subagent）允许真实执行；外部 MCP 按 `tool_execution_mode`（`MOCK_EXTERNAL` / `READ_ONLY_LIVE` / `LIVE_WITH_MOCK`）与 `mcp_tools.side_effect_level` 分层管控，写操作与未标注工具默认 Fail-Closed 拦截（必须命中 `tool_mocks` 或在 Staging 联调模式下显式放行）；审批中断（`WAITING_APPROVAL`）与用户输入中断（`WAITING_USER_INPUT`）按用例策略自动处理并记录轨迹。 |
| **6. 隔离策略** | **同库逻辑隔离 + 用例级上下文隔离 + 独立并发配额**：`sessions` / `runs` 标记 `origin = 'eval'`（常规列表默认过滤）；每个 Trial 拥有独立隔离记忆空间并自动清理；`EvalWorkerScheduler` 独立控并发，不挤占线上 `RunWorkerScheduler`。 |
| **7. 评分体系** | **规则断言 + LLM-as-a-Judge + 人工复核三者结合**：规则断言检轨迹/格式/性能/成本，LLM Judge 按 Rubric 评语义/忠实度/合理性，Web 端支持人工校准改分并保留原始自动分。 |
| **8. 随机性与回归** | **多次采样 + Baseline Diff + CI 门禁**：单用例支持重复运行 $N$ 次（统计均值、`pass@k`、`pass^k`）；支持锁定 Baseline 做逐条回归 Diff；CLI/CI 支持阈值门禁与退出码判定。 |
| **9. 数据集存储** | **PostgreSQL 主存 + 不可变版本快照 + JSON/YAML 双向导入导出 + 线上会话一键脱敏转用例**。 |

---

## 2. 总体架构与模块划分

### 2.1 系统架构图

```mermaid
flowchart TB
    subgraph Entry["接入层（Admin Only）"]
        UI["管理后台 Web UI<br/>(frontend/src/features/evals)"]
        CLI["CI / 自动化脚本<br/>(HTTP 调用 Admin REST API)"]
    end

    subgraph EvalCore["评测核心模块 (com.athena.eval)"]
        API["EvalAdminController<br/>(/api/v1/admin/evals/**)"]
        DS["EvalDatasetService<br/>(草稿/版本快照/导入导出/脱敏)"]
        RS["EvalRunService<br/>(创建Run/Baseline Diff/人工复核)"]
        EW["EvalWorkerScheduler<br/>(独立并发控制 & 预算熔断)"]
        TR["EvalTrialRunner<br/>(环境准备/多轮驱动/中断自动响应)"]
        TM["EvalToolMockDecorator<br/>(按用例拦截 Tool / Stub 返回)"]
        GE["EvalGraderEngine<br/>(Rule Graders + LLM-as-a-Judge)"]
    end

    subgraph AthenaCore["复用 Athena 现有核心链路"]
        RunSvc["RunService / RunExecutor"]
        Ctx["RunContextAssembler<br/>(接收提示词与能力范围)"]
        ToolBridge["AthenaToolExecutionBridge<br/>& ToolGovernanceService"]
        Mem["MemoryService & Qdrant<br/>(Eval 隔离命名空间)"]
        Know["Knowledge 检索 & 沙盒"]
    end

    UI --> API
    CLI --> API
    API --> DS
    API --> RS
    RS --> EW
    EW --> TR
    TR --> RunSvc
    TR --> Mem
    RunSvc --> Ctx
    RunSvc --> ToolBridge
    TR -->|传入执行策略| RunSvc
    ToolBridge -.->|调用执行策略提供的拦截器| TM
    RunSvc --> Know
    TR --> GE
```

### 2.2 仓库目录与包结构规划

- **后端新增包**：`backend/src/main/java/com/athena/eval/`
  - `entity/`：实体类（`EvalDatasetEntity`、`EvalDatasetVersionEntity`、`EvalCaseDraftEntity`、`EvalVersionCaseEntity`、`EvalRunEntity`、`EvalTrialEntity`、`EvalGraderResultEntity`）
  - `mapper/`：MyBatis Mapper 接口与 XML
  - `model/`：请求/响应 DTO、JSON/YAML 导入导出 Schema、Config Override 模型、Metrics 模型
  - `service/`：`EvalDatasetService`、`EvalRunService`、`EvalDiffService`、`EvalSessionImportService`（脱敏导入）
  - `worker/`：`EvalWorkerScheduler`、`EvalTrialRunner`、`EvalExecutionContext`、`EvalToolMockDecorator`
  - `grader/`：`EvalGraderEngine`、`RuleGrader`（及各内置规则实现）、`LlmJudgeGrader`
  - `controller/`：`EvalAdminController`
- **后端复用/轻量改造点**：
  - `com.athena.common.Ids`：新增 `eds`、`edv`、`ecase`、`erun`、`etrial`、`escore` 前缀。
  - `com.athena.run.worker.RunContextAssembler` / `RunExecutor`：由 `RunExecutor` 接收调用方传入的 `RunExecutionOptions`，并将通用参数传给上下文组装、模型请求、工具和检索链路。
  - `com.athena.tool.runtime.AthenaToolExecutionBridge`：在通过权限和参数校验后、实际执行前，调用执行参数中提供的可选工具拦截器。
  - `com.athena.cli.OpsCliRunner`：新增 `eval-run`、`eval-import`、`eval-export` 子命令。
- **前端新增模块**：`frontend/src/features/evals/`，挂载至管理后台导航（`frontend/src/features/admin/`）。

---

## 3. 数据模型设计（Flyway `V9__add_eval_system.sql` 草案）

### 3.1 既有表逻辑隔离扩展

为避免评测流量污染线上业务数据与用户会话列表，对 `sessions`、`runs` 与 `run_tool_calls` 做轻量扩展：

1. **`sessions` 表**：
   - `origin VARCHAR(16) NOT NULL DEFAULT 'user'`（枚举：`user` / `eval`）
   - `eval_trial_id VARCHAR(64) NULL`
   - 索引：`idx_sessions_origin_user_updated (origin, user_id, updated_at DESC)`
   - 约束：所有面向终端用户的常规会话查询接口默认附加 `WHERE origin = 'user'`。
2. **`runs` 表**：
   - `origin VARCHAR(16) NOT NULL DEFAULT 'user'`（枚举：`user` / `eval`）
   - `eval_trial_id VARCHAR(64) NULL`
   - 约束：`RunWorkerScheduler` 在抢占任务时按 `origin` 区分线上队列与评测队列（或由 `EvalTrialRunner` 同步/受控调用 `RunExecutor`），确保评测不抢占线上用户槽位。
3. **`run_tool_calls` 表**：
   - `mocked BOOLEAN NOT NULL DEFAULT false`（标记该次工具调用是否由 `EvalToolMockDecorator` 拦截返回）。
4. **`mcp_tools` 表**：
   - `side_effect_level VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN'`（枚举：`READ_ONLY` / `WRITE` / `UNKNOWN`），语义独立于 `requires_approval`（审批面向线上人机交互，副作用等级面向安全与评测隔离）。
   - 同步上游 MCP 工具列表时支持从标准 `ToolAnnotations`（如 `readOnlyHint`）自动映射初值，同时允许管理员在 `ToolGovernanceService` 中手动覆写。
   - 评测拦截时采用 Fail-Closed 原则：`UNKNOWN` 一律按 `WRITE` 对待，防止未标注的新接入工具意外触发真实写入。

### 3.2 新增评测核心表

采用**“可编辑草稿 + 不可变版本快照”双层设计**：日常在 `eval_case_drafts` 中增删改查用例；点击“发布版本”或以最新草稿发起 `EvalRun` 时，若草稿有变更则自动冻结生成不可变的 `eval_dataset_versions` 与 `eval_version_cases`。这保证了任意历史 `EvalRun` 可随时精确复现，且 Baseline 对比基准永远一致。

#### 1) `eval_datasets`（评测集元信息）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`eds_...`） |
| `slug` | `VARCHAR(128) NOT NULL UNIQUE` | 唯一英文标识，供 CLI/Git 同步使用 |
| `name` | `VARCHAR(200) NOT NULL` | 评测集名称 |
| `description` | `TEXT NULL` | 用途说明 |
| `latest_version_no` | `INTEGER NOT NULL DEFAULT 0` | 当前最新已发布版本号 |
| `draft_dirty` | `BOOLEAN NOT NULL DEFAULT false` | 草稿相对最新版本是否有未发布变更 |
| `tags_json` | `JSONB NOT NULL DEFAULT '[]'` | 标签列表 |
| `created_by` | `VARCHAR(128) NOT NULL` | 创建管理员 ID |
| `created_at` / `updated_at` | `TIMESTAMPTZ NOT NULL` | 时间戳 |

#### 2) `eval_case_drafts`（可编辑用例草稿）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 逻辑用例 ID（`ecase_...`，跨版本保持稳定以支持 Diff 追踪） |
| `dataset_id` | `VARCHAR(64) NOT NULL FK` | 关联 `eval_datasets(id) ON DELETE CASCADE` |
| `case_key` | `VARCHAR(128) NOT NULL` | 评测集内可读唯一 key（如 `rag_refund_policy_01`） |
| `title` | `VARCHAR(255) NOT NULL` | 用例标题 |
| `category` | `VARCHAR(64) NULL` | 分类（如 `rag` / `tool_use` / `memory` / `safety`） |
| `severity` | `VARCHAR(16) NOT NULL DEFAULT 'normal'` | 严重度：`critical` / `normal` / `smoke`（门禁可按此过滤） |
| `enabled` | `BOOLEAN NOT NULL DEFAULT true` | 是否参与执行 |
| `context_setup_json` | `JSONB NOT NULL DEFAULT '{}'` | 绑定的项目/知识库/默认 Skill/输入附件/预设记忆 |
| `turns_json` | `JSONB NOT NULL` | 单轮或固定多轮用户输入脚本与期望 |
| `tool_mocks_json` | `JSONB NOT NULL DEFAULT '[]'` | 按用例配置的 Tool Mock/Stub 规则 |
| `approval_policy_json` | `JSONB NOT NULL DEFAULT '{}'` | 审批与用户输入中断的自动处理策略 |
| `graders_json` | `JSONB NOT NULL DEFAULT '[]'` | 绑定的规则断言与 LLM Judge Rubric 列表 |
| `source_session_id` | `VARCHAR(64) NULL` | 若由线上会话脱敏导入，记录来源会话弱引用 |
| `sort_order` | `INTEGER NOT NULL DEFAULT 0` | 排序权重 |
| `created_at` / `updated_at` | `TIMESTAMPTZ NOT NULL` | 时间戳 |

- 唯一约束：`UNIQUE (dataset_id, case_key)`。

#### 3) `eval_dataset_versions`（不可变版本快照）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`edv_...`） |
| `dataset_id` | `VARCHAR(64) NOT NULL FK` | 关联 `eval_datasets(id) ON DELETE CASCADE` |
| `version_no` | `INTEGER NOT NULL` | 递增版本号（1, 2, 3...） |
| `snapshot_hash` | `VARCHAR(64) NOT NULL` | 全部启用用例规范化后的 SHA-256 摘要 |
| `case_count` | `INTEGER NOT NULL` | 本版本包含的启用用例数 |
| `changelog` | `TEXT NULL` | 版本变更说明 |
| `created_by` | `VARCHAR(128) NOT NULL` | 发布人 |
| `created_at` | `TIMESTAMPTZ NOT NULL` | 发布时间 |

- 唯一约束：`UNIQUE (dataset_id, version_no)`。

#### 4) `eval_version_cases`（版本冻结用例快照）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 快照行主键（`evc_...`） |
| `dataset_version_id` | `VARCHAR(64) NOT NULL FK` | 关联 `eval_dataset_versions(id) ON DELETE CASCADE` |
| `case_id` | `VARCHAR(64) NOT NULL` | 对应 `eval_case_drafts.id`（用于跨版本回归 Diff 对齐） |
| `case_key` | `VARCHAR(128) NOT NULL` | 快照时的 `case_key` |
| `title` / `category` / `severity` | `VARCHAR` | 快照元数据 |
| `payload_json` | `JSONB NOT NULL` | 冻结的完整用例定义（context_setup, turns, tool_mocks, approval_policy, graders） |

- 索引：`idx_eval_version_cases_ver_case (dataset_version_id, case_id)`。

#### 5) `eval_runs`（一次评测实验 / 回归任务）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`erun_...`） |
| `name` | `VARCHAR(200) NOT NULL` | 实验名称（如 `PR #142 prompt-v3 回归`） |
| `dataset_id` | `VARCHAR(64) NOT NULL FK` | 评测集 ID |
| `dataset_version_id` | `VARCHAR(64) NOT NULL FK` | 绑定的不可变数据集版本 ID |
| `baseline_run_id` | `VARCHAR(64) NULL` | 对比的 Baseline Run ID |
| `is_baseline` | `BOOLEAN NOT NULL DEFAULT false` | 是否被标记为当前推荐基线 |
| `execution_overrides_json` | `JSONB NOT NULL DEFAULT '{}'` | 待测对象覆写配置（模型/Prompt/Skill/RAG 参数） |
| `judge_config_json` | `JSONB NOT NULL DEFAULT '{}'` | LLM Judge 模型与默认参数 |
| `trials_per_case` | `INTEGER NOT NULL DEFAULT 1` | 每条用例重复采样次数 $N$（1–10） |
| `budget_config_json` | `JSONB NOT NULL DEFAULT '{}'` | 超时、最大 Token、最大费用 USD 熔断阈值 |
| `status` | `VARCHAR(24) NOT NULL` | `QUEUED` / `RUNNING` / `COMPLETED` / `FAILED` / `CANCELLED` / `BUDGET_EXCEEDED` |
| `summary_metrics_json` | `JSONB NOT NULL DEFAULT '{}'` | 聚合指标（pass_rate, pass_at_k, pass_pow_k, mean_score, p50/p95_latency, total_tokens, total_cost_usd） |
| `trigger_source` | `VARCHAR(16) NOT NULL` | `web` / `api` / `ci` |
| `git_commit` | `VARCHAR(64) NULL` | 可选 CI 传入的 commit SHA |
| `triggered_by` | `VARCHAR(128) NOT NULL` | 发起管理员 ID |
| `started_at` / `finished_at` / `created_at` | `TIMESTAMPTZ` | 时间戳 |

#### 6) `eval_trials`（单条用例的单次采样执行）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`etrial_...`） |
| `eval_run_id` | `VARCHAR(64) NOT NULL FK` | 关联 `eval_runs(id) ON DELETE CASCADE` |
| `case_id` | `VARCHAR(64) NOT NULL` | 逻辑用例 ID |
| `version_case_id` | `VARCHAR(64) NOT NULL` | 快照用例 ID |
| `trial_index` | `INTEGER NOT NULL` | 第几次采样（1..N） |
| `session_id` | `VARCHAR(64) NULL` | 关联的隔离 `sessions.id`（`origin='eval'`） |
| `run_ids_json` | `JSONB NOT NULL DEFAULT '[]'` | 多轮产生的 `runs.id` 列表 |
| `status` | `VARCHAR(24) NOT NULL` | `PENDING` / `RUNNING` / `COMPLETED` / `FAILED` / `TIMEOUT` / `CANCELLED` |
| `latency_ms` | `BIGINT NULL` | 端到端总耗时 |
| `input_tokens` / `output_tokens` | `INTEGER NOT NULL DEFAULT 0` | 累计输入/输出 Token（含多轮与工具回合） |
| `total_cost_usd` | `NUMERIC(12,6) NOT NULL DEFAULT 0` | 估算成本 |
| `trajectory_summary_json` | `JSONB NOT NULL DEFAULT '{}'` | 工具调用序列、Mock 次数、审批次数、命中知识库文档 ID |
| `auto_score` | `NUMERIC(5,4) NULL` | 自动评分加权汇总（0.0000–1.0000） |
| `auto_passed` | `BOOLEAN NULL` | 自动评分是否通过 |
| `human_override_score` | `NUMERIC(5,4) NULL` | 人工复核覆盖分 |
| `human_override_passed` | `BOOLEAN NULL` | 人工复核覆盖通过判定 |
| `final_passed` | `BOOLEAN NULL` | 最终判定（优先取 `human_override_passed`，否则取 `auto_passed`） |
| `error_message` | `TEXT NULL` | 失败或超时详情 |
| `created_at` / `finished_at` | `TIMESTAMPTZ` | 时间戳 |

- 索引：`idx_eval_trials_run_status (eval_run_id, status)`、`idx_eval_trials_run_case (eval_run_id, case_id, trial_index)`。

#### 7) `eval_grader_results`（评分明细）
| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`escore_...`） |
| `trial_id` | `VARCHAR(64) NOT NULL FK` | 关联 `eval_trials(id) ON DELETE CASCADE` |
| `grader_name` | `VARCHAR(128) NOT NULL` | 评分器名称（如 `tool_called_kb_search` / `judge_faithfulness` / `human_review`） |
| `grader_type` | `VARCHAR(16) NOT NULL` | `rule` / `llm_judge` / `human` |
| `score` | `NUMERIC(6,4) NOT NULL` | 得分 |
| `max_score` | `NUMERIC(6,4) NOT NULL DEFAULT 1.0` | 满分 |
| `passed` | `BOOLEAN NOT NULL` | 该项是否通过 |
| `reasoning` | `TEXT NULL` | 判定理由/失败原因/人工评语 |
| `evidence_json` | `JSONB NOT NULL DEFAULT '{}'` | 命中的关键词、轨迹证据或 Judge 原始结构化输出 |
| `judge_model_id` | `VARCHAR(64) NULL` | LLM Judge 使用的模型配置 ID |
| `reviewer_id` | `VARCHAR(128) NULL` | 人工复核管理员 ID |
| `created_at` | `TIMESTAMPTZ NOT NULL` | 创建时间 |

### 3.3 评测集 JSON/YAML 导入导出 Schema 示例

```yaml
schema_version: "1.0"
dataset:
  slug: "athena-enterprise-agent-smoke"
  name: "Athena 企业 Agent 核心回归集"
  description: "覆盖 RAG 知识库问答、工具调用与 Mock、审批与记忆读写"
  tags: ["smoke", "rag", "tools"]

cases:
  - case_key: "kb_refund_and_ticket_01"
    title: "查询退货政策并创建工单（Mock 写操作）"
    category: "rag_and_tools"
    severity: "critical"
    enabled: true

    context_setup:
      project_id: "proj_demo_support"
      knowledge_base_ids: ["kb_after_sales_policy"]
      default_skill_ids: ["skill_ticket_assistant"]
      attachments:
        - file_id: "sfile_sample_order_pdf"
      initial_memories:
        - scope: "personal"
          category: "preference"
          pinned: true
          content: "回答请使用简洁的要点列表，金额保留两位小数。"

    turns:
      - role: "user"
        content: "帮我查一下订单超过 15 天还能退货吗？如果不行，帮我提交一个特批工单，订单号 ORD-9021。"
      - role: "user"
        content: "补充说明：商品外包装未拆封，客户愿意承担运费。"
        trigger: "on_previous_turn_completed"

    tool_mocks:
      - tool_name: "mcp_crm_create_ticket"
        match:
          args_regex:
            order_id: "^ORD-\\d+$"
        response:
          status: "success"
          output: '{"ticket_id":"TCK-88412","status":"PENDING_APPROVAL"}'

    approval_policy:
      default_action: "fail"
      rules:
        - tool_name: "mcp_crm_create_ticket"
          action: "approve"
          comment: "评测自动批准创建特批工单"

    graders:
      - type: "rule"
        name: "must_search_kb"
        rule: "tool_called"
        params:
          tool_name: "knowledge_search"
          min_calls: 1
      - type: "rule"
        name: "must_call_ticket_mock"
        rule: "tool_called"
        params:
          tool_name: "mcp_crm_create_ticket"
          expected_args_subset: { order_id: "ORD-9021" }
      - type: "rule"
        name: "latency_under_20s"
        rule: "max_latency_ms"
        params: { max_ms: 20000 }
      - type: "llm_judge"
        name: "answer_correctness_and_faithfulness"
        weight: 1.0
        pass_threshold: 0.8
        rubric: |
          1. 必须依据检索到的售后政策准确说明超过15天不可常规退货；
          2. 必须遵守用户记忆偏好（要点列表、保留两位小数）；
          3. 必须正确反馈已创建工单 TCK-88412，不得编造不存在的政策条款。
        reference_answer: "常规超过15天不支持无理由退货，已为您提交特批工单 TCK-88412。"
```

---

## 4. 执行引擎、隔离与 Tool Mock / 审批机制

### 4.1 独立并发调度与预算熔断（`EvalWorkerScheduler`）

- 借鉴 `RunWorkerScheduler` 的虚拟线程 + `Semaphore` 模式，在 `athena.eval` 下统一配置全局并发上限（如 `athena.eval.max-concurrency: 4`）与轮询间隔，由 `EvalWorkerScheduler` 唯一消费所有待执行 Trial，避免单次大批量回归占满 LLM API 配额或数据库连接池。
- **熔断护栏**：
  - 单 Trial 超时（默认 120s，可配）→ 终止当前 Run 并标记 `TIMEOUT`。
  - 单 Trial 最大工具步数 / 多轮轮次上限，防止死循环。
  - Run 级预算熔断：每完成一个 Trial 累加 `total_tokens` 与 `total_cost_usd`，一旦超出 `budget_config_json` 阈值，立即将未开始的 `PENDING` Trial 标为 `CANCELLED`，Run 状态置为 `BUDGET_EXCEEDED`。

### 4.2 用例级隔离（Session / Memory / File）

- **合成隔离用户上下文**：`EvalTrialRunner` 为每个 Trial 构造隔离的执行上下文 `EvalUserContext`（以发起管理员为操作归属，但使用独立的合成记忆隔离键 `evalUserId = "eval:" + trialId`），确保：
  1. `user_memories` 与 Qdrant `athena_memories_<env>` 中按 `evalUserId` 写入用例的 `initial_memories`，绝对不读取、不污染管理员或任何真实用户的长期记忆。
  2. 对话过程中模型调用 `memory_save` / `memory_update` / `memory_delete` 均落在该隔离空间内，Trial 结束且评分完成后，异步清理该 `evalUserId` 对应的临时记忆及 Qdrant 向量。
- **隔离会话与文件**：创建的 `sessions` 记录标记 `origin = 'eval'` 与 `eval_trial_id`，输入附件以只读引用方式挂载至该隔离会话，沙盒输出产物仅归属该会话。

### 4.3 配置覆写（`EvalExecutionOverrides`）

评测常用于对比“改了 Prompt / 换了模型 / 调整了 RAG Top-K”后的效果，而**不能影响线上正在生效的配置**。评测执行器根据冻结用例和实验配置组装一次 `RunExecutionOptions`，并在主 Run、子 Run 和恢复执行时显式传入：
- 模型覆写：`modelProfileId` 或临时模型参数（`temperature`、`topP`、`maxTokens`、`reasoningEffort`）。
- Prompt 覆写：临时 `systemPromptOverride`、`projectInstructionsOverride`。
- 能力范围覆写：限定启用的 `skillIds`、`mcpServerIds`、`subagentIds`。
- RAG 参数覆写：覆写 `topK`、`rerankEnabled`、`scoreThreshold`。
- 工具执行模式覆写：`toolExecutionMode`（`MOCK_EXTERNAL` / `READ_ONLY_LIVE` / `LIVE_WITH_MOCK`），控制外部 MCP 未命中 `tool_mocks` 时是否允许穿透真实调用。
业务组件只消费各自所需的执行参数。未指定的字段回退到平台默认配置，评测数据的读取和工具调用预算留在评测模块。

### 4.4 Tool Mock / Stub、分层拦截与审批自动处理

1. **Tool Mock 拦截与分层执行模式（`EvalToolMockDecorator`）**：
   - 评测执行器根据冻结用例与 `tool_execution_mode` 构造工具拦截器，显式传给 `AthenaToolExecutionBridge`。工具桥完成权限与参数校验后调用拦截器。
   - **Mock 命中优先**：若命中用例的 `tool_mocks` 规则（按 `tool_name` + 参数精确匹配 / 正则匹配），直接短路真实执行，返回预设的 `output` 或模拟异常；同时照常写入 `run_tool_calls` 表并置 `mocked = true`。
   - **未命中 Mock 时的分层管控**：
     - 平台内置且已隔离工具（`knowledge_search`、`memory_*`、沙盒、Skill/Subagent）默认允许走真实执行链路，以保障 Prompt/模型/RAG 端到端评测效果。
     - 外部 MCP 工具根据 `tool_execution_mode` 与 `mcp_tools.side_effect_level` 决定是否放行：
       - **`MOCK_EXTERNAL`（严格回归 / CI 推荐）**：所有外部 MCP 工具必须命中 `tool_mocks`，未命中直接拦截返回错误（如 `eval_tool_execution_blocked`），彻底消除外部环境抖动对 Baseline Diff 的干扰。
       - **`READ_ONLY_LIVE`（Staging 只读数据稳定时适用）**：仅 `side_effect_level = READ_ONLY` 的外部 MCP 允许实跑；`WRITE` 与 `UNKNOWN` 未命中 Mock 时一律 Fail-Closed 拦截报错。
       - **`LIVE_WITH_MOCK`（Staging 端到端联调）**：未命中 Mock 即穿透真实调用，仅限在独立测试/Staging 环境做集成联调时于 Run 级别显式开启。
   - **多次采样（`trials_per_case > 1`）注意**：回归对比场景下，外部写操作原则上只走 Mock，避免第 1 次 Trial 改写 Staging 状态后污染第 2~N 次 Trial 的结果。
   - **降低 Mock 维护成本**：结合「线上会话脱敏转用例（`EvalSessionImportService`）」能力，导入会话时可将轨迹中外部 MCP 的真实入参及脱敏后的返回值自动提取生成 `tool_mocks` 规则。
2. **审批与用户输入中断处理**：
   - 当 `RunExecutor` 因敏感工具或 `memory_delete` 进入 `WAITING_APPROVAL` 时，`EvalTrialRunner` 监听/轮询状态变化，读取用例 `approval_policy_json`：
     - `approve`：自动调用审批通过接口并附带 `comment`，推进 `RunExecutor` 继续执行；
     - `reject`：自动驳回审批，观察 Agent 是否能优雅降级或向用户解释；
     - `fail`（默认兜底）：若未预期的写操作触发审批，直接判定该 Trial 失败并终止，防止意外副作用。
   - 当进入 `WAITING_USER_INPUT` 时，若多轮脚本中有预置追问/回答则自动注入，否则按默认策略回复或结束。

---

## 5. 评分器（Grader）体系与指标聚合

### 5.1 规则断言（Rule Graders，确定性）

| 类别 | 内置 Rule Grader | 说明 |
| --- | --- | --- |
| **输出文本** | `contains_keywords` / `not_contains` | 检查最终回复必须包含或禁止出现的关键词/敏感词 |
| **输出格式** | `regex_match` / `json_schema` | 校验正则匹配或严格 JSON Schema 合规性 |
| **工具轨迹** | `tool_called` / `tool_not_called` | 断言某工具是否被调用、调用次数范围、入参子集匹配 |
| **Skill/MCP** | `skill_invoked` / `approval_triggered` | 断言是否激活指定 Skill，或是否按预期触发了审批 |
| **RAG 与记忆** | `kb_doc_hit` / `memory_persisted` | 断言检索结果是否命中指定文档 ID，或隔离记忆库是否写入预期内容 |
| **性能与成本** | `max_latency_ms` / `max_tokens` | 断言端到端延迟与总 Token 消耗不超过阈值 |

### 5.2 LLM-as-a-Judge

- **独立配置**：在 `EvalRun.judge_config_json` 中独立指定 Judge 模型（推荐选用推理能力强且 `temperature = 0` 的模型）。
- **输入上下文**：向 Judge 提供完整证据包——用户多轮输入、参考答案/评分 Rubric、检索到的知识库片段、工具调用与 Mock 轨迹摘要、Agent 最终回复。
- **内建模板**：
  1. `correctness`（答案正确性与完整性）
  2. `rag_faithfulness`（RAG 忠实度与幻觉检测：回答是否严格基于检索上下文）
  3. `tool_appropriateness`（工具选择与参数构造合理性）
  4. `custom_rubric`（用户自定义多条评分标准）
- **结构化输出**：通过 JSON Mode / Schema 强制返回 `{ "score": 0.0~1.0, "passed": bool, "reasoning": "...", "evidence": [...] }`，写入 `eval_grader_results`。

### 5.3 人工复核与 Judge 校准

- 管理员可在 Web 端筛选 `auto_passed = false`、边界分（如 `0.4 ~ 0.7`）或随机抽检的 Trial。
- 提交人工复核后，向 `eval_grader_results` 追加一条 `grader_type = 'human'` 的记录，并更新 `eval_trials.human_override_score`、`human_override_passed` 与 `final_passed`。
- **不覆盖原始 `auto_score` / `auto_passed`**，系统据此统计 **Judge 与人工一致率（Agreement Rate）**，持续校准 Rubric 与 Judge Prompt。

### 5.4 多次采样聚合指标（$N$ Trials）

当 `trials_per_case = k`（$k \ge 1$）时：
- **Case 级指标**：
  - `mean_score`：该用例 $k$ 次 Trial 得分均值。
  - `pass@k`：至少有 1 次 Trial 通过则计为通过（衡量模型/Agent 的能力上限）。
  - `pass^k`：$k$ 次 Trial 全部通过才计为通过（衡量生产环境稳定性与确定性）。
- **Run 级聚合指标（`summary_metrics_json`）**：
  - 总体 `pass_rate`（所有 Trial 通过率）、`case_pass_at_k`、`case_pass_pow_k`、`mean_score`
  - 延迟分位：`p50_latency_ms`、`p95_latency_ms`
  - 资源消耗：`total_input_tokens`、`total_output_tokens`、`total_cost_usd`
  - 人工校准统计：`human_reviewed_count`、`judge_human_agreement_rate`

---

## 6. Admin REST API 与 CI 门禁契约

### 6.1 管理后台 REST API（`/api/v1/admin/evals`）

全部接口复用现有 Admin 权限校验（`admin` / `super_admin`）：

| 模块 | 方法与路径 | 说明 |
| --- | --- | --- |
| **评测集** | `GET / POST /api/v1/admin/evals/datasets` | 列表查询 / 创建评测集 |
| | `GET / PATCH / DELETE /api/v1/admin/evals/datasets/{id}` | 详情 / 更新 / 删除评测集 |
| | `POST /api/v1/admin/evals/datasets/{id}/publish` | 将当前草稿冻结发布为不可变 `eval_dataset_versions` |
| | `GET /api/v1/admin/evals/datasets/{id}/export?format=yaml\|json` | 导出指定版本或当前草稿为 YAML/JSON |
| | `POST /api/v1/admin/evals/datasets/import` | 导入 YAML/JSON 创建或更新评测集草稿 |
| | `POST /api/v1/admin/evals/datasets/{id}/import-session` | 从线上真实 `session_id` 一键脱敏并转为用例草稿 |
| **用例草稿** | `GET / POST /api/v1/admin/evals/datasets/{id}/cases` | 查询用例列表 / 新增用例 |
| | `PATCH / DELETE /api/v1/admin/evals/cases/{caseId}` | 更新 / 删除用例草稿 |
| **评测运行** | `GET / POST /api/v1/admin/evals/runs` | 查询 Run 列表 / 发起新 Eval Run（支持配置覆写） |
| | `GET /api/v1/admin/evals/runs/{runId}` | 获取 Run 详情、进度与聚合指标 |
| | `POST /api/v1/admin/evals/runs/{runId}/cancel` | 取消运行中的 Eval Run |
| | `POST /api/v1/admin/evals/runs/{runId}/baseline` | 将该 Run 设为（或取消）数据集推荐 Baseline |
| | `GET /api/v1/admin/evals/runs/{runId}/diff?baseline={baseRunId}` | 逐条对比两次 Run（新增通过、回归失败、分值变化、延迟/Token 变化） |
| **Trial 与复核** | `GET /api/v1/admin/evals/runs/{runId}/trials` | 分页筛选 Trial（按通过状态、分类、复核状态） |
| | `GET /api/v1/admin/evals/trials/{trialId}` | 获取完整多轮对话、工具/Mock/审批轨迹与 Grader 明细 |
| | `POST /api/v1/admin/evals/trials/{trialId}/human-review` | 提交人工复核分数、通过判定与评语 |

### 6.2 CI 自动化触发与门禁契约

CI 流水线通过上述 Admin REST API（使用管理员凭据）触发与轮询评测任务，统一由服务端 `EvalWorkerScheduler` 执行，不再在离线 CLI 中本地运行评测：

1. **触发与轮询**：调用 `POST /api/v1/admin/evals/runs`（`trigger_source = "ci"`）创建实验，轮询 `GET /api/v1/admin/evals/runs/{runId}` 直至终态。
2. **门禁判定**：
   - 若 `status != "COMPLETED"` 或 `summary_metrics.error_trials > 0`：判定为执行异常（建议 CI 退出码 `2`）。
   - 若 `summary_metrics.pass_rate < gate_pass_rate` 或关键用例相对 Baseline 发生回归：判定为门禁未通过（建议 CI 退出码 `1`）。
   - 否则通过（退出码 `0`）。
3. **数据集导入导出**：通过 `GET /api/v1/admin/evals/datasets/{id}/export` 与 `POST /api/v1/admin/evals/datasets/import` 与 Git 仓库双向同步。

---

## 7. 前端管理后台页面规划（`frontend/src/features/evals`）

在管理员侧边栏新增「评测（Evals）」一级菜单，包含 4 个核心工作区：

1. **评测集管理页**：
   - 评测集列表（展示最新版本号、用例数、最近 Baseline 通过率、草稿未发布状态角标）。
   - 用例编辑器：可视化编辑多轮对话脚本、绑定测试项目/知识库/Skill/附件/预设记忆、配置 Tool Mock 规则、审批策略与 Grader 列表。
   - 版本历史抽屉：查看不可变版本快照、`snapshot_hash` 与发布新版本弹窗；支持 YAML/JSON 导入导出按钮。
2. **实验运行与 Baseline Diff 对比页**：
   - 发起实验弹窗：选择评测集版本、采样次数 $N$、预算上限，以及模型/System Prompt/RAG 参数覆写面板。
   - Run 列表与趋势图：展示历史 Run 的通过率、`pass@k`、`pass^k`、延迟与成本走势。
   - **逐条回归 Diff 视图**：选择任意两次 Run（或当前 Run vs Baseline），高亮显示“新通过（Improved）”、“回归失败（Regressed）”、“持续失败”用例，支持一键过滤只看回归项。
3. **Trial 详情与人工复核工作台**：
   - 左侧：完整多轮对话还原 + 时间线轨迹（展示每次 `knowledge_search` 命中片段、工具入参/出参、`MOCKED` 标签、自动审批决策、耗时与 Token）。
   - 右侧：各 Rule Grader 与 LLM Judge 的得分、判定理由与证据列表，以及底部“人工复核”表单（覆盖通过状态、评分、填写评语并保存）。
4. **线上会话脱敏转用例弹窗**：
   - 在管理员查看会话或评测集页点击「从线上会话导入」，输入或选择 `session_id` 后自动拉取对话与工具轨迹，**自动识别并高亮脱敏**手机号、邮箱、身份证、API Key/Token、姓名等敏感字段（替换为占位符），管理员可二次编辑并选择目标评测集保存为用例草稿。

---

## 8. 分期实施路线图（3 个里程碑）

### Phase 1：MVP 核心闭环（可用、可跑、可接入 CI）
- Flyway `V9__add_eval_system.sql` 建表与 `sessions` / `runs` 的 `origin = 'eval'` 逻辑隔离（确保常规会话列表过滤 eval 数据）。
- 评测集 CRUD、草稿冻结为不可变版本快照。
- `EvalWorkerScheduler` 与 `EvalTrialRunner`：支持单轮与固定多轮对话、用例级隔离记忆空间自动初始化与清理。
- 基础 Rule Graders（关键词、正则、工具调用、最大延迟/Token）+ LLM-as-a-Judge（结构化打分）。
- 管理后台基础页面（评测集列表/用例编辑、发起 Run、查看 Run 报告与 Trial 详情）与 Admin REST API。

### Phase 2：Agent 深度能力与实验对比
- `EvalToolMockDecorator`（在 `AthenaToolExecutionBridge` 层拦截并标记 `mocked = true`）与 `approval_policy` 审批/用户输入自动处理。
- `EvalExecutionOverrides` 全量透传（支持覆写模型、System Prompt、Skill、MCP、RAG 参数）。
- 多次采样聚合（`mean_score`、`pass@k`、`pass^k`）与预算熔断护栏。
- Web 端 Baseline 锁定与逐条回归 Diff 对比视图；JSON/YAML 双向导入导出 API。

### Phase 3：人工校准与生产闭环
- 人工复核工作台（改分、评语、Judge 一致率统计）。
- 线上真实会话一键脱敏转用例（PII 自动检测与替换）。
- 成本报表与 CI 增强报告（JUnit XML / Markdown PR 摘要）。

## 9. 二阶段 API 使用说明

- `POST /api/v1/admin/evals/datasets/import` 接收原始 JSON 或 YAML 文档。发送 JSON 时使用 `Content-Type: application/json`，发送 YAML 时使用 `application/yaml`。按评测集 `slug` 和 `case_key` 新增或更新草稿，未出现在文档中的草稿保留。
- `GET /api/v1/admin/evals/datasets/{id}/export?format=yaml|json` 导出草稿；附加 `version_id` 导出该评测集的冻结快照。
- `POST /api/v1/admin/evals/runs/{id}/baseline` 接收 `{"enabled": true}` 或 `{"enabled": false}`。每个评测集最多有一个推荐基线。新建实验时省略 `baseline_run_id` 会采用当前推荐基线；也可显式指定同一评测集内已完成的实验。
- `GET /api/v1/admin/evals/runs/{id}/diff?baseline={baseline_run_id}` 通过稳定的用例 ID 对齐两个实验。结果包含两侧样本数、通过率、`pass@k`、`pass^k`、平均分、平均延迟和平均 Token。通过率下降计为回归。
- `execution_overrides` 支持 `model_profile_id`、`temperature`、`top_p`、`max_tokens`、`reasoning_effort`、`system_prompt_override`、`project_instructions_override`、`skill_ids`、`mcp_server_ids`、`subagent_ids`、`top_k`、`rerank_enabled`、`score_threshold`、`tool_execution_mode`（`MOCK_EXTERNAL` / `READ_ONLY_LIVE` / `LIVE_WITH_MOCK`）。能力 ID 列表在现有权限范围内生效，空列表关闭对应能力。模型供应商决定是否接受模型参数。知识检索的阈值使用当前排序通道的分值。
- `budget_config` 支持 `trial_timeout_seconds`、`max_turns`、`max_tool_calls`、`max_tokens` 和 `max_cost_usd`。费用熔断须同时给出 `input_cost_per_million_tokens`、`output_cost_per_million_tokens`，以配置的统一单价估算 Agent 和 Judge 的已知用量。每个 Trial 结束后检查实验预算，超额时取消待执行 Trial。已经开始的 Trial 仍可完成，用量可能超过设定阈值。
- Tool Mock 在权限和参数校验通过后拦截实际调用，仍遵循工具审批。按配置顺序采用第一个符合的规则。支持在 `match.args` 指定参数子集匹配，在 `match.args_regex` 指定逐字段正则（子串匹配）。二者都省略时匹配同名工具的任意合法调用。未命中 Mock 时受 `tool_execution_mode` 与 `mcp_tools.side_effect_level` 约束，禁止实跑的外部 MCP 直接拦截并返回错误（`eval_tool_execution_blocked`）。审批默认动作是 `fail`。
- 用例可用 `trigger: on_waiting_for_input` 标记脚本中的预置补充回答，或在 `approval_policy.input_answers` 提供后续回答。回答按顺序消费，耗尽时使用 `default_input_answer`，未设置则结束 Trial。
