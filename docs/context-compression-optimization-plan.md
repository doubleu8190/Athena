# Athena 上下文工程全面升级技术设计方案

基线提交：`658f401c`。

---

## 1. 目标定位与基线约束

本方案基于 `Athena_Java` 代码库（基线提交 `658f401c`），将原有同步、独立压缩模型架构升级为覆盖「时间维度（RAM）× 存储维度（Disk）× 空间维度（Space）」的上下文工程体系，消除同步压缩阻塞、降低前缀缓存失效成本、保障长任务精确状态召回并隔离高噪音广度探索。

### 1.1 代码库基线与静态门禁约束

- **静态检查门禁**（`backend/config/checkstyle/checkstyle.xml`）：单文件上限 `600` 行、单方法上限 `100` 行、圈复杂度上限 `15`、`if` 嵌套深度上限 `3`、`for`/`try` 嵌套上限 `2`。现有 `RunContextCompressionSupport.java`（547 行）已接近文件上限，新增逻辑按职责拆分为独立协作类。
- **数据库迁移基线**：`backend/src/main/resources/db/migration/` 当前基线为 `V1__initial_schema.sql`，本次新增迁移为 `V2__context_engineering_policy.sql`。

---

## 2. 核心架构决策

| 决策项 | 确定方案 |
| :--- | :--- |
| **LLM 协议范围** | 仅支持 OpenAI 兼容 `chat_completions` 协议（`LlmProtocol.CHAT_COMPLETIONS`），依赖服务端自动前缀缓存（OpenAI / DeepSeek / Qwen 等） |
| **实施范围** | 三阶段核心模块：Tool Clearing 缓存优化与精准记账、同前缀异步无感压缩与缓存复用、Sub-Agent 空间隔离强化 |
| **压缩模型路由** | 全面切换为同主模型 + 同前缀复用 Prompt Cache，基于模型 `cached_input_price_ratio` 与实测有效前缀命中率 $\alpha \in [0, 1]$ 按 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I) < S + I$ 在全前缀缓存模式与纯增量模式间路由；冷启动或 Usage 缺失时置 $\alpha = 0$ 回退模式 B；弃用独立压缩模型与独立压缩系统提示词配置 |
| **异步压缩覆盖范围** | 双层全覆盖：Run 内工具循环采用基于整数覆盖边界的异步预热状态机（仅由 Run 主执行线程持久化至 `RunContextSnapshot`）；跨轮次在主 Run 结束后异步预热 `session_context_summaries`（数据库原子校验单调覆盖与条件采纳） |
| **外部无损存储与记忆沉淀** | 跨会话长期记忆使用 `user_memories`（PostgreSQL + Qdrant），仅保留静态固定记忆（`pinnedMemoryContext`）随参考上下文稳定注入，取消每轮最新 `user` 消息前的动态召回记忆自动注入，改由模型按需调用 `memory_search`；单会话精确原值召回依赖 `execution_messages` 与 `search_session_history` / `get_tool_call_result` |
| **配置与数据库演进** | 通过 `V2__context_engineering_policy.sql` 移除独立压缩模型与 `compression` 系统提示词外键链路，同步在 Phase 1 将现有同步压缩切换至同主模型 + 常量模板 `v1_6_section`；新增 `cached_input_price_ratio`、摘要 `template_version`（存量回填 `'legacy_v0'`）/ `adopted_at`（存量回填 `created_at`）、`UNIQUE (session_id, covered_through_sequence)` 与 `runs.final_context_projection JSONB NULL`；4 项动态水位比例与超长截断配置收敛至 `LlmProperties`；管理端仅保留模型级 `cached_input_price_ratio` 配置 |
| **空间维度隔离** | 新增内置只读探索子代理（`builtin_explorer`），在工具展示与工具调用执行双入口共用实时只读判定，按 `ToolGovernanceService` 当前治理状态校验解析后的工具 ID 满足 `ToolSideEffectLevel == READ_ONLY` 且不在 `FORBIDDEN_TOOL_IDS` 中，自动追加工具（`get_tool_call_result`）纳入同一规则；未声明注解的只读 MCP 工具由管理员通过 `ToolGovernanceService` 手工覆写为 `READ_ONLY` 后生效；父 Run 接收子 Run 结论时强制校验四栏结构与 Token 上限 |
| **历史轮次工具消息携带与截断** | 跨轮历史从 `execution_messages` 还原成对的原生 `assistant(tool_calls)` 与 `tool` 消息，仅对单条工具参数/结果执行不可变长度截断（工具结果复用 Run 内入口截断规则），取消跨轮总量滑动降级，多轮累积总量统一由双指针跨轮摘要在超过 `effectiveTriggerTokens` 时一次性切换兜底；历史 Run 存在 `final_context_projection` 时，按持久化终态投影完整还原上一轮最后一次主请求的摘要、已清理 `[cleared]` 占位符、已丢弃轮次及省略提示，确保跨轮前缀逐字节一致 |

---

## 3. 整体三维架构与模块包边界

系统从时间、存储、空间三个维度协同治理上下文窗口：

1. **时间维度（主窗口 · RAM）**：静态前缀（System Prompt、Tools、Skills）在单次 Run 内保持不变，命中服务端自动前缀缓存；动态执行区按「粘性占位重放 → `clear_tool_uses`（低频批清 + 粘性投影）→ 异步无感预热与切换（基于 `cached_input_price_ratio` 成本路由 + 稳定覆盖边界单调推进）→ `deterministic_fallback` 兜底」顺序治理。
2. **存储维度（外部记忆 · Disk）**：`user_memories` 承载跨会话个人与项目长期记忆，通过 System Prompt 引导按需检索与常态沉淀；`execution_messages` 不可变留存原始工具输出，支持通过 `search_session_history` / `get_tool_call_result` 精确回源核验。
3. **空间维度（子智能体 · Space）**：`builtin_explorer` 与自定义 Sub-Agent 在独立上下文窗口执行高噪音广度检索，过程数据在子窗口内消化，仅向主窗口回传精炼结构化结论。

### 3.1 新增与演进组件清单

| 领域包 | 新增 / 演进组件 | 职责边界 |
| :--- | :--- | :--- |
| `com.athena.config.properties` | 演进 `LlmProperties` | 承载默认水位比例、动态压缩比例（`toolClearingRatioOfTrigger`、`preheatRatioOfTrigger`、`refreshStepRatioOfTrigger`、`clearThresholdRatioOfTrigger`）、异步等待超时 `asyncWaitTimeoutMs`、双名匹配的 `toolClearingExcludeTools` 白名单、Run 内工具返回入口截断上限 `toolResultIngressMaxChars`（默认 `16000`）、历史轮次单条工具消息长度上限（`historyToolArgsMaxChars`、`historyToolResultMaxChars`），以及子代理回传上限 `subagentResultMaxTokens`（默认 `800`） |
| `com.athena.llm.client` | 演进 `OpenAiStreamSupport`、`OpenAiStreamingClient` | 解析 `cachedInputTokens` 与 `reasoningTokens`，保证消息与 `tools` Schema 序列化键序稳定 |
| `com.athena.llm` & `com.athena.prompt` | 演进 `LlmCompressionPolicyVersionEntity`、`LlmModelProfileVersionEntity`、`LlmModelValidator`、`ModelProfileSupport`、`SystemPromptKind`、`RunEntity`、`SessionContextSummaryEntity`、`RunService` | 移除 `compression_model_profile_id` 与 `compression` 类型系统提示词读写链路（含 6 处 Java 侧依赖）；新增模型级 `cached_input_price_ratio`、`SessionContextSummaryEntity.adoptedAt` / `templateVersion` 与 `RunEntity.finalContextProjection` |
| `com.athena.run.worker` | 新增 `CompactionPromptBuilder` | Phase 1 提供基础同步压缩请求构造（复用主 Run 模型、常量模板 `v1_6_section`、同前缀 `tools` + `tool_choice: "none"` 及统一窗口校验 `finalInputTokens + requestMaxOutputTokens <= runtime.contextWindowTokens()`）；Phase 2 扩展基于实测命中率 $\alpha$ 的 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I) < S + I$ 成本路由及推理模型 `reasoning_effort` 控制 |
| `com.athena.run.worker` & `com.athena.run.service` | 新增 `AsyncMidRunCompactor`、演进 `RunContextSnapshotStore` | 维护并行序号列表 `messageExecutionSequences`，基于整数 `coveredThroughExecutionSequence` 管理 Single-Flight 预热与内存热备写回；确立 Redis 快照单一写入所有权（仅主执行线程保存/删除，后台仅写内存热备）；`RunContextSnapshot` 升级为 `SCHEMA_VERSION = 2`，保存 `activeMidRunSummary`、`activeCoveredThroughExecutionSequence`、`preheatedSummary`、`preheatedCoveredThroughExecutionSequence`、`clearedToolCallIds`、`droppedExecutionSequences`、`fallbackOmissionInjected` 与 `messageExecutionSequences` |
| `com.athena.run.worker` & `com.athena.run.mapper` | 新增 `AsyncSessionCompactionService`、演进 `SessionContextSummaryMapper` | 管理跨轮次会话级异步预热（Redis 分布式单飞锁、基于 `(prevAdoptedSeq, currentUserSeq)` 区间逐轮还原与本轮摘要融合）；数据库侧通过 `UNIQUE (session_id, covered_through_sequence)` 与事务内单调校验写入，以及条件 `UPDATE` 原子采纳 |
| `com.athena.run.worker` | 演进 `MidRunContextCompactor`、`ContextBudgetCalculator`、`RunPromptContextSupport`、`RunContextCompressionSupport`、`RunContextTranscriptSupport`、`RunFinalizationSupport` | 实现精准水位记账、Run 内入口截断上限配置化与 `get_tool_call_result` 豁免、低频批清与粘性投影、基于 `adopted_at` 的双指针条件采纳、`deterministic_fallback` 兜底与终态投影 `final_context_projection` 落库；移除前置动态召回记忆自动注入并在 System Prompt 中引导按需检索 `memory_search`；支持历史轮次原生工具消息与终态投影还原、超长截断及与 `countContextTokens` 一致计数 |
| `com.athena.run.worker` & `com.athena.tool.runtime` | 演进 `SubagentDispatchSupport`、`SubagentLifecycleSupport`、`AthenaToolExecutionBridge`、`ToolRunView`、`ToolGovernanceService`；新增 `ToolReadOnlyPolicy`、`SubagentResultValidator` | 接入内置只读探索子代理 `builtin_explorer`；`RunToolSnapshot.readOnlyEnforced` 透传至 `ToolRunView.readOnlyEnforced`，展示与执行双入口共用 `ToolReadOnlyPolicy` 按 `ToolGovernanceService` 当前状态实时校验 `READ_ONLY`（含自动追加的 `get_tool_call_result`）；父 Run 接收处通过 `SubagentResultValidator` 强制校验四栏结构与 `subagentResultMaxTokens` 上限 |

---

## 4. 三阶段详细实施蓝图

### 4.1 Phase 1：精准 Token 记账、策略与 Schema 演进、Tool Clearing

**目标**：建立与 `chat_completions` 协议一致的 Token 记账与阈值映射基座，消除高频零散清理导致的缓存抖动。

#### 4.1.1 Usage 扩展、水位记账与阈值映射

- `OpenAiStreamingClient.UsageInfo` 扩展为 5 元组 `(inputTokens, outputTokens, totalTokens, cachedInputTokens, reasoningTokens)`，保留三参兼容构造重载。
- `OpenAiStreamSupport.parseUsage` 仅面向 `chat_completions` 响应解析标准字段（`prompt_tokens_details.cached_tokens`、`completion_tokens_details.reasoning_tokens`）及 DeepSeek 兼容字段（`prompt_cache_hit_tokens`、`prompt_cache_miss_tokens`）。
- **窗口水位记账公式**：OpenAI 的 `prompt_tokens` 已包含 `cached_tokens`，DeepSeek 的 `prompt_cache_hit_tokens + prompt_cache_miss_tokens` 等于 `prompt_tokens`，`reasoning_tokens` 属于 `completion_tokens`。下一轮窗口估算公式为：
  `下一轮窗口估算 = 上一轮 prompt_tokens + (completion_tokens - reasoning_tokens) + 本轮新增工具结果本地计数`
  请求前的阈值判断仍以本地 `TokenCounter` 估算为准，并利用上一轮真实 Usage 校准本地估算偏差。
- **阈值基准与比例命名**：动态触发上限采用 `ContextBudgetCalculator` 计算出的 `effectiveTriggerTokens`（即 `min(policy.triggerTokens, floor(usableInputWindow * triggerRatio))`）；确定性兜底锚定 `hardInputLimitTokens`（`0.95 * usableInputWindow`）。全部动态水位与步长均以 `effectiveTriggerTokens` 为基数并按比例计算，由 `LlmProperties` 承载：
  - `toolClearingRatioOfTrigger`（默认 `0.45`）→ `toolClearingTriggerTokens`
  - `preheatRatioOfTrigger`（默认 `0.75`）→ `preheatTriggerTokens`
  - `refreshStepRatioOfTrigger`（默认 `0.15`）→ `refreshStepTokens`
  - `clearThresholdRatioOfTrigger`（默认 `0.05`）→ `clearThresholdTokens`

#### 4.1.2 DB 迁移（`V2__context_engineering_policy.sql`）与配置演进

- **Phase 1 交付顺序与同步路径切换**：在 Phase 1 同步将 `RunContextCompressionSupport` 中现有同步压缩路径（`tryCompressHistory` 与 `summarizeMidRunTrajectory`）切换为调用 `CompactionPromptBuilder` 基础模式（复用当前主 Run 的 `RuntimeModelProfile`、代码常量模板 `v1_6_section`、同前缀 `tools` + `tool_choice: "none"` 及统一窗口校验 `finalInputTokens + requestMaxOutputTokens <= runtime.contextWindowTokens()`），不再读取 `compression_model_profile_id` 与 `compression_prompt_version_id`。`V2__context_engineering_policy.sql` 与上述替代路径及 6 处 Java 侧依赖删除在同一 Phase 交付，避免中间出现悬空调用。
- **`llm_compression_policy_versions` 表**：
  - 直接删除 `compression_model_profile_id` 列及外键 `fk_compression_policy_model`。
- **`llm_model_profile_versions` 表**：
  - 新增 `cached_input_price_ratio`（`DOUBLE PRECISION NOT NULL DEFAULT 0.25`，约束 `> 0 AND <= 1`），用于表示模型缓存命中输入单价与未命中输入单价的比值 $c$。
- **`session_context_summaries` 表（含存量回填与唯一约束）**：
  - 删除 `compression_model_profile_id` 列及外键 `fk_context_summaries_model`（摘要记录已有 `run_id` 外键关联 `runs` 表，需要追溯执行模型时直接关联主 Run 的模型快照）。
  - 删除 `compression_prompt_version_id` 列及外键 `fk_context_summaries_compression_prompt`。
  - 新增 `template_version VARCHAR(32)`：先将存量记录回填为 `'legacy_v0'`，再设置为 `NOT NULL DEFAULT 'v1_6_section'`，避免历史摘要被误标为 `'v1_6_section'`。
  - 新增 `adopted_at TIMESTAMPTZ NULL`：紧接着执行 `UPDATE session_context_summaries SET adopted_at = created_at WHERE adopted_at IS NULL` 将存量摘要回填为已采纳，防止其被双指针误判为预热候选（后续新预热写入时 `adopted_at = NULL`；采纳时原子更新为 `adopted_at = now()`；同步直接生效记录 `adopted_at = created_at`）。
  - 清理历史同一 `(session_id, covered_through_sequence)` 重复记录（按 `created_at DESC, id DESC` 保留最新一条）后，新增唯一约束 `uq_context_summaries_session_coverage UNIQUE (session_id, covered_through_sequence)`。
- **`runs` 与系统提示词表（按外键依赖顺序执行）**：
  - `V2__context_engineering_policy.sql` 须严格按以下四步顺序清理 `kind = 'compression'`，避免被 `ON DELETE RESTRICT` 外键拦截：
    1. 删除 `runs.compression_prompt_version_id`（含外键 `fk_runs_compression_prompt_version`）与 `session_context_summaries.compression_prompt_version_id`（含外键 `fk_context_summaries_compression_prompt`）；
    2. 删除 `system_prompt_settings` 中 `kind = 'compression'` 的记录；
    3. 删除 `system_prompt_versions` 中 `kind = 'compression'` 的记录（同类记录一并删除以满足自引用外键约束）；
    4. 重建 `ck_system_prompt_settings_kind` 与 `ck_system_prompt_versions_kind` 为 `CHECK (kind IN ('main'))`。
  - `runs` 表新增单列 `final_context_projection JSONB NULL`，用于完整记录主 Run 最后一次主请求的不可变上下文投影，Schema 为：
    ```json
    {
      "version": 1,
      "active_summary": "可选，已生效的 Run 内摘要正文",
      "covered_through_execution_sequence": 120,
      "cleared_tool_call_ids": ["call_01", "call_02"],
      "dropped_execution_sequences": [101, 102],
      "fallback_omission_injected": false,
      "has_recall_tool": true
    }
    ```
    应用层校验 `active_summary` 与 `covered_through_execution_sequence` 必须同时为空或同时非空（非空时序号 `> 0`）。
  - 不可逆变更说明：删除 `runs.compression_prompt_version_id` 与 `session_context_summaries.compression_prompt_version_id` 后，历史 Run 与历史摘要将无法追溯当时使用的旧压缩提示词版本。
  - Java 侧同步修改 6 处依赖：`SystemPromptKind`、`RunEntity`、`SessionContextSummaryEntity`、`RunService`、`SubagentDispatchSupport`、`RunContextCompressionSupport`。
- **`LlmProperties` 与前端演进**：
  - `LlmProperties` 新增 `toolClearingRatioOfTrigger`（默认 `0.45`）、`preheatRatioOfTrigger`（默认 `0.75`）、`refreshStepRatioOfTrigger`（默认 `0.15`）、`clearThresholdRatioOfTrigger`（默认 `0.05`，校验均在 `(0, 1)` 且 `toolClearingRatioOfTrigger < preheatRatioOfTrigger`）、`asyncWaitTimeoutMs`（默认 `5000`）、`toolClearingExcludeTools`（默认包含 `builtin_memory_search` / `memory_search`、`builtin_memory_save` / `memory_save`、`builtin_memory_update` / `memory_update`、`builtin_session_history_search` / `search_session_history`、`builtin_tool_call_result_get` / `get_tool_call_result`）、`toolResultIngressMaxChars`（默认 `16000`，Run 内单条工具返回入上下文截断上限字符数）、历史轮次单条工具消息长度限制配置 `historyToolArgsMaxChars` 与 `historyToolResultMaxChars`（默认与 `toolResultIngressMaxChars` 对齐以避免跨轮二次缩短破坏前缀缓存），以及子代理结构化回传上限 `subagentResultMaxTokens`（默认 `800`）。
  - 前端管理端同步移除独立压缩模型选择器与压缩系统提示词配置入口，新增模型级 `cached_input_price_ratio` 的编辑与校验。

#### 4.1.3 Tool-Result Clearing 升级（`MidRunContextCompactor`）

- **入口限流放宽与回查豁免**：将 `MidRunContextCompactor.truncateToolResultForContext` 的入口截断上限从固定 `4000` 字符改为读取 `LlmProperties.toolResultIngressMaxChars`（默认 `16000` 字符，超限时按头尾截断并附 `tool_call_id` 回查提示），保障当前轮次常规工具输出完整可见，过 2 轮后交由 Tool Clearing 清理释放空间；同时在入口截断调用点（`ToolRoundCoordinator`、`ToolResultPersistenceSupport`、`RunContextAssembler`）对 `get_tool_call_result` 豁免入口截断，防止回查分片被二次截断。
- **粘性清理（Sticky Clearing）**：在 Run 上下文及 `RunContextSnapshotStore.RunContextSnapshot`（`SCHEMA_VERSION = 2`）中新增 `clearedToolCallIds` 集合。每次评估前先无条件将 `clearedToolCallIds` 对应旧工具输出投影为 `[cleared]` 占位符，锁定前缀；若 Redis 快照未命中（过期、不可用或超限），回退数据库全量重放（`clearedToolCallIds` 置空）并在下一次主请求前重新执行 Tool Clearing 评估。
- **双闸门低频批清**：当水位达到 `toolClearingTriggerTokens` 后，先统计可回收过期 `tool_result` 的总 Token 数；若小于 `clearThresholdTokens`（`effectiveTriggerTokens * clearThresholdRatioOfTrigger`）则跳过清理以保留当前前缀缓存；达标后一次性批量清理并将对应 `toolCallId` 写入 `clearedToolCallIds`，随后重新计算清理后的水位。仅当清理后水位仍达到后续阈值时，才触发异步预热或硬上限切换。
- **双名排除名单与保护边界**：Tool Clearing 保留 `assistant(tool_calls)` 参数与 `tool_call_id` 留痕，原始完整输出保留于数据库 `execution_messages`，支持后续通过 `get_tool_call_result` 可逆回查。清理前先根据 `tool_call_id` 反查对应的函数名，参考现有 `isRecallToolDefinition` 采用工具 ID 与函数名双名匹配，豁免 `LlmProperties.toolClearingExcludeTools` 中的工具输出。末条并行结果保护沿用现有 `findToolRounds` 与 `KEEP_RECENT_TOOL_ROUNDS = 2` 逻辑。
- **管线执行顺序**：每轮请求前按「重放粘性 `clearedToolCallIds` → `clear_tool_uses` → 重算水位 → `async_preheat` / 瞬时切换 → `deterministic_fallback`」顺序执行。

#### 4.1.4 长期记忆按需检索、常态沉淀与原始回源约束

- 移除 `RunContextCompressionSupport` 在每轮最新 `user` 消息前自动注入 `dynamicRecalledText`（`recalledSection`）的逻辑，仅保留 `pinnedMemoryContext` 随参考上下文稳定注入，避免上一轮动态记忆在下一轮被移除导致整轮前缀缓存失效。
- 通过 `RunPromptContextSupport` 在 System Prompt 中定义 `user_memories` 常态沉淀、`memory_search` 按需主动检索以及 `execution_messages` 回源核验规范，不在工具结果末尾注入提示。

---

### 4.2 Phase 2：同前缀异步无感压缩引擎与成本路由

**目标**：消除 Run 内与跨轮次的同步压缩阻塞，同时通过同前缀对齐与数学拐点路由控制后台摘要算力成本。

#### 4.2.1 统一摘要请求构造与成本路由（`CompactionPromptBuilder`）

- **公共请求头与统一窗口校验**：全部后台摘要与同步降级请求统一复用当前主 Run 的 `RuntimeModelProfile`、原始 `System Prompt` 与消息归一化序列化，携带与主请求逐字节一致的 `tools` 数组并显式设置 `tool_choice: "none"`；主模型为推理模型时单独控制 `reasoning_effort` 以降低耗时与成本。废止用 `usableInputWindow` 校验“输入 + 输出”的做法（`usableInputWindow` 本身已扣除半窗封顶的输出预留，避免重复扣减）。所有主请求及全部摘要请求（首次全量、模式 A、模式 B、同步降级、跨轮预热）均按最终装配后的完整内容（`System Prompt + tools + messages`）统一执行总窗口校验：
  $$\text{finalInputTokens} + \text{requestMaxOutputTokens} \le \text{runtime.contextWindowTokens()}$$
  其中主请求输出预算 `effectiveMainMaxOutputTokens = min(runtime.maxOutputTokens(), runtime.contextWindowTokens() / 2)`，摘要请求输出预算 `targetSummaryTokens = min(summaryBudgetTokens, runtime.maxOutputTokens())`。
- **摘要请求超窗降级链**：模式 A 超出总窗口时自动回退至模式 B；若模式 B、首次全量、同步降级或跨轮预热按完整内容计算仍超出 `runtime.contextWindowTokens() - targetSummaryTokens`，按最旧完整工具轮次从输入前端逐轮裁剪（若单轮仍超限则对其内超大 `tool` 结果执行二次头尾截断）直至满足窗口约束；若裁剪至最小语义单元仍无法装入，则放弃本次 LLM 摘要调用并记录告警，Run 内转入 `deterministic_fallback`。
- **6 栏模板常量化**：摘要模板作为代码常量维护（版本标识 `v1_6_section`，写入 `session_context_summaries.template_version`），固定为 6 栏结构（用户意图、已完成工作、报错与纠偏、当前进展、待办清单、关键精确锚点），其中第 6 栏保留精确标识、数值及来源 `tool_call_id` 引用供压后回源核验。
- **实测命中率驱动的成本路由与消息序列布局**：设旧前缀 Token 数为 $P$、未总结增量 Token 数为 $I$（两者均不含两种模式共有的 `System` 与 `tools` 部分）、旧摘要 Token 数为 $S$、模型 `cached_input_price_ratio` 为 $c$。根据最近一次主请求真实供应商 Usage 计算有效前缀命中率 $\alpha = \text{cached\_tokens} / \text{prompt\_tokens} \in [0, 1]$（当首轮冷启动无历史命中数据、供应商未返回 `cachedInputTokens` 或实测 `cachedInputTokens == 0` 时，置 $\alpha = 0$）。模式 A 预期输入成本为 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I)$，模式 B 跳过旧历史前缀 $P$ 成本为 $S + I$，两者路由条件为 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I) < S + I$（冷启动或 Usage 缺失时 $\alpha = 0$，即 $P + I < S + I$，直接路由至模式 B）：
  - **首次全量 / 同步降级**：`messages` 为 `[原 System] + [全量历史] + [首次建摘要 user 指令]`。
  - **滚动更新 A（全前缀缓存模式）**：当满足 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I) < S + I$ 且通过统一总窗口校验时触发。`messages` 前 6 段与主请求前缀逐字节一致，仅第 7 段为后台摘要新增后缀：
    1. `[原 System]`：主 Run 原始 System Prompt；
    2. `[跨轮会话摘要 / 静态固定记忆参考上下文 + ACK]`（可选）：位于 `system` 之后、未压缩历史轮次之前，仅在存在已采纳的 `session_context_summaries` 或静态固定记忆时出现；
    3. `[未压缩历史轮次]`（可选）：含历史轮次原生 `assistant(tool_calls)` / `tool` 消息对或存在 `final_context_projection` 的历史 Run 终态投影视图；
    4. `[本轮 user 消息]`：当前 Run 的用户原始提问，`safePrefixEnd` 锚定于此消息之后；
    5. `[Run 内已生效执行摘要 + ACK]`（可选）：严格位于 `safePrefixEnd` 处（紧跟在本轮 `user` 消息之后、本轮工具轨迹之前），仅在当前 Run 已发生过轮次内压缩切换时出现；
    6. `[本轮工具执行轨迹]`：覆盖边界 `coveredThroughExecutionSequence` 严格落在完整工具轮次末尾，已被 Tool Clearing 清理的旧工具结果保持 `[cleared]` 占位符，已由 `deterministic_fallback` 丢弃的轮次保持省略；
    7. `[融合更新 user 指令]`：唯一追加在末尾的新增 `user` 消息；若第 5 段已包含 Run 内旧摘要，该指令仅引用上文旧摘要与后续新增轨迹进行融合，不重复附带旧摘要正文。
  - **滚动更新 B（纯增量模式）**：当 $(\alpha \cdot c + (1 - \alpha)) \cdot (P + I) \ge S + I$、$\alpha = 0$（冷启动/Usage 缺失/未命中）或模式 A 超出窗口上限时触发。`messages` 按 `system` → `user(旧摘要正文)`（若增量首条为 `user` 消息则补 `assistant(ACK)`）→ `[未总结增量消息（上次覆盖边界之后的原生 assistant(tool_calls) 与 tool 消息对）]` → `user(融合更新指令)` 顺序组装，并经统一总窗口校验与超窗裁剪。该结构既保持 `tools` + `System` 前缀缓存命中及 $S + I$ 常数输入成本，又满足所有 OpenAI 兼容接口对 `system` 后首条非系统消息为 `user` 的协议约束。

#### 4.2.2 Run 内异步压缩状态机（`AsyncMidRunCompactor`）

- **单飞守卫与可比较序号建模**：`ChatMessage` 本身不携带 `execution_messages.sequence`，且 `tool_call_id` 为字符串不可比较先后。Run 内存上下文与 `RunContextSnapshot` 维护与 `messages` 一一对应的并行序号列表 `messageExecutionSequences`（每条执行消息记录其 `execution_messages.sequence`，前缀非执行消息记为 `0`）。每个 Run 持有独立状态锁、取消标志 `cancelledOrSuspended` 与唯一后台槽位：清理后水位达到 `preheatTriggerTokens` 或增量达到 `refreshStepTokens` 且槽位空闲时，加锁深拷贝消息快照与并行序号列表，记录可比较的整数边界 `coveredThroughExecutionSequence`（要求覆盖边界严格落在完整工具轮次的末尾，即 `assistant(tool_calls)` 及其全部对应 `tool` 结果之后），提交至专用守护线程池；槽位忙碌时直接跳过。
- **单一写入所有权与内存热备写回**：确立 `RunContextSnapshotStore` 的**单一写入所有权**——仅持有活跃租约的 Run 主执行线程允许调用 `RunContextSnapshotStore.save` 或 `delete`，后台异步任务严禁直接读写 Redis 快照。后台任务仅产出内存候选 `(candidateSummary, candidateCoveredSeq)`，回调时先加锁校验 `!cancelledOrSuspended && candidateCoveredSeq > activeCoveredThroughExecutionSequence && candidateCoveredSeq > preheatedCoveredThroughExecutionSequence`：通过则更新内存热备区 `(preheatedSummary, preheatedCoveredThroughExecutionSequence)`，否则直接丢弃。
- **瞬时切换、完整主请求校验与最终兜底**：撞破 `effectiveTriggerTokens` 时，若热备摘要就绪，依据 `preheatedCoveredThroughExecutionSequence` 定位未总结尾部（校验切分点落在完整工具轮次末尾、后续首条消息不为 `tool` 角色），在 `safePrefixEnd` 处沿用现有 `user(摘要) + assistant(ACK)` 结构进行消息替换（保持 `tool_use` / `tool_result` 成对完整性，不合并连续 `user` 消息），同步更新 `activeMidRunSummary`、`activeCoveredThroughExecutionSequence` 与 `messageExecutionSequences` 并清空热备区。若撞线时热备未就绪且后台任务运行中，限时等待 `asyncWaitTimeoutMs`；超时或无后台任务则主线程同步降级生成摘要并立即更新已生效的 `activeMidRunSummary` 与 `activeCoveredThroughExecutionSequence`。
  - **完整主请求窗口校验**：每次切换或同步降级采纳后（含未触发切换但超 `hardInputLimitTokens` 的主请求），必须对**完整装配后的主请求**（`System Prompt + tools + 参考上下文 + 摘要/ACK + 尾部消息`）重新计数 `totalTokens`，同时校验 `totalTokens <= hardInputLimitTokens` 与 `totalTokens + effectiveMainMaxOutputTokens <= runtime.contextWindowTokens()`。
  - **超窗兜底与中止规则**：若同步摘要失败，或采纳摘要后完整主请求仍超出 `hardInputLimitTokens` 或 `runtime.contextWindowTokens() - effectiveMainMaxOutputTokens`，立即执行 `deterministic_fallback`（按最旧完整工具轮次丢弃，并将被丢弃轮次的执行序号记录至 `droppedExecutionSequences`，注入省略提示并置 `fallbackOmissionInjected = true`）及超大尾部工具结果截断，随后再次校验完整主请求；若缩减至最小不可再分单元后仍满足 `totalTokens + effectiveMainMaxOutputTokens > runtime.contextWindowTokens()`，中止本次 LLM 请求，以错误码 `context_window_exceeded` 标记 Run 失败。
- **快照字段清单、挂起与恢复降级**：
  - `RunContextSnapshot` 升级为 `SCHEMA_VERSION = 2`，除原有字段外完整持久化：`activeMidRunSummary`、`activeCoveredThroughExecutionSequence`、`preheatedSummary`、`preheatedCoveredThroughExecutionSequence`、`clearedToolCallIds`、`droppedExecutionSequences`、`fallbackOmissionInjected`、`hasRecallTool` 与 `messageExecutionSequences`。
  - 当 Run 进入 `waiting_for_approval`、`waiting_for_subagents`、`waiting_for_input` 挂起状态前，Run 主执行线程先加锁置 `cancelledOrSuspended = true` 并取消在途后台任务，确认阻断后台回调后再持久化 `RunContextSnapshot`（v2）；发生完成、取消、失败终态时，同样先置 `cancelledOrSuspended = true` 并取消在途任务，再执行 `RunContextSnapshotStore.delete`。
  - **恢复与未命中降级**：从 Redis 快照恢复或租约过期跨 Worker 接管时，若命中 `SCHEMA_VERSION = 2` 快照，直接恢复全部已生效摘要、热备摘要、`activeCoveredThroughExecutionSequence`、`clearedToolCallIds`、`droppedExecutionSequences`、`fallbackOmissionInjected` 与 `messageExecutionSequences`，后续仅在覆盖边界继续推进时触发新预热。若 Redis 快照未命中（过期、不可用、反序列化失败或超 `maxBytes`），则回退数据库全量重放 `execution_messages`（`clearedToolCallIds`、`droppedExecutionSequences`、`activeCoveredThroughExecutionSequence = 0` 与热备区均重置为空），并在下一次主请求前重新执行一轮 Tool Clearing 与阈值评估。
- **终态投影落库**：主 Run 完成时，若最后一次发出的主请求发生过 Tool Clearing（`clearedToolCallIds` 非空）、轮次内摘要切换（`activeCoveredThroughExecutionSequence > 0`）或 `deterministic_fallback`（`droppedExecutionSequences` 非空或 `fallbackOmissionInjected == true`）任一变更，终态收尾阶段在事务内将完整投影写入 `runs.final_context_projection`。
- **日志计量**：后台消耗的 Token 单独记录 `context_compression_event` 日志，不计入主 Run 对外展示的 `RunUsage`。

#### 4.2.3 跨轮次（Session 级）异步预热（`AsyncSessionCompactionService`）

- **触发时机、分布式单飞与成本说明**：挂载至 `RunFinalizationSupport.completeRunWithAnswer` 末尾（仅对 `depth == 0` 主 Run 触发）。仅当会话自上次已采纳锚点以来的累计 Token 达到高水位（`>= 0.80 × effectiveTriggerTokens`）时，基于 Redis 分布式锁（`athena:session:compact:lock:{sessionId}`）执行单飞异步预热；中低水位短会话结束时不触发跨轮预热。跨轮预热的输入形态与主请求不同，除 `System` 与 `tools` 外无法命中前缀缓存，成本估算按未命中输入单价计算，并同样受统一总窗口校验与超窗裁剪规则约束。
- **融合区间界定与逐轮还原**：设当前会话最新已采纳摘要锚点为 `prevAdoptedSeq`（无则为 `0`），本 Run 触发的 `user` 消息序号为 `currentUserSeq`，本 Run 最终 `assistant` 答复序号为 `currentAssistantSeq`（`prevAdoptedSeq < currentUserSeq < currentAssistantSeq`）。
  - **中间历史区间（排他上界）**：严格加载 `conversation_messages.sequence ∈ (prevAdoptedSeq, currentUserSeq)` 内已完成的 `depth == 0` 历史消息，并**按历史 Run 逐轮复用同一套历史 Run 还原规则**（若某历史 Run 存在 `runs.final_context_projection`，按投影还原摘要、已清理 `[cleared]` 占位符及丢弃轮次；否则从 `execution_messages` 还原其原生 `assistant(tool_calls)` / `tool` 消息对与最终 `assistant` 答复），避免丢失中间 Run 的工具轨迹或破坏投影一致性。
  - **本轮段拼接（无重复）**：在中间历史之后，仅拼接本 Run 触发的 `user` 消息、本 Run 终态投影（若存在 `final_context_projection` 则按投影还原 Run 级摘要、尾部轨迹、`[cleared]` 与省略提示；若无但存在未切换热备摘要 `S_last`，则按 `S_last + 其覆盖边界之后的执行尾部` 拼接；否则由 `RunContextTranscriptSupport` 还原/汇总本轮执行轨迹），最后仅拼接一次本 Run 最终 `assistant` 答复。
- **数据库原子校验写入**：写库时 `covered_through_sequence` 取 `currentAssistantSeq`，`template_version` 写入 `'v1_6_section'`，`adopted_at` 写入 `NULL`。为彻底兜底 Redis 分布式锁过期后的并发/迟到写入，数据库事务内先锁定会话或校验 `currentAssistantSeq > COALESCE(MAX(covered_through_sequence), 0)`，并依赖唯一约束 `uq_context_summaries_session_coverage UNIQUE (session_id, covered_through_sequence)` 保证幂等与单调递增；校验不通过或唯一键冲突时安全丢弃迟到结果。
- **双指针条件采纳与数据库原子边界**：`RunContextCompressionSupport` 读取摘要时严格受当前 Run 的 `contextCutoffSequence` 约束，维护两个指针：
  - **最新已采纳摘要指针**（`adopted_at IS NOT NULL AND covered_through_sequence <= contextCutoffSequence`）：按 `covered_through_sequence DESC, created_at DESC` 取第一条，决定本轮历史消息的加载起点 `adoptedAnchorSeq = covered_through_sequence`（无则为 `0`）与注入参考上下文的旧摘要。
  - **最新预热摘要指针**（`adopted_at IS NULL AND covered_through_sequence > adoptedAnchorSeq AND covered_through_sequence <= contextCutoffSequence`）：按 `covered_through_sequence DESC, created_at DESC` 取第一条，仅作为超限候选。仅当基于「最新已采纳摘要 + `(adoptedAnchorSeq, contextCutoffSequence]` 历史」计算出的本轮上下文总量超过 `effectiveTriggerTokens` 时，才尝试切换采纳该预热摘要，并执行数据库原子条件更新：
    ```sql
    UPDATE session_context_summaries s
    SET adopted_at = now()
    WHERE s.id = :candidateId
      AND s.session_id = :sessionId
      AND s.adopted_at IS NULL
      AND s.covered_through_sequence <= :contextCutoffSequence
      AND s.covered_through_sequence > COALESCE(
          (SELECT MAX(a.covered_through_sequence)
           FROM session_context_summaries a
           WHERE a.session_id = :sessionId AND a.adopted_at IS NOT NULL), 0);
    ```
    若影响行数为 `1`，立即切换至该摘要并重新加载 `sequence > candidate.covered_through_sequence` 的历史；若影响行数为 `0`（说明并发请求已抢先采纳或推进了锚点），重读最新已采纳摘要指针并重新评估；未超限时历史加载起点维持在 `adoptedAnchorSeq`，保留原文与既有前缀缓存。
- **历史轮次携带原生工具调用消息与超长截断**：
  - 跨轮历史加载（`RunContextCompressionSupport.assembleMainChatMessages` 与 `countContextTokens`）从 `execution_messages` 按 `run_id` 与 `sequence` 升序还原历史 Run 的原生 `assistant(tool_calls)` 与 `tool` 消息对（过滤召回类工具，与 Run 内消息协议格式一致），再衔接该轮最终 `assistant` 答复。
  - **单条不可变长度限制与截断**：历史工具调用的 `arguments` 超过 `historyToolArgsMaxChars` 时，执行确定性截断并封装为合法 JSON 占位结构（避免破坏 `chat_completions` 对参数 JSON 的解析约束）；历史 `tool` 结果复用 Run 内入口截断规则（`MidRunContextCompactor.truncateToolResultForContext`，`historyToolResultMaxChars` 与 Run 内入口阈值对齐），确保未压缩历史轮次在跨轮时与上一轮逐字节一致，超限部分附加包含 `tool_call_id` 的截断标记以引导按需通过 `get_tool_call_result` 获取完整原文。
  - **总量治理交由双指针跨轮摘要**：取消跨轮历史工具消息总量滑动降级改写，多轮累积总水位超过 `effectiveTriggerTokens` 时，由双指针一次性切换采纳跨轮预热摘要（或触发同步跨轮压缩），避免每轮改写最旧工具结果引发前缀缓存抖动。
  - **计数一致性**：`countContextTokens` 与 `assembleMainChatMessages` 复用同一套展开、投影还原与截断逻辑，确保阈值判断与实际请求内容完全一致。
  - **历史 Run 终态投影还原**：
    - 当历史 Run 的 `runs.final_context_projection` 非空时，`RunContextCompressionSupport.assembleMainChatMessages` 与 `countContextTokens` 严格按该投影完整还原上一轮最后一次主请求的实际消息形态（不再从原始 `execution_messages` 恢复已清理或已丢弃内容）：
      1. **执行起点与 Run 级摘要**：若 `covered_through_execution_sequence` 非空，仅展开 `sequence > covered_through_execution_sequence` 的 `execution_messages`；若未切换摘要（`covered_through_execution_sequence` 为空），从本轮首条 `execution_messages` 开始展开，但跳过以下被投影变更的条目。
      2. **省略提示与已丢弃轮次**：若 `fallback_omission_injected == true`，在 `user` 消息之后（以及 Run 级摘要之后，若有）注入与 Run 内 `injectMidRunOmissionNotice` 逐字节一致的省略提示 `user/assistant(ACK)` 对（使用投影中的 `has_recall_tool`）；并跳过所有归属 `dropped_execution_sequences` 的工具轮次。
      3. **已清理工具结果**：展开剩余尾部 `tool` 消息时，若其 `tool_call_id` 位于 `cleared_tool_call_ids` 中，直接输出与 `MidRunContextCompactor.buildClearedPlaceholder(toolCallId, hasRecallTool)` 逐字节一致的 `[cleared]` 占位符。
      4. **兜底衔接**：最后衔接该历史 Run 的最终 `assistant` 答复。
    - 双指针条件采纳保持统一语义：后续轮次先基于「最新已采纳摘要 + 其后历史（含历史 Run 的终态投影视图）」计算总水位；未超过 `effectiveTriggerTokens` 时保留该终态投影视图，超过 `effectiveTriggerTokens` 时再切换采纳 `adopted_at IS NULL` 的跨轮预热摘要并原子更新 `adopted_at`。
- **跨轮缓存断点边界**：取消前置动态召回记忆块、取消跨轮总量滑动降级，并基于 `runs.final_context_projection` 还原上一轮最后一次主请求实际发送的投影状态（涵盖纯 Tool Clearing、轮次内摘要切换与 `deterministic_fallback` 三种场景），确保未触发跨轮摘要替换时，上一轮最后一次主请求的消息前缀与下一轮首个主请求的消息前缀**逐字节完全一致**。跨轮缓存断点仅在双指针超限一次性采纳新跨轮摘要（或历史工具参数触发单条截断）时产生。

---

### 4.3 Phase 3：空间维度隔离（内置只读探索子代理与结构化回传契约）

**目标**：将高噪音广度探索任务从主窗口剥离，从源头减少一次性过程数据进入主上下文。

1. **内置虚拟子代理 `builtin_explorer` 与展示/执行双入口实时只读授权**：
   - 在 `SubagentToolProvider` 中，当主 Run `depth < SubagentModels.MAX_SUBAGENT_DEPTH` 时默认暴露内置只读探索子代理 `builtin_explorer`（无需管理员预配数据库记录）。
   - 在 `SubagentDispatchSupport` 中为 `builtin_explorer` 构造虚拟运行配置：复用父 Run 模型快照，动态过滤父 Run 当前可用工具中严格满足 `ToolSideEffectLevel == READ_ONLY` 且不在 `FORBIDDEN_TOOL_IDS` 的工具，并在 `RunToolSnapshot` 中显式记录 `readOnlyEnforced = true`，由 `ToolRunResolver` 透传至 `ToolRunView.readOnlyEnforced`。
   - **双入口共用实时只读判定（`ToolReadOnlyPolicy`）**：`AthenaToolExecutionBridge.listToolsForRun`（工具展示）与 `AthenaToolExecutionBridge.prepareToolCall`（工具调用执行）共用 `ToolReadOnlyPolicy`，在白名单校验之后、当 `currentRun.readOnlyEnforced()` 为 `true` 时，按 `ToolGovernanceService` 当前数据库/治理状态实时复核**解析后的目标工具 ID**：
     - 必须同时满足 `ToolSideEffectLevel == READ_ONLY` 且不在 `FORBIDDEN_TOOL_IDS` 中；
     - `SubagentDispatchSupport.buildEffectiveAllowedTools` 自动追加的 `get_tool_call_result` 纳入同一规则校验，不设特例豁免；
     - 若某工具在子 Run 排队或挂起期间被管理员调整为 `WRITE` / `UNKNOWN` 等非只读等级，`listToolsForRun` 将其从可见列表剔除，`prepareToolCall` 返回 `ToolExecutionResult.error("subagent_tool_not_read_only", ...)` 拒绝执行。
   - 实施前逐一核对内置工具（含 `builtin_sandbox_execute`、`builtin_skill_execute`、`get_tool_call_result` 等）的副作用等级标注，确保写操作与未知副作用工具不进入只读列表。未声明注解的只读 MCP 工具默认等级为 `UNKNOWN`，需由管理员通过 `ToolGovernanceService` 手工将其 `side_effect_level` 覆写为 `READ_ONLY` 后方可被 `builtin_explorer` 展示与调用。
2. **结构化精炼回传契约、父 Run 接收校验与调度规范**：
   - 在 `RunPromptContextSupport` 中为所有子智能体（含 `builtin_explorer` 与自定义子智能体）注入统一回传约束：最终答复按 Token 上限控制在 `500–800` Tokens 以内，按「核心结论 / 关键实体与精确锚点 / 已验证依据 / 未确认项」四栏结构输出。
   - **父 Run 接收处强制校验（`SubagentResultValidator`）**：在 `SubagentLifecycleSupport.backfillParentToolCall` 汇聚子 Run 最终结果并回填父 Run `tool` 消息前，对实际载荷执行两项确定性校验（子 Run 原始完整输出仍保留在子 Run 的 `execution_messages` 中）：
     1. **四栏结构校验**：检查是否包含全部四栏标题；若缺失任一栏，按标准四栏模板确定性补齐（将原正文归入「核心结论」，缺失栏位显式填充 `（子代理未显式提供）`），并记录 `subagent_result_schema_noncompliant` 警告日志；
     2. **Token 上限校验与截断**：使用主 Run `TokenCounter` 计数，若超过 `LlmProperties.subagentResultMaxTokens`（默认 `800` Tokens），按栏位优先级（优先完整保留「核心结论」与「关键实体与精确锚点」）执行确定性截断，末尾附带子 Run 原始输出回查标识。
   - 为主代理系统提示注入空间隔离调度规范：多文档交叉核对、广度知识库检索、多份日志归因等高噪音只读任务优先并行委派 `builtin_explorer`；强耦合连续决策与写操作留在主窗口执行。

---

## 5. 核心流程图

```mermaid
flowchart TD
    A["主 Run 每轮循环入口"] --> B["重放 clearedToolCallIds -> 达 0.45x 且可清 >= 0.05x 时批清旧 tool_result -> 重算水位"]
    B --> E{"清理后水位 > effectiveTriggerTokens?"}

    E -- "否" --> W1{"完整主请求超总窗口?"}
    E -- "是" --> G{"热备摘要就绪?"}
    G -- "是" --> H["瞬时切换: 按覆盖边界定位尾部 + 沿用摘要/ACK 结构替换"]
    G -- "否" --> I["限时等待后台任务 (asyncWaitTimeoutMs)"]
    I -- "超时/无任务" --> J["主线程同步降级生成摘要 + 更新已生效覆盖边界"]
    I -- "按时返回" --> H
    J --> H
    H --> H2{"完整主请求 > hardInputLimitTokens 或超总窗口?"}
    W1 -- "否" --> F["发起主模型推理请求"]
    W1 -- "是" --> H3["执行 deterministic_fallback 与尾部截断"]
    H2 -- "是" --> H3
    H2 -- "否" --> F
    H3 --> H4{"最小单元仍超模型总窗口?"}
    H4 -- "是" --> H5["中止请求, 标记 Run 失败 (context_window_exceeded)"]
    H4 -- "否" --> F

    F --> K["按 prompt_tokens + (completion - reasoning) 校准下一轮估算"]
    K --> L{"清理后水位 >= 0.75x 或增量 >= 0.15x 且槽位空闲?"}
    L -- "是" --> M["深拷贝快照与 messageExecutionSequences, 记整数边界, 投递后台"]
    L -- "否" --> N["跳过后台刷新"]

    M --> O["CompactionPromptBuilder: 携带一致 tools + tool_choice=none, 按实测命中率路由并校验总窗口"]
    O --> P{"newCoveredSeq > activeCoveredSeq 且未挂起/终态?"}
    P -- "是" --> Q["仅更新内存热备槽 (不写 Redis)"]
    P -- "否" --> S["丢弃过期或已取消结果"]

    A1["Run 主线程进入挂起或终态"] --> A1_C["先置 cancelledOrSuspended=true 并取消在途后台任务"]
    A1_C --> A1_S["挂起前由主线程保存 RunContextSnapshot (v2); 终态由主线程删除快照"]

    A2["主 Run 终态完成 (depth == 0)"] --> A3{"存在 clearing / 摘要切换 / fallback 变更?"}
    A3 -- "是" --> A4["持久化 runs.final_context_projection"]
    A3 -- "否" --> T{"累计水位 >= 0.80x 跨轮阈值?"}
    A4 --> T
    T -- "是" --> U["Redis 单飞锁异步预热: 按 (prevAdoptedSeq, currentUserSeq) 逐轮还原融合 -> DB 原子校验单调落库 (adopted_at=NULL)"]
    U --> V["下一轮双指针读取: 已采纳指针定起点, 按投影或原生轨迹还原; 超线时按 adoptedAnchor < candidate <= contextCutoffSequence 条件 UPDATE 采纳"]
```

---

## 6. 验证策略与工程约束

### 6.1 静态门禁与集成测试策略

所有测试均采用真实基础设施集成测试（连接真实 PostgreSQL、Redis 与本地可控 HTTP LLM 服务，不使用 Mock 替代核心协作链路）：

1. **静态门禁**：每个 Phase 完成后执行 `mvn checkstyle:check` 与编译检查，确保零新增抑制项、零超限违例。
2. **Phase 1 验证**：
   - 验证 OpenAI / DeepSeek 缓存与思考 Token 解析及水位记账公式；
   - 验证 `LlmProperties` 比例阈值映射、`toolResultIngressMaxChars` 入口截断生效与 `get_tool_call_result` 豁免入口截断、双名排除名单、末条并行保护与 Redis 快照恢复后的粘性清理重放；
   - 验证已移除前置动态召回记忆自动注入且多轮对话跨轮前缀连续；
   - 验证 `V2` 迁移按四步顺序删除旧外键与 `compression` 系统提示词、存量摘要回填 `template_version = 'legacy_v0'` 与 `adopted_at = created_at`、`UNIQUE (session_id, covered_through_sequence)` 约束、`runs.final_context_projection` 落库，以及同步压缩路径切换为 `CompactionPromptBuilder`（同主模型 + `v1_6_section`）和 6 处 Java 侧依赖联动。
3. **Phase 2 验证**：
   - 验证 `CompactionPromptBuilder` 同前缀 `tools` 携带、实测命中率 $\alpha$ 路由（含冷启动/Usage 缺失 $\alpha = 0$ 回退模式 B）、模式 A 不重复附带旧摘要、模式 B `system -> user(旧摘要)` 协议合规性，以及统一总窗口校验（含模式 B 超窗逐轮裁剪、切换后完整主请求超窗触发 `deterministic_fallback`、最小单元仍超模型总窗口以 `context_window_exceeded` 失败中止）；
   - 验证 `AsyncMidRunCompactor` 单飞跳过、超时同步降级、基于 `messageExecutionSequences` 的内存热备单调写回、`coveredThroughExecutionSequence` 完整工具轮次末尾对齐、单一写入所有权（后台迟到回调在挂起保存后与终态删除后均无法覆盖或重建快照）、`SCHEMA_VERSION = 2` 快照恢复保留 `activeCoveredSeq` 与快照未命中时回退 DB 重放并重新评估；
   - 验证 `AsyncSessionCompactionService` 在 `(prevAdoptedSeq, currentUserSeq)` 半开区间内按历史 Run 逐轮还原融合（含本轮答复不重复拼接）、Redis 锁过期迟到写入被 DB 原子拒绝、双指针严格遵守 `已采纳锚点 < 候选锚点 <= contextCutoffSequence` 及条件 `UPDATE` 原子采纳；
   - 验证跨轮历史原生工具消息成对还原、单条参数/结果不可变超长截断、无跨轮滑动降级且超限时由双指针一次性切换跨轮摘要、`countContextTokens` 与 `assembleMainChatMessages` 计数一致，以及**跨轮前缀逐字节比对断言**（直接比对上一轮最后一次主请求与下一轮首个主请求的实际发送 `messages` 前缀，覆盖纯 Tool Clearing、轮次内摘要切换、`deterministic_fallback` 三种场景）。
4. **Phase 3 验证**：
   - 验证 `builtin_explorer` 展示与执行双入口共用 `ToolReadOnlyPolicy`（含 `ToolGovernanceService` 覆写 MCP 工具等级、`builtin_sandbox_execute` / `builtin_skill_execute` 隔离、`get_tool_call_result` 走同一只读判定，以及工具在排队或挂起期间变更为非 `READ_ONLY` 后执行入口返回 `subagent_tool_not_read_only`）；
   - 验证并行派发及父 Run 接收处 `SubagentResultValidator` 对缺栏自动补齐四栏（记录 `subagent_result_schema_noncompliant`）与超 `subagentResultMaxTokens`（`800`）截断契约。
5. **前端与 E2E 验证**：验证管理端移除压缩模型与压缩提示词选择器、模型级 `cached_input_price_ratio` 编辑校验，以及 Playwright 端到端长对话验证。

### 6.2 量化验收指标与工程约束

验收需对比升级前后基线，基于真实供应商（支持 Prompt Cache）Usage 采集并核验以下三项量化指标及通过标准：

1. **缓存命中与前缀连续性**：
   - 统计未触发跨轮摘要切换场景下的跨轮前缀逐字节一致率，通过标准为 `100%`；
   - 按 Run 与按轮次统计 `cached_tokens / prompt_tokens`，多轮工具调用集成场景均值较升级前基线提升 `>= 30 个百分点` 或绝对命中率 `>= 60%`。
2. **后台 Token 消耗与路由成本**：
   - 基于真实供应商 Usage 对照模式 A 与模式 B 的实际命中输入、未命中输入与总成本（含冷启动/Usage 缺失自动回退模式 B 校验）；
   - 统计 `context_compression_event` 记录的后台摘要等效输入/输出成本占主 Run 总输入成本比例，通过标准为 `<= 15%`。
3. **撞线切换延迟**：
   - 统计触发 `effectiveTriggerTokens` 时的主线程阻塞等待耗时（命中热备与超时降级分别统计），通过标准为热备命中场景主线程切换阻塞 `P95 <= 50ms`，超时降级等待耗时严格受 `asyncWaitTimeoutMs` 封顶。

工程约束：

- **前缀字节级一致性**：后台异步摘要请求必须与主对话共用同一套消息归一化与 `tools` Schema 序列化器（键序稳定）。
- **后台算力开销控制**：通过 `preheatRatioOfTrigger` 与 `refreshStepRatioOfTrigger` 控制预热刷新频率。
- **滚动重写漂移兜底**：多轮滚动摘要存在字面漂移，精确标识与数值的完整召回依赖不可变原始记录（`search_session_history` 与 `get_tool_call_result`）回源核验。
