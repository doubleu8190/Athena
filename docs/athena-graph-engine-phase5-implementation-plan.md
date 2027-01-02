> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena Graph Engine 阶段 5 实施方案（Eval 评测闭环重构）

## 1. 架构重构决策（推翻与替换范围）

基于阶段 1~4 已落地的 Pregel 图内核、PostgreSQL Checkpointer、TimeTravel 分叉原语与 Graph Studio，以及当前 `com.athena.eval` 模块的实现现状，阶段 5 对现有 Eval 架构的五处核心耦合进行彻底替换：

| 现有实现与局限 | 阶段 5 替换方案 |
| :--- | :--- |
| [EvalTrialRunner.java](../backend/src/main/java/com/athena/eval/worker/EvalTrialRunner.java) 每次 Trial 均创建空会话并从第 1 轮 `EvalTurn` 逐轮重跑；[EvalTrialEntity.java](../backend/src/main/java/com/athena/eval/entity/EvalTrialEntity.java) 缺少 `thread_id`、`branch_id`、`base_checkpoint_id`、`head_checkpoint_id` 与 `graph_version_id` 字段，无法从中间节点分叉回放。 | 重构 Trial 执行模型为双模式统一驱动：保留全量多轮对话模式（`CONVERSATION`），新增原生中间节点分叉回放模式（`CHECKPOINT_FORK`）。`CHECKPOINT_FORK` 模式直接基于不可变基线快照通过 [TimeTravelService.java](../backend/src/main/java/com/athena/graph/timetravel/TimeTravelService.java) 派生 `status = EVAL` 隔离分支，跳过前置节点与历史工具链路，直接从目标节点续跑。 |
| [EvalSessionImportService.java](../backend/src/main/java/com/athena/eval/service/EvalSessionImportService.java) 仅将线上会话降维提取为纯文本 `EvalTurn` 与 `ToolMockRule`，丢失 `working_context`、`canonical_history`、不可变 `graph_artifacts`、子图 `checkpoint_ns` 状态与 `graph_version_id`。 | 新增 `EvalCheckpointSnapshotService` 与 `eval_checkpoint_snapshots` 表。导出线上任意 `checkpoint_id` 时，深拷贝并脱敏其关联的 `checkpoint_blobs`、`graph_artifacts` 及子图 `checkpoint_ns` 状态至独立隔离的基线快照表；回放时将快照物化到隔离 Eval `Thread` 中再分叉，既冻结前置工具返回又避免污染或依赖原始生产 `Thread`。 |
| [TrialEvidence.java](../backend/src/main/java/com/athena/eval/grader/TrialEvidence.java) 仅采集最终文本与 `tool_call_audit`；[EvalGraderRule.java](../backend/src/main/java/com/athena/eval/enums/EvalGraderRule.java) 仅支持 7 类平面规则，无法断言图执行轨迹、节点顺序、子图调用、Superstep 预算、中断行为与 Channel Schema 合规性。 | 升级证据模型为 `GraphTrialEvidence`（聚合 `checkpoints`、`run_step_metrics`、`tool_call_audit`、`interrupt_tickets` 与最终 Channel 状态），引入声明式轨迹断言引擎 `TrajectoryAssertionGrader`，复用阶段 4 的 [CelExpressionEngine.java](../backend/src/main/java/com/athena/graph/declarative/CelExpressionEngine.java) 与 `json-schema-validator` 执行节点、子图、预算、Schema 与 CEL 状态断言。 |
| [EvalAdminController.java](../backend/src/main/java/com/athena/eval/controller/EvalAdminController.java) 与 [EvalRunModels.java](../backend/src/main/java/com/athena/eval/model/EvalRunModels.java) 仅支持单个 `EvalRun` 创建与事后手工 `setBaseline` 对比，`ExecutionOverrides` 缺少 `graph_version_id`、`prompt_version_id`、`compaction_policy_override` 与 `state_patch`，A/B 对比缺乏轨迹与状态差异视图。 | 引入一等公民实验模型 `EvalExperiment`（`eval_experiments` + `eval_experiment_variants`），提供 `POST /api/v1/admin/evals/fork-replay` 与实验编排接口；单次请求对同一批基线 Checkpoint 并发派生多组变体（不同 `GraphVersion` / Prompt / 模型 / 压缩策略），自动生成包含节点路径分歧、Channel State Diff、指标增量与断言明细的差异报告。 |
| [AdminEvalsPage.tsx](../frontend/src/features/evals/AdminEvalsPage.tsx) 为单一 1275 行页面，仅含 `datasets` / `runs` 视图，与 `frontend/src/features/studio` 割裂；[EvalToolMockDecorator.java](../backend/src/main/java/com/athena/eval/worker/EvalToolMockDecorator.java) 依赖手写静态 Mock 规则，易偏离真实工具语义。 | 前端拆分为模块化评测工作台并与 Graph Studio 双向打通（Studio 任意 Checkpoint 一键导入样本/发起 A/B 分叉；Eval 报告一键查看双分支拓扑与 State Diff）。执行期默认采用真实图引擎 + 冻结前置 Checkpoint 状态 + 隔离环境（只读/测试 MCP 与沙盒），将静态 Tool Mock 降级为兼容旧 `CONVERSATION` 用例的可选策略。 |

---

## 2. 总体模块划分

```mermaid
flowchart TB
    subgraph Snapshot["1. Checkpoint 样本导入与脱敏层 (com.athena.eval.snapshot)"]
        ImportSvc["EvalCheckpointSnapshotService (导出 / PII 脱敏 / 快照固化)"]
        Materializer["EvalSnapshotMaterializer (物化隔离 Eval Thread + Blobs + Artifacts)"]
        ImportSvc --> Materializer
    end

    subgraph Experiment["2. 实验编排与分叉回放层 (com.athena.eval.experiment / worker)"]
        ExpSvc["EvalExperimentService (A/B/N 变体定义 / 并发派生 / 差异报告)"]
        ForkReplay["EvalForkReplayExecutor (基于 TimeTravelService 派生 EVAL 分支)"]
        Scheduler["EvalWorkerScheduler (双信号量虚拟线程: 执行阶段 + 评分阶段)"]
        ExpSvc --> Scheduler
        Scheduler --> ForkReplay
        Materializer --> ForkReplay
    end

    subgraph Grader["3. 声明式轨迹断言与评分层 (com.athena.eval.grader)"]
        Evidence["GraphTrialEvidenceCollector (聚合 Checkpoints / Metrics / Audits / Interrupts)"]
        TrajGrader["TrajectoryAssertionGrader (节点/子图/预算/Schema/CEL 断言)"]
        LlmJudge["LlmJudgeGrader (Rubric 评分 + Pairwise A/B 裁决)"]
        Engine["EvalGraderEngine (统一加权汇总与落库)"]
        Evidence --> Engine
        TrajGrader --> Engine
        LlmJudge --> Engine
    end

    subgraph GraphCore["4. 阶段 1~4 图内核复用"]
        TimeTravel["TimeTravelService (forkAndResume)"]
        GraphRun["GraphRunScheduler / DefaultPregelRunner"]
        Cel["CelExpressionEngine"]
        StudioDebug["StudioDebugService (Checkpoint Diff / Trace Snapshot)"]
        ForkReplay --> TimeTravel
        ForkReplay --> GraphRun
        TrajGrader --> Cel
        ExpSvc --> StudioDebug
    end

    subgraph Frontend["5. 评测工作台与 Studio 联动 (frontend/src/features/evals & studio)"]
        ImportUi["Checkpoint 样本导入抽屉 (Studio 入口 + Eval 入口)"]
        ExpUi["多版本 A/B 实验创建与对比面板"]
        DiffUi["双分支轨迹对比 + Channel State Diff 检查器"]
        ImportUi --> ImportSvc
        ExpUi --> ExpSvc
        DiffUi --> ExpSvc
    end
```

---

## 3. 数据库模型设计（Flyway `V28`）

新增迁移脚本 `backend/src/main/resources/db/migration/V28__stage5_checkpoint_eval_loop.sql`，在不破坏现有已发布数据集历史数据的前提下扩展表结构并新增 Checkpoint 快照与实验对照表：

```sql
-- 1. 不可变脱敏 Checkpoint 基线快照表
CREATE TABLE eval_checkpoint_snapshots (
    id                      VARCHAR(64)  PRIMARY KEY,
    source_thread_id        VARCHAR(64)  NULL,
    source_run_id           VARCHAR(64)  NULL,
    source_checkpoint_id    VARCHAR(64)  NULL,
    source_checkpoint_ns    VARCHAR(512) NOT NULL DEFAULT '',
    source_graph_version_id VARCHAR(64)  NOT NULL REFERENCES graph_versions(id),
    entry_node_id           VARCHAR(128) NULL,
    superstep               INTEGER      NOT NULL DEFAULT 0,
    redaction_applied       BOOLEAN      NOT NULL DEFAULT TRUE,
    redaction_summary_json  JSONB        NOT NULL DEFAULT '[]'::jsonb,
    channel_versions_json   JSONB        NOT NULL,
    checkpoint_metadata_json JSONB       NOT NULL DEFAULT '{}'::jsonb,
    next_frontier_json      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    blobs_bundle_json       JSONB        NOT NULL,
    artifacts_bundle_json   JSONB        NOT NULL DEFAULT '[]'::jsonb,
    subgraph_snapshots_json JSONB        NOT NULL DEFAULT '[]'::jsonb,
    created_by              VARCHAR(64)  NOT NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_eval_ckpt_snapshots_source
    ON eval_checkpoint_snapshots (source_thread_id, source_checkpoint_id);

-- 2. 用例草稿与版本用例增加来源模式与快照关联
ALTER TABLE eval_case_drafts
    ADD COLUMN case_kind VARCHAR(32) NOT NULL DEFAULT 'CONVERSATION'
        CHECK (case_kind IN ('CONVERSATION', 'CHECKPOINT_FORK')),
    ADD COLUMN checkpoint_snapshot_id VARCHAR(64) NULL
        REFERENCES eval_checkpoint_snapshots(id);

ALTER TABLE eval_version_cases
    ADD COLUMN case_kind VARCHAR(32) NOT NULL DEFAULT 'CONVERSATION'
        CHECK (case_kind IN ('CONVERSATION', 'CHECKPOINT_FORK')),
    ADD COLUMN checkpoint_snapshot_id VARCHAR(64) NULL
        REFERENCES eval_checkpoint_snapshots(id);

-- 3. 多版本 A/B 实验主表与变体表
CREATE TABLE eval_experiments (
    id                   VARCHAR(64)  PRIMARY KEY,
    name                 VARCHAR(256) NOT NULL,
    description          TEXT         NULL,
    mode                 VARCHAR(32)  NOT NULL
        CHECK (mode IN ('DATASET_AB', 'CHECKPOINT_FORK_REPLAY')),
    dataset_id           VARCHAR(64)  NULL REFERENCES eval_datasets(id),
    dataset_version_id   VARCHAR(64)  NULL REFERENCES eval_dataset_versions(id),
    control_variant_id   VARCHAR(64)  NULL,
    status               VARCHAR(24)  NOT NULL
        CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'PARTIAL_FAILED', 'FAILED', 'CANCELLED')),
    summary_diff_json    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_by           VARCHAR(64)  NOT NULL,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at          TIMESTAMPTZ  NULL
);
CREATE INDEX idx_eval_experiments_created ON eval_experiments (created_at DESC);

CREATE TABLE eval_experiment_variants (
    id                       VARCHAR(64)  PRIMARY KEY,
    experiment_id            VARCHAR(64)  NOT NULL REFERENCES eval_experiments(id) ON DELETE CASCADE,
    variant_key              VARCHAR(64)  NOT NULL,
    label                    VARCHAR(128) NOT NULL,
    is_control               BOOLEAN      NOT NULL DEFAULT FALSE,
    eval_run_id              VARCHAR(64)  NOT NULL REFERENCES eval_runs(id) ON DELETE CASCADE,
    override_graph_version_id VARCHAR(64) NULL REFERENCES graph_versions(id),
    override_model_profile_id VARCHAR(64) NULL,
    override_prompt_version_id VARCHAR(64) NULL,
    execution_overrides_json JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_eval_exp_variant_key UNIQUE (experiment_id, variant_key)
);
CREATE INDEX idx_eval_exp_variants_exp ON eval_experiment_variants (experiment_id);

-- 4. eval_runs 关联实验与图版本覆写
ALTER TABLE eval_runs
    ADD COLUMN experiment_id VARCHAR(64) NULL REFERENCES eval_experiments(id) ON DELETE SET NULL,
    ADD COLUMN variant_key   VARCHAR(64) NULL;

-- 5. eval_trials 关联隔离 Thread / Branch / Checkpoint 轨迹
ALTER TABLE eval_trials
    ADD COLUMN thread_id              VARCHAR(64) NULL REFERENCES threads(id) ON DELETE SET NULL,
    ADD COLUMN branch_id              VARCHAR(64) NULL REFERENCES thread_branches(id) ON DELETE SET NULL,
    ADD COLUMN base_checkpoint_id     VARCHAR(64) NULL,
    ADD COLUMN head_checkpoint_id     VARCHAR(64) NULL,
    ADD COLUMN graph_version_id       VARCHAR(64) NULL REFERENCES graph_versions(id),
    ADD COLUMN superstep_count        INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN visited_nodes_json     JSONB       NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN visited_subgraphs_json JSONB       NOT NULL DEFAULT '[]'::jsonb;
CREATE INDEX idx_eval_trials_thread_branch ON eval_trials (thread_id, branch_id);
```

---

## 4. 后端核心组件实施设计

### 4.1 Checkpoint 样本导入与脱敏快照（`com.athena.eval.snapshot`）

1. **导出范围与脱敏边界（`EvalCheckpointSnapshotService`）**：
   - 输入：`(thread_id, checkpoint_id, checkpoint_ns, target_node_id, apply_redaction, custom_state_patch)`。
   - 校验：仅 `SuperAdmin` 可调用；校验目标 `CheckpointEntity` 存在且状态为 `COMMITTED` 或 `INTERRUPTED`。
   - 数据采集：
     - 读取目标 `checkpoints` 行的 `channel_versions_json`、`metadata_json`、`next_frontier_json`、`graph_version_id`、`superstep`。
     - 依据 `channel_versions_json` 批量读取对应 `checkpoint_blobs` 并解码为结构化 JSON。
     - 扫描 `canonical_history` 与 `working_context` 中引用的 `artifact_id`，从 `graph_artifacts`（含大对象存储）读取关联正文打包入 `artifacts_bundle_json`。
     - 若目标 Checkpoint 存在活跃或历史子图命名空间（`checkpoint_ns` 以当前命名空间为前缀），按需一并打包入 `subgraph_snapshots_json`。
   - PII 脱敏：复用并扩展 [EvalPiiRedactor.java](../backend/src/main/java/com/athena/eval/service/EvalPiiRedactor.java) 对解码后的 Channel 文本、Artifact 正文与 Metadata 执行递归脱敏，记录命中项至 `redaction_summary_json`；同时将敏感身份标识替换为匿名占位符（评测物化时绑定为指定 `run_as_user_id`）。
   - 自动推荐断言：读取该 Checkpoint 后续真实执行轨迹（若存在），自动提取推荐的 `NODE_VISITED`、`TOOL_CALLED`、`MAX_SUPERSTEPS` 与 `MAX_TOKENS` 断言草稿返回给前端预览。

2. **快照物化与彻底隔离（`EvalSnapshotMaterializer`）**：
   - 每次 `CHECKPOINT_FORK` Trial 启动前，在隔离的 `SessionOrigin.EVAL` 会话下新建专属 `Thread`（`eval_thr_...`）与根分支 `ThreadBranch`（`status = EVAL`）。
   - 将 `eval_checkpoint_snapshots` 中的 `artifacts_bundle_json`、`blobs_bundle_json` 与基准 `checkpoints` 行重新映射主键后写入该隔离 `Thread`。
   - 原生产 `Thread` 不产生任何新分支、新 Blob 或行锁竞争；Eval 数据随定期清理任务（`EvalWorkerScheduler.reclaimOrphanedEvalArtifacts`）按 `SessionOrigin.EVAL` 级联清理。

### 4.2 中间节点确定性分叉回放执行器（`EvalForkReplayExecutor`）

重构 [EvalTrialRunner.java](../backend/src/main/java/com/athena/eval/worker/EvalTrialRunner.java)，按 `EvalVersionCaseEntity.caseKind` 线性分发至两套职责清晰的子执行器，消除深层嵌套：

1. **`ExecutionOverrides` 扩展**（修改 [EvalRunModels.java](../backend/src/main/java/com/athena/eval/model/EvalRunModels.java)）：
   - 新增字段：
     - `String graphVersionId`：覆写本次评测执行的 `GraphVersion`（支持对比两个不同拓扑/编译版本）。
     - `String promptVersionId`：覆写图内 `llm_node` 引用的系统提示词版本。
     - `CompactionPolicyOverride compactionPolicy`：覆写 `context_compact_node` 的 `trigger_ratio` / `target_ratio`。
     - `Map<String, Object> statePatch`：在分叉点注入额外 Channel 状态补丁（例如修改 `risk_level` 或 `working_context`）。
     - `String targetNodeOverride`：强制指定分叉后首步进入的目标节点（通过更新 `next_frontier` 实现）。
     - `Boolean crossVersionCompatibleConfirmed`：显式确认跨 `GraphVersion` 分叉时的 Schema 兼容性。

2. **`CHECKPOINT_FORK` 执行流程**：
   1. 调用 `EvalSnapshotMaterializer.materialize(snapshotId, ownerId, trialId)` 生成隔离 `Thread` 与基准 `baseCheckpointId`。
   2. 构造 `TimeTravelModels.ForkRequest`，设置：
      - `forkReason = ForkReason.EVAL_REPLAY`
      - `overrideGraphVersionId = overrides.graphVersionId()`
      - `overrideModelProfileId = overrides.modelProfileId()`
      - `overridePromptVersionId = overrides.promptVersionId()`
      - `statePatch = mergedStatePatch`（合并用例级与实验变体级补丁）
      - `evalTrialId = trialId`
      - `resumeImmediately = true`
   3. 调用 `TimeTravelService.forkAndResume(ownerId, true, forkRequest)` 创建 `EVAL` 分支与 `GraphRunEntity`（`trigger_type = EVAL_REPLAY`）。
   4. 通过 `GraphRunScheduler.executeClaimedRun(claimedRun, runtimeOptions)` 在当前评测虚拟线程中同步推进 Pregel Superstep 循环；若触发中断（`WAITING_FOR_INTERACTION`），交由 [EvalInterruptHandler.java](../backend/src/main/java/com/athena/eval/worker/EvalInterruptHandler.java) 按用例 `ApprovalPolicy` 自动审批、改参或填报输入并继续推进直至终态。
   5. 汇总执行产物回写 `eval_trials`：`thread_id`、`branch_id`、`base_checkpoint_id`、`head_checkpoint_id`、`graph_version_id`、`superstep_count`、`visited_nodes_json`、`visited_subgraphs_json`、`input_tokens`、`output_tokens`、`latency_ms`、`total_cost_usd`，并将 Trial 状态置为 `AWAITING_GRADING` 进入阶段二评分。

3. **跨 `GraphVersion` 兼容性前置校验**：
   - 当 `overrideGraphVersionId != snapshot.sourceGraphVersionId` 时，提交实验前由 `GraphVersionResolver` 对比源版本与目标版本的 `CompiledGraph.channels()`：
     - 校验快照中所有非空 Channel 在目标图中均存在且 `schemaVersion` 可被 `StateCodec` 向上反序列化；
     - 校验 `next_frontier` 中待激活节点在目标图中存在（否则要求显式提供 `targetNodeOverride`）；
     - 校验失败直接返回 422 及结构化不兼容诊断项，不入队执行。

### 4.3 声明式轨迹断言与评分引擎（`com.athena.eval.grader`）

1. **图轨迹证据模型 `GraphTrialEvidence`**：
   - 替代原有 [TrialEvidence.java](../backend/src/main/java/com/athena/eval/grader/TrialEvidence.java)（保留兼容构造器），由 `GraphTrialEvidenceCollector` 在评分阶段一次性加载：
     - `checkpoints`：当前 Trial 分支从 `base_checkpoint_id` 到 `head_checkpoint_id` 沿 `parent_checkpoint_id` 链路的全部 `CheckpointEntity`（含子图 `checkpoint_ns`）。
     - `stepMetrics`：`run_step_metrics` 明细（各节点耗时、TTFT、Input/Cached/Output Token、状态、错误码）。
     - `toolCalls`：`tool_call_audit` 明细（模型原始入参、审批改参结果、执行输出与耗时）。
     - `interrupts`：`interrupt_tickets` 明细（中断类型、路由对象、最终决策）。
     - `finalChannelState`：解码后的 `head_checkpoint_id` 全部 Channel 只读快照。
     - `finalAssistantReply`：当前分支最新助手回复文本。

2. **声明式轨迹断言规则集（扩展 `EvalGraderRule`）**：

| 规则枚举 | 配置参数 | 判定语义 |
| :--- | :--- | :--- |
| `NODE_VISITED` | `nodes: string[]`, `match_mode: ALL \| ANY`, `checkpoint_ns?: string` | 校验执行轨迹中必经指定节点集合 |
| `NODE_NOT_VISITED` | `nodes: string[]`, `checkpoint_ns?: string` | 校验执行轨迹中禁止触发指定节点（如禁止触发回退/越权节点） |
| `NODE_ORDER` | `sequence: string[]`, `strict_adjacent?: boolean` | 校验节点按声明拓扑顺序出现 |
| `SUBGRAPH_VISITED` | `graph_slugs: string[]`, `min_count?: int`, `max_count?: int` | 校验特定子图被派生执行及扇出次数范围 |
| `MAX_SUPERSTEPS` | `max_supersteps: int` | 校验单次 Trial 消耗的 Superstep 数不超过上限 |
| `MAX_COST_USD` | `max_cost_usd: decimal` | 校验单次 Trial 费用不超过预算上限 |
| `INTERRUPT_ASSERTION` | `expected_types: string[]`, `min_count?: int`, `max_count?: int` | 校验是否按预期触发跨角色审批/计划审阅等人工中断 |
| `CHANNEL_SCHEMA_VALID` | `channel: string`, `json_schema: object` | 使用 `json-schema-validator` 校验目标 Channel 终态符合声明的 JSON Schema |
| `CEL_ASSERTION` | `expr: string` | 复用 `CelExpressionEngine` 对只读上下文（`state`、`trajectory`、`tools`、`metrics`、`reply`）求值布尔表达式；在用例保存与版本发布时强制执行编译期类型校验（返回必须为 `bool`） |

3. **CEL 断言标准变量绑定**：
   - `state`：`head_checkpoint_id` 的全部 Channel 值（`Map<String, Object>`）
   - `reply`：最终助手回复文本（`String`）
   - `trajectory`：`{ supersteps: int, visited_nodes: list<string>, visited_subgraphs: list<string>, compacted: bool, interrupt_count: int }`
   - `tools`：`list<{ name: string, status: string, edited: bool, duration_ms: int }>`
   - `metrics`：`{ latency_ms: int, input_tokens: int, output_tokens: int, cached_tokens: int, cost_usd: double }`

4. **LLM-as-a-Judge 增强**：
   - 支持在 `LlmJudgeGrader` 中配置 `include_trajectory: true`，将精简节点路径与工具审计摘要注入裁判 Prompt。
   - 新增 `PairwiseJudgeService`：在 A/B 实验中对同一基线 Checkpoint 产出的 Control 与 Treatment 回复执行双盲（随机交换 A/B 顺序以消除位置偏差）胜负裁决，输出 `CONTROL_WIN` / `TREATMENT_WIN` / `TIE` 与结构化理由。

### 4.4 多版本 A/B 实验编排与差异报告（`com.athena.eval.experiment`）

1. **`EvalExperimentService` 核心职责**：
   - **快捷分叉回放（`createForkReplayExperiment`）**：对应设计文档 `POST /api/v1/admin/evals/fork-replay`。接收一组 `(thread_id, checkpoint_id)`（或已保存的 `checkpoint_snapshot_id` 列表）与 2~N 组变体配置（例如变体 A：`graph_version_v1 + prompt_v1`；变体 B：`graph_version_v2 + prompt_v2`），以及共享断言集：
     1. 自动导出并固化缺失的脱敏快照；
     2. 创建临时或命名 `EvalExperiment` 与对应变体的 `EvalRun`；
     3. 按 `(sample × variant × trials_per_case)` 生成全部 `EvalTrial` 并发交由 `EvalWorkerScheduler` 调度执行。
   - **数据集多版本 A/B 实验（`createDatasetExperiment`）**：基于指定 `EvalDatasetVersion` 同时启动 2~N 个变体 `EvalRun`。
   - **状态聚合与差异计算（`refreshExperimentSummary` & `buildComparisonReport`）**：
     - 当各变体 `EvalRun` 更新时刷新 `eval_experiments.status` 与 `summary_diff_json`。
     - 差异报告按样本对齐 Control 与各 Treatment 变体，输出三层结构：
       1. **全局汇总层**：各变体通过率、平均分、Pass@K、P50/P95 延迟、平均 Superstep 数、Token 消耗（含 Cached Token 命中率）、总费用、与 Control 的增量（`delta`），以及按用例统计的 `improved` / `regressed` / `unchanged` 数量。
       2. **用例对照层**：每条样本在各变体下的断言逐项结果、耗时/费用差异、访问节点列表对比（`added_nodes` / `removed_nodes`）、工具调用差异与 Pairwise Judge 裁决结果。
       3. **深度轨迹差异层（按需懒加载）**：复用 [StudioDebugService.java](../backend/src/main/java/com/athena/graph/studio/StudioDebugService.java) 的 Checkpoint Diff 能力，对比同一基线 Checkpoint 派生出的 Control 分支与 Treatment 分支的终态 Channel State Diff 及逐步 Superstep 路径分叉点。
   - **CI/CD 报告导出**：扩展 [EvalReportService.java](../backend/src/main/java/com/athena/eval/service/EvalReportService.java) 新增实验级 Markdown A/B 差异摘要与 JUnit XML 导出，支持基于 `max_regression_count` 与 `min_pass_rate` 的门禁判定。

---

## 5. REST API 契约

全部接口挂载于 `/api/v1/admin/evals`，严格校验 `SuperAdmin` 权限：

| 接口 | 方法 | 用途 |
| :--- | :--- | :--- |
| `/api/v1/admin/evals/checkpoints/preview` | `POST` | 预览线上指定 `(thread_id, checkpoint_id, checkpoint_ns)` 的脱敏快照、Channel 摘要与推荐轨迹断言 |
| `/api/v1/admin/evals/checkpoints/snapshots` | `POST` | 导出并持久化脱敏 Checkpoint 快照（可选同步写入指定 Dataset 为 `CHECKPOINT_FORK` 用例草稿） |
| `/api/v1/admin/evals/checkpoints/snapshots/{snapshot_id}` | `GET` | 查询脱敏快照详情（Channel 键、Artifact 列表、源 `graph_version_id` 与脱敏报告） |
| `/api/v1/admin/evals/fork-replay` | `POST` | 批量基于历史 Checkpoint（或快照）派生多组隔离变体分支并启动 A/B 对照实验 |
| `/api/v1/admin/evals/experiments` | `GET / POST` | 查询实验列表 / 基于 Dataset Version 创建多版本 A/B 实验 |
| `/api/v1/admin/evals/experiments/{experiment_id}` | `GET` | 获取实验实时进度、各变体汇总指标与差异概览 |
| `/api/v1/admin/evals/experiments/{experiment_id}/report` | `GET` | 获取完整 A/B 差异报告（按样本对齐的断言、节点路径、工具与费用差异） |
| `/api/v1/admin/evals/experiments/{experiment_id}/cases/{case_key}/diff` | `GET` | 懒加载单条样本在 Control 与指定 Treatment 分支之间的逐步轨迹对比与 Channel State Diff |
| `/api/v1/admin/evals/experiments/{experiment_id}/cancel` | `POST` | 取消实验下所有未完成的变体 Run 与 Trial |
| `/api/v1/admin/evals/experiments/{experiment_id}/report.md` | `GET` | 导出实验级 Markdown A/B 差异报告（供 PR/发布评审使用） |
| `/api/v1/admin/evals/trials/{trial_id}/trajectory` | `GET` | 获取单个 Trial 的完整图执行轨迹（Superstep、节点、子图、中断与 Checkpoint 索引） |
| `/api/v1/admin/evals/assertions/validate` | `POST` | 对声明式轨迹断言（含 CEL 表达式与 JSON Schema）执行静态语法与类型预校验 |

---

## 6. 前端评测工作台与 Graph Studio 双向联动

将现有 [AdminEvalsPage.tsx](../frontend/src/features/evals/AdminEvalsPage.tsx) 拆分为高内聚子模块，目录结构位于 `frontend/src/features/evals/`：

1. **顶层导航重构**：
   - `数据集与样本`（Datasets）：支持管理 `CONVERSATION` 与 `CHECKPOINT_FORK` 两类用例；用例编辑器新增「轨迹断言构建器」（可视化配置必经/禁止节点、预算上限、Schema 校验与带实时后端编译校验的 CEL 表达式编辑器）。
   - `A/B 实验台`（Experiments）：列表展示多版本对照实验状态、变体配置摘要、通过率增量与回归计数；提供「新建 A/B 实验」与「Checkpoint 分叉回放向导」弹窗。
   - `单次运行记录`（Runs）：兼容既有单次评测 Run 列表与成本报表。

2. **Checkpoint 样本导入抽屉（`CheckpointImportDrawer.tsx`）**：
   - 支持两个入口：Eval 工作台主动按 `thread_id` / `run_id` 检索导入，以及 Graph Studio 的 Time-Travel 调试器中选中任意 Checkpoint 点击「导出为 Eval 样本」或「直接发起 A/B 分叉评测」。
   - 展示 PII 脱敏命中高亮、Channel 状态只读树、引用 Artifact 清单与自动推荐的轨迹断言勾选列表。

3. **多版本 A/B 对比报告视图（`ExperimentComparisonView.tsx`）**：
   - **顶部 KPI 对比卡片**：Control vs Treatment 的通过率、平均分、P50/P95 延迟、平均 Superstep、Cached Token 命中率与总费用差异（回归项红色标识、提升项绿色标识）。
   - **样本级差异矩阵**：支持按「仅看回归」「仅看提升」「路径分歧」筛选，逐行展示各变体得分、断言明细与节点路径 Diff 标签（`+node` / `-node`）。
   - **双分支深度对比抽屉（`BranchTrajectoryDiffDrawer.tsx`）**：复用 `frontend/src/features/studio/timetravel` 组件，左/右分屏渲染 Control 与 Treatment 的 Superstep 节点路径、高亮首个分叉节点、并列展示终态 Channel JSON Diff 与工具审计参数对比，支持一键跳转到 Graph Studio 打开对应 `branch_id`。

---

## 7. 集成测试与端到端（E2E）验收方案

遵循项目测试规范（禁止 Mock 单元测试，全部采用真实集成测试与完整 E2E 验收）：

### 7.1 后端集成测试（真实 PostgreSQL + Redis + 真实 `DefaultPregelRunner`）

1. **`EvalCheckpointSnapshotIntegrationTest`**：
   - 运行一条真实多步图（包含 `llm_node`、`tool_exec_node` 产生大载荷写入 `graph_artifacts`、`context_compact_node` 与子图 `checkpoint_ns`）。
   - 导出中间 Superstep 的 Checkpoint 为脱敏快照，验证手机号/邮箱/身份证等 PII 已脱敏、源 `Thread` 数据未被修改。
   - 物化快照到隔离 `EVAL` Thread 后校验全部 Channel、Blob 与 Artifact 可无损读取。
2. **`EvalForkReplayAndAbIntegrationTest`**：
   - 发布同一图的两版 `GraphVersion`（v1 与 v2，节点路由与 Prompt 不同）。
   - 调用 `POST /api/v1/admin/evals/fork-replay` 基于同一历史 Checkpoint 并发派生 v1（Control）与 v2（Treatment）两个变体。
   - 验证两变体均跳过前置节点直接从目标节点续跑、各自在独立 `EVAL` 分支落盘、原生产 `Thread` 零新增分支、最终生成准确差异报告（包含节点路径分歧与 Channel State Diff）。
   - 验证跨版本不兼容 Channel 变更在提交阶段被静态校验拦截并返回 422。
3. **`TrajectoryAssertionGraderIntegrationTest`**：
   - 针对真实执行产出的 `GraphTrialEvidence`，逐项验证 `NODE_VISITED`、`NODE_NOT_VISITED`、`NODE_ORDER`、`SUBGRAPH_VISITED`、`MAX_SUPERSTEPS`、`INTERRUPT_ASSERTION`、`CHANNEL_SCHEMA_VALID` 与 `CEL_ASSERTION` 的通过与失败路径；验证非法 CEL 语法与非布尔返回类型在校验阶段被拒绝。

### 7.2 全栈端到端（E2E）验收闭环

基于真实启动的后端、PostgreSQL、Redis、前端与测试模型配置执行完整 E2E 链路：
1. 在对话或 Studio 中运行一条含前置工具调用与条件路由的真实图，定位中间 Superstep Checkpoint。
2. 在 Graph Studio 点击「导入为 Eval 样本」，确认脱敏预览无敏感明文，添加 `NODE_VISITED` 与 `CEL_ASSERTION` 断言并保存。
3. 在 Eval 实验台选择该样本，配置变体 A（原 `GraphVersion` / Prompt v1）与变体 B（修改后的 `GraphVersion` / Prompt v2），发起分叉对比评测。
4. 等待 `EvalWorkerScheduler` 异步完成全部 Trial 的执行与评分阶段，在 A/B 对比面板确认通过率、延迟、Token、节点路径差异及双分支 Channel State Diff 正确呈现，并导出 Markdown 差异报告。

---

## 8. 实施分步清单与关键工程前提

### 8.1 实施顺序

1. **数据库迁移与领域模型**：编写 `V28__stage5_checkpoint_eval_loop.sql`，落地快照实体、实验/变体实体、扩展 `EvalRunModels.ExecutionOverrides` 与 `EvalTrialEntity`。
2. **Checkpoint 快照导入与物化**：实现 `EvalCheckpointSnapshotService`、`EvalSnapshotMaterializer` 与预览/导入 API，完成快照集成测试。
3. **分叉回放执行器与跨版本校验**：重构 `EvalTrialRunner` 拆分 `EvalForkReplayExecutor`，对接 `TimeTravelService.forkAndResume` 与 `GraphVersionResolver` 兼容性校验。
4. **声明式轨迹断言引擎**：实现 `GraphTrialEvidenceCollector`、`TrajectoryAssertionGrader`（复用 `CelExpressionEngine` 与 `json-schema-validator`）、`PairwiseJudgeService` 与断言预校验接口。
5. **多版本 A/B 实验与差异报告服务**：实现 `EvalExperimentService`、`POST /api/v1/admin/evals/fork-replay`、双分支 Diff 聚合与 Markdown/JUnit 导出，完成后端集成测试。
6. **前端工作台重构与 Studio 联动**：拆分 `AdminEvalsPage.tsx`，交付 Checkpoint 导入抽屉、断言编辑器、A/B 对比面板、双分支轨迹 Diff 抽屉，并在 Graph Studio 接入一键导出/分叉评测入口。
7. **全栈 E2E 验收与静态检查**：运行后端集成测试、前端类型与单测、静态检查以及全栈 E2E 闭环验证。

### 8.2 关键工程前提

1. **跨版本反序列化兼容**：`GraphVersion` 升级修改既有 Channel 结构时，对应 `StateCodec` 需提供向前只读升级逻辑，否则跨版本分叉评测会在预检阶段明确拒绝。
2. **评测隔离资源清理**：`EvalSnapshotMaterializer` 创建的隔离 `Thread`、`Checkpoint`、`CheckpointBlob` 与 `GraphArtifact` 全部归属 `SessionOrigin.EVAL`，需纳入 `EvalWorkerScheduler` 的定期回收范围并保留已完成实验报告所引用的最小周期（可通过 `athena.eval.retention-days` 配置）。
3. **外部副作用防污染**：`CHECKPOINT_FORK` 模式虽已冻结分叉点之前的全部工具返回，但分叉点之后若存在写操作工具，评测环境仍须指向隔离的测试 MCP Server / 沙盒，或在变体 `CapabilityPolicy` 中显式限制 `allowed_tools` 为只读集合。
