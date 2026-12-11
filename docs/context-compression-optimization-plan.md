# 上下文压缩策略优化技术设计方案

状态：设计已确认，待分阶段实施。

---

## 1. 背景与现有问题诊断

结合当前代码实现（主要涉及 `RunContextAssembler.java`、`RunExecutor.java`、`LlmCompressionPolicyVersionEntity.java`、`LlmModels.java`、`SubagentRunCoordinator.java`、`MemoryService.java` 与前端 `modelLlm.ts`），现行上下文压缩机制存在以下核心短板：

1. **仅覆盖主 Run 启动前，Run 内工具循环与子智能体无保护**：
   - `RunContextAssembler.buildContextMessagesWithCompression` 仅在主 Run（`depth = 0`）启动前执行一次同步摘要检查；一旦进入 `RunExecutor` 的多轮工具调用循环，后续追加的 `assistant(tool_calls)` 与 `tool(result)` 均不受任何阈值约束，极易因大工具输出或多轮探索触发 `context_length_exceeded`。
   - 子智能体（`depth > 0`）虽在 `SubagentRunCoordinator` 创建时透传了 `compressionPolicyVersionId` 与 `compressionPromptVersionId`，但 `RunContextAssembler.buildSubagentMessages` 完全未接入压缩逻辑。
2. **策略预算字段未真正生效**：
   - `llm_compression_policy_versions` 表、后端 DTO（`LlmModels`）及管理端 UI（`modelLlm.ts`）均已定义 `recent_ratio`、`recent_token_cap`、`summary_ratio`、`summary_token_cap`，但 `RunContextAssembler.tryCompressHistory` 仅使用了 `trigger_tokens` 与 `summary_token_cap`，切分点硬编码为 `history.size() - 2`，未按 token 预算切分也未对齐 `user` 轮次边界。
3. **静态全局阈值与模型窗口脱节**：
   - 仅依赖全局 `trigger_tokens`（默认 `48,000`），未结合各模型自身的 `context_window_tokens` 与 `max_output_tokens`，导致小窗口模型（如 32K）提前溢出，大窗口模型（如 128K/200K）无法自适应调节。
4. **工具 Schema 未计入上下文预算**：
   - `RunExecutor` 先调用 `contextAssembler.buildInitialMessages(...)`，之后才调用 `toolBridge.listToolsForRun(...)` 获取 `tools`。大量 MCP/内置工具的 JSON Schema 本身可能占用数千至上万 Token，未计入预算会导致实际请求提前超窗。
5. **压缩失败缺乏确定性兜底**：
   - `tryCompressHistory` 在压缩模型报错、超时或待压缩文本超出压缩模型自身窗口时直接返回 `null`，将未压缩的完整上下文透传给主模型，高概率直接失败。
6. **KV Prompt Cache 命中率受损**：
   - `RunContextAssembler.buildReferenceContextMessageText` 将 `<project_instructions>`、`<custom_instructions>`、`<user_pinned_memories>`、`latestSummary` 与每轮随用户最新提问动态召回的 `<user_recalled_memories>` 打包在历史消息最前方的同一条 `user` 参考消息中。由于 `<user_recalled_memories>` 每轮变化，导致其后整段历史前缀每轮均失效。

**本次设计范围**：构建覆盖**跨轮次历史压缩 + Run 内工具循环两级压缩（含 Redis 检查点） + 子智能体压缩 + 分层确定性降级 + 摘要质量与 KV Cache 布局优化 + 管理端与 SSE 可观测性**的全自动端到端压缩体系。**手动 `/compact` 命令及按钮交互不在本期范围内。**

---

## 2. 核心架构与设计决策总览

```mermaid
flowchart TD
    A["Run 启动 (RunExecutor)"] --> B["解析有效 tools 列表并计算 Schema Token"]
    B --> C{"depth == 0 ?"}

    C -- "主 Run" --> D["加载最新摘要 + 增量历史 + 记忆拆分(Pinned vs Recalled)"]
    D --> E{"总 Token > effectiveTriggerTokens ?"}
    E -- "否" --> F["组装 KV Cache 友好前缀 + 动态召回区 + 最新提问"]
    E -- "是" --> G["同步跨轮次 LLM 摘要 (对齐 user 边界 + recentBudget)"]
    G -- "成功" --> H["写入 session_context_summaries (绑定 epoch/租约)"] --> F
    G -- "失败/压缩模型超窗/无策略" --> I{"总 Token <= hardInputLimitTokens ?"}
    I -- "是" --> F
    I -- "否" --> J["分层确定性裁剪 (保底 system + 最新摘要 + 最新 user)"] --> F

    C -- "子智能体 (depth > 0)" --> K["加载执行轨迹 (优先读 Redis 检查点)"]
    F --> L["加载已落库 execution_messages (优先读 Redis 检查点)"]
    K --> M["进入 LLM + 工具循环"]
    L --> M

    M --> N{"循环内总 Token > effectiveTriggerTokens ?"}
    N -- "否 (前缀字节级稳定)" --> O["发起主模型流式请求"]
    N -- "是 (高水位触发)" --> P["Tier 1: 零成本折叠旧轮次大工具输出 (保留最近 K 轮)"]
    P --> Q{"仍 > effectiveTriggerTokens ?"}
    Q -- "否" --> O
    Q -- "是" --> R["Tier 2: Run 内 LLM 执行态摘要"]
    R -- "成功" --> S["更新内存消息 + 写入 Redis 检查点 (24h TTL)"] --> O
    R -- "失败/超窗/无策略" --> T{"总 Token <= hardInputLimitTokens ?"}
    T -- "是" --> O
    T -- "否" --> U["确定性裁剪旧执行轮次 (保持 tool_calls/tool 配对)"] --> O

    O --> V{"Run 终态 (completed/failed/cancelled) ?"}
    V -- "否 (挂起等待审批/子智能体)" --> W["保留 Redis 检查点供恢复复用"]
    V -- "是" --> X["清理 Redis 检查点 (DEL)"]
```

---

## 3. 触发阈值与 Token 预算模型

### 3.1 数据库结构变更

新增 Flyway 迁移脚本（如 `V2__add_compression_trigger_ratio.sql`），在 `llm_compression_policy_versions` 表增加 `trigger_ratio` 字段：

```sql
ALTER TABLE llm_compression_policy_versions
    ADD COLUMN trigger_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.75;

ALTER TABLE llm_compression_policy_versions
    ADD CONSTRAINT ck_compression_trigger_ratio
        CHECK (trigger_ratio > 0 AND trigger_ratio < 1);
```

同步更新 `LlmCompressionPolicyVersionEntity`，补充 `triggerRatio`（`Double`）字段及 getter/setter。

### 3.2 动态阈值与预算公式

对于任意模型（主模型或子智能体模型）的 `RuntimeModelProfile`：

1. **可用输入窗口（`usableInputWindow`）**：
   $$\text{usableInputWindow} = \max(1,\; \text{contextWindowTokens} - \min(\text{maxOutputTokens},\; \lfloor \text{contextWindowTokens} \times 0.5 \rfloor))$$
   （若 `maxOutputTokens < contextWindowTokens`，常规情况下即 `contextWindowTokens - maxOutputTokens`；增加上限保护防止异常配置导致可用窗口过小或为负。）
2. **有效触发阈值（`effectiveTriggerTokens`）**：
   $$\text{effectiveTriggerTokens} = \min(\text{policy.triggerTokens},\; \lfloor \text{usableInputWindow} \times \text{policy.triggerRatio} \rfloor)$$
   - 当未配置压缩策略（`policy == null`）时，不触发 LLM 摘要，直接以 `hardInputLimitTokens` 作为确定性兜底线。
3. **硬性输入安全上限（`hardInputLimitTokens`）**：
   $$\text{hardInputLimitTokens} = \lfloor \text{usableInputWindow} \times 0.95 \rfloor$$
   留出 5% 冗余以吸收 tokenizer 估算差异（如特殊控制 token、工具参数 JSON 序列化开销）。
4. **保留区预算（`recentBudget`）与摘要生成上限（`summaryBudget`）**：
   $$\text{recentBudget} = \min(\lfloor \text{effectiveTriggerTokens} \times \text{policy.recentRatio} \rfloor,\; \text{policy.recentTokenCap})$$
   $$\text{summaryBudget} = \min(\lfloor \text{effectiveTriggerTokens} \times \text{policy.summaryRatio} \rfloor,\; \text{policy.summaryTokenCap})$$

### 3.3 全量 Token 统计口径

调整 `RunExecutor.execute(...)` 的初始化顺序：**先调用 `toolBridge.listToolsForRun(...)` 获取有效 `tools` 列表，再传入 `contextAssembler.buildInitialMessages(...)`**。

上下文总 Token 统计必须覆盖以下全部组件（统一使用主/子模型对应的 `runtime.tokenizerEncoding()`）：
- `toolsSchemaTokens`：将 `tools` 列表序列化为紧凑 JSON 后通过 `TokenCounter.countTokens(...)` 计算（可在 Run 初始化时计算一次并缓存于执行上下文中）。
- `systemPromptTokens`：系统提示词 Token。
- `staticReferenceTokens`：静态 `<reference_context>`（含项目指令、偏好、置顶记忆、历史摘要）及 `REFERENCE_CONTEXT_ACK`（如有）。
- `historyTokens`：主对话历史消息（含 `<tool_call_index>`）。
- `recalledMemoryTokens`：本轮动态召回的 `<user_recalled_memories>`。
- `executionTokens`：当前 Run 的执行轨迹消息（`assistant(tool_calls)` 参数序列化 + `tool(result)` + `run_execution_summary`）。

---

## 4. 跨轮次历史压缩（主 Run 启动前同步写路径）

### 4.1 触发与并发一致性
- **唯一写路径**：维持在主 Run 启动前（`depth = 0`）同步执行，绑定当前 Run 的 `worker_id` 与 `execution_epoch` 租约，避免后台异步预压缩与用户连续追问并发写入 `session_context_summaries` 产生竞态。

### 4.2 基于 `recentBudget` 与 `user` 边界的切分算法
当 `totalTokens > effectiveTriggerTokens` 且 `history` 至少有可压缩的轮次时：
1. **倒序累加**：从 `history` 末尾（最新消息）向前遍历，累加每条消息的 `countMessageTokens`（含 `<tool_call_index>`）。
2. **确定候选切分点**：当累加值即将超过 `recentBudget` 时停止，记录当前索引 `splitIdx`。
3. **对齐 `user` 轮次边界**：
   - 若 `history.get(splitIdx)` 不是 `user` 角色（例如切在了 `assistant` 消息之前），向后（朝最新方向）或向前寻找最近的 `user` 消息边界，优先保证保留区以完整的 `user` 消息开头；若向后找不到完整轮次，则回退到最后一条 `user` 消息作为保留起点。
4. **保底策略**：无论单条消息有多大，**至少保留最新的一条 `user` 消息**（以及其后同轮次消息）；若 `history` 中只有 1 个 `user` 轮次且无法再切分，则跳过跨轮次压缩，交由下游降级或 Run 内机制处理。

### 4.3 压缩模型自身窗口校验与预算控制
- 调用 `compressionModelProfileId` 前，先估算 `compressionSystemPrompt + parentSummary + wrappedTranscript` 的 Token 数。
- 若超过压缩模型自身的 `usableInputWindow`：
  - **不做多轮分块递归调用**（避免高延迟与多层摘要漂移）。
  - 直接中止本次 LLM 压缩，返回未生成摘要并进入**第 7 节分层确定性失败降级路径**。
- 调用压缩模型时，将 `maxTokens` 设为 `min(summaryBudget, compRuntime.maxOutputTokens())`，确保生成摘要长度受策略约束。

---

## 5. Run 内工具循环两级压缩与 Redis 检查点（主 Run & 子智能体共用）

### 5.1 高水位触发机制（KV Cache 友好）
- 在 `RunExecutor` 的每轮 LLM 请求前检查当前上下文总 Token：
  - 若 `totalTokens <= effectiveTriggerTokens`：**不做任何修改**，保证发送给模型的消息前缀与上一轮字节级完全一致，最大化上游 Prompt Cache 命中率。
  - 若 `totalTokens > effectiveTriggerTokens`：按 **Tier 1 → Tier 2** 顺序执行高水位压缩，一次性释放足够空间，使后续多轮继续稳定命中缓存。

### 5.2 Tier 1：零 LLM 成本工具结果折叠（Micro-Compaction）
- **保护窗口**：保留最近 `K` 轮（默认 `K = 2`）完整的工具调用与返回结果，确保模型对当前正在分析的数据拥有完整视野。
- **折叠条件**：对保护窗口之前的 `tool` 角色消息，若原文长度超过阈值（例如 `> 800` 字符或 `> 300` Token）且尚未折叠，在**请求内存副本**中将其内容替换为轻量占位符（**严禁修改 PostgreSQL 中的 `execution_messages`**）：
  - **当 Run 有效工具集中包含 `get_tool_call_result` / `builtin_tool_call_result_get` 时**：
    ```text
    [工具输出已折叠 | tool=<tool_name> | tool_call_id=<id> | 原长=<N>字符]
    摘要预览: <前 400 字符>...
    如需查看完整原值，请调用 get_tool_call_result(tool_call_id="<id>")。
    ```
  - **当 Run 未挂载 `get_tool_call_result`（如特定 Eval 覆盖）时**：
    省略回查指令，并将预览截断放宽至前 600 字符，防止模型调用不存在的工具。

### 5.3 Tier 2：Run 内 LLM 执行态摘要（Mid-Run Compaction）
若 Tier 1 折叠后 `totalTokens` 仍大于 `effectiveTriggerTokens`：
1. **切分范围**：
   - 保留固定前缀（`system` + 静态 `<reference_context>` + 历史对话 + 本轮初始 `user` 提问）。
   - 保留最近 `K` 轮工具调用交互（强制保证每条保留的 `tool` 结果均有其对应的 `assistant(tool_calls)` 消息，不破坏 OpenAI `tool_call_id` 配对契约）。
   - 将中间较早的 `execution_messages`（以及既有的 `<run_execution_summary>`）拼接为待压缩执行轨迹（工具入参/出参过长时同样先做安全预览截断）。
2. **生成执行态摘要**：使用压缩模型与**Run 内执行态摘要模板**（见第 8.1 节）生成结构化摘要，最大输出受 `summaryBudget` 约束。
3. **内存替换**：将已压缩的早期执行轮次替换为一条紧凑的 `<run_execution_summary>` 上下文消息，再与保留的最近 `K` 轮执行消息拼接。

### 5.4 Redis 检查点缓存（`RunMidCompactionCheckpointStore`）

为避免 Run 因**人工工具审批**或**等待子智能体**挂起再恢复后重复调用压缩模型，引入基于 Redis 的轻量检查点组件（注入 `ObjectProvider<StringRedisTemplate>`，与 `RunStreamEpochRegistry` 一致支持无 Redis 时透明降级）：

- **Key 格式**：`athena:run:mid_compaction:{runId}`
- **TTL**：默认 `24 小时`（覆盖长耗时人工审批与子智能体挂起场景）。
- **Value（JSON）**：
  ```json
  {
    "run_id": "run_xxx",
    "execution_epoch": 3,
    "covered_through_exec_seq": 14,
    "summary_text": "...",
    "policy_version_id": "cmpol_xxx",
    "created_at": "2026-12-11T09:00:00Z"
  }
  ```
- **写入与并发保护**：
  - 每次 Tier 2 成功生成摘要后写入 Redis；仅当 `covered_through_exec_seq` 严格大于已缓存值时覆盖更新，且写入前确认当前 Worker 仍持有租约 `execution_epoch`。
  - Redis 读写异常仅记录 warn 日志，绝不阻塞或导致 Run 失败。
- **挂起恢复复用**：
  - `RunContextAssembler.appendPersistedExecutionMessages` 执行前先查询 Redis 检查点。
  - **命中**：直接注入 `<run_execution_summary>`，并仅从 `execution_messages` 加载 `sequence > covered_through_exec_seq` 的增量记录（加上 `selectCancelledCallsWithoutResult` 补齐逻辑），**零重复压缩调用**。
  - **未命中或 Redis 不可用**：透明回退至加载全量 `execution_messages`，进入循环后由高水位两级压缩自然兜底。
- **终态清理**：Run 进入 `completed`、`failed` 或 `cancelled` 终态时，best-effort 执行 `DEL` 清理检查点 Key。

---

## 6. 子智能体（Subagent）上下文压缩

1. **复用两级压缩与 Redis 检查点**：
   - `SubagentRunCoordinator` 创建子智能体 Run 时已继承 `compressionPolicyVersionId` 与 `compressionPromptVersionId`。
   - 子智能体（`depth > 0`）进入 `RunExecutor` 后，复用完全相同的 Tier 1 折叠、Tier 2 执行态摘要及 Redis 检查点，但**基于子智能体自身模型**的 `contextWindowTokens` 与 `maxOutputTokens` 计算 `effectiveTriggerTokens` 与 `hardInputLimitTokens`。
   - **严格隔离**：子智能体绝不读取或写入主会话的 `session_context_summaries`。
2. **默认工具配置**：
   - 将 `builtin_tool_call_result_get`（`get_tool_call_result`）设为子智能体默认可用内置工具（在 `SubagentService` / `AthenaToolExecutionBridge` 子智能体工具装配层默认纳入，同时允许显式覆盖禁用），使子智能体在 Tier 1 折叠后具备按 `tool_call_id` 精查工具原值的能力。

---

## 7. 分层确定性失败降级策略

当**未配置压缩策略**、**压缩模型调用失败/超时**或**待压缩文本超出压缩模型自身可用窗口**时，触发以下分层兜底：

1. **第一层（未触及硬上限）**：
   - 若 `totalTokens <= hardInputLimitTokens`（`95% * usableInputWindow`）：原样透传当前消息序列，记录结构化告警日志，不阻断主 Run。
2. **第二层（逼近或超出硬上限）**：
   - **Step A — 激进工具输出折叠**：对所有符合条件的旧工具结果执行更激进的截断（例如仅保留首 200 字符预览 + `tool_call_id` 提示）。
   - **Step B — 确定性轮次裁剪**：若仍大于 `hardInputLimitTokens`：
     - **跨轮次场景**：按 `user` 轮次边界从最老的 `history` 消息开始丢弃，**始终保底保留 `systemPrompt` + 静态 `<reference_context>`（含 `latestSummary`）+ 本轮动态记忆 + 最新一条 `user` 消息**；并在参考上下文中注入提示：“部分更早历史消息因上下文窗口限制已省略，如需核实早期细节请调用 `search_session_history`。”
     - **Run 内场景**：从最老的 `execution_messages` 轮次开始成对丢弃（严格保持 `assistant(tool_calls)` 与对应 `tool` 结果的成对完整性，不破坏协议），并注入简短省略提示（若挂载了 `get_tool_call_result` 则提示可按 `tool_call_id` 回查）。
3. **数据不变性铁律**：任何降级裁剪结果**仅作用于当前请求内存态，严禁作为摘要写入 `session_context_summaries`**。

---

## 8. 摘要质量与 KV Prompt Cache 布局优化

### 8.1 双模式结构化摘要模板

保留管理员在后台配置的 `system_prompt_versions`（`kind = 'compression'`）作为基础系统提示词，在代码层按压缩场景分别追加结构化分段要求、既有 `COMPRESSION_FACT_RETENTION_NOTICE`、`COMPRESSION_SAFETY_NOTICE` 以及目标字数/Token 预算约束：

- **跨轮次历史摘要模板（`CROSS_TURN`）**：
  要求模型按以下固定分段输出，并明确“新决定覆盖失效的旧决定、抑制滚动摘要冗余膨胀”：
  1. `## 用户目标与约束`
  2. `## 关键事实与精确标识`（人员/组织/单据/批次/工单/文件/技能标识/报错码/核算口径与数值）
  3. `## 已确认决定与产出`
  4. `## 工具调用索引`（保留关键 `tool_call_id` 与结论方向）
  5. `## 待办与未决问题`
- **Run 内执行态摘要模板（`MID_RUN`）**：
  聚焦工具执行链路状态与防重复操作：
  1. `## 当前任务目标`
  2. `## 已完成探索与关键发现`（含精确原值与对应 `tool_call_id`）
  3. `## 已执行的副作用操作`（明确已落库/已调用的写操作，避免后续重复执行）
  4. `## 待继续事项与阻塞点`

### 8.2 KV Prompt Cache 稳定前缀拆分

重构 `MemoryService.buildMemoryPromptContext(...)`（拆分为常驻记忆块 `<user_pinned_memories>` 与动态召回块 `<user_recalled_memories>`，保留兼容旧签名的重载）及 `RunContextAssembler` 的消息装配顺序：

| 顺序 | 角色 | 内容 | 缓存稳定性 |
| --- | --- | --- | --- |
| 1 | `system` | `systemPrompt`（主系统提示、当前用户、技能目录、记忆规范、安全边界） | 会话内稳定 |
| 2 | `user` | 静态 `<reference_context>`：`<project_instructions>` + `<custom_instructions>` + `<user_pinned_memories>` + `<conversation_summary>` | 未触发跨轮次压缩前**字节级稳定** |
| 3 | `assistant` | `REFERENCE_CONTEXT_ACK`（历史首条非 `assistant` 时） | 未触发压缩前**字节级稳定** |
| 4 | `user/assistant...` | 除最新 `user` 提问外的既往 `history` 消息 | 跨轮次单调追加，**完整命中 KV Cache** |
| 5 | `user`（或边界块） | 本轮动态 `<reference_context><user_recalled_memories>...</user_recalled_memories></reference_context>` | 仅本轮变化，置于尾部前缀之后 |
| 6 | `user/assistant/tool...` | 最新一条 `user` 消息 + 当前 Run 的 `execution_messages` | 本轮活跃增量区 |

---

## 9. API、管理端 UI、SSE 协议与可观测性

### 9.1 管理端配置与 API
- **后端 DTO & 服务**：
  - `LlmModels.CompressionPolicyRequest` 与 `CompressionPolicyResponse` 新增 `triggerRatio`（JSON 字段名 `trigger_ratio`，默认值 `0.75`，校验范围 `(0.0, 1.0)`）。
  - `ModelProfileService.setCompressionPolicy` 校验并持久化 `triggerRatio`。
- **管理端前端**：
  - 更新 `frontend/src/features/admin/modelLlm.ts`、`ModelProfileDialogs.tsx`、`AdminModelsPage.tsx` 及 OpenAPI 类型定义：
    - 策略表单新增「触发比例（Trigger Ratio）」输入框（默认 `0.75`，校验 `0 < x < 1`）。
    - 预算说明文案明确展示：`有效触发阈值 = min(触发 Token, 可用输入窗口 × 触发比例)`，以及基于有效触发阈值计算的 `recentBudget` 与 `summaryBudget`。

### 9.2 聊天页 SSE 协议与轻量进度提示
- **后端事件**：在 `RunStreamProtocol` 与 `RunEventPublisher` 新增轻量事件（仅在**跨轮次 LLM 摘要**或 **Run 内 Tier 2 LLM 摘要**执行时推送；毫秒级的 Tier 1 零成本折叠不推送加载态，避免 UI 闪烁）：
  - `context_compression_started`：`{ "scope": "cross_turn" | "mid_run", "tier": "llm_summary", "tokens_before": 52000, "effective_trigger": 48000 }`
  - `context_compression_completed`：`{ "scope": "cross_turn" | "mid_run", "tier": "llm_summary" | "deterministic_fallback", "tokens_before": 52000, "tokens_after": 14500, "duration_ms": 1820, "fallback_used": false }`
- **前端展示**：更新 `frontend/src/features/chat/sseParsers.ts` 与执行进度展示组件（如 `ExecutionProgressAccordion.tsx`），在压缩进行时展示「正在整理上下文…」，完成后轻量显示「已压缩上下文（耗时 / 压缩前→后 Token）」或降级标记。

### 9.3 结构化观测日志与用量隔离
- **结构化日志**：每次评估触发压缩（含 Tier 1、Tier 2、跨轮次及降级）输出统一日志 `context_compression_event`，包含：
  `run_id`, `session_id`, `depth`, `scope`, `tier`, `tokens_before`, `tokens_after`, `effective_trigger`, `hard_limit`, `duration_ms`, `fallback_used`, `redis_checkpoint_hit`, `comp_prompt_tokens`, `comp_completion_tokens`。
- **用量统计隔离**：调用压缩模型产生的 `prompt_tokens` 与 `completion_tokens` 仅记录在结构化日志与观测指标中，**不混入主 Run 的 `run.usage` 统计**。

---

## 10. 分阶段实施路径与测试验证计划

### 10.1 实施阶段
1. **Phase 1 — 策略模型、预算体系与跨轮次压缩升级**
   - 新增 Flyway 迁移 `V2__add_compression_trigger_ratio.sql` 与实体/DTO/Service 改造。
   - 重构 `MemoryService` 拆分 Pinned 与 Recalled 记忆；重构 `RunContextAssembler` 实现 KV Cache 前缀拆分、全量 Token 计算（含 `tools` Schema）、`recentBudget` + `user` 边界切分、结构化跨轮次模板与分层确定性降级。
2. **Phase 2 — Run 内两级压缩、Redis 检查点与子智能体集成**
   - 实现 `RunMidCompactionCheckpointStore`（基于 `StringRedisTemplate` 的检查点读写与终态清理）。
   - 在 `RunExecutor` 接入高水位 Tier 1 折叠、Tier 2 执行态摘要及循环内确定性兜底。
   - 为子智能体默认挂载 `get_tool_call_result` 并验证子智能体按自身模型窗口运行两级压缩。
3. **Phase 3 — 管理端 UI、SSE 进度推送与端到端联调**
   - 补齐管理端 `trigger_ratio` 表单与预算展示。
   - 接入 `context_compression_started` / `context_compression_completed` SSE 事件与聊天页执行进度展示。

### 10.2 核心测试验证矩阵

| 模块 | 测试重点 |
| --- | --- |
| `ModelProfileServiceTest` | `trigger_ratio` 默认值、边界校验 `(0, 1)`、持久化与版本读取 |
| `RunContextAssemblerTest` | `effectiveTriggerTokens` 动态取小；`tools` Schema 计入预算；`recentBudget` + `user` 边界切分（含最新超大单条保底）；KV Cache 前缀字节级稳定与动态记忆后置；压缩模型超窗/报错时的分层降级且不写脏摘要 |
| `RunExecutorTest` | 高水位未达阈值时不改写消息；Tier 1 保留最近 K 轮、正确折叠旧大结果（含无 `get_tool_call_result` 时的文案适配）；Tier 2 触发执行态摘要与 Redis 检查点写入；审批/子智能体挂起恢复命中 Redis 检查点免重复压缩；Redis 故障透明降级；压缩用量不污染 `run.usage` |
| `SubagentRunCoordinatorTest` | 子智能体按自身模型窗口独立触发两级压缩、不读写 `session_context_summaries`、默认可用 `get_tool_call_result` |
| 前端单测 (`adminModels.test.tsx`, `sseParsers.test.ts`) | 管理端 `trigger_ratio` 校验与提交；SSE `context_compression_*` 事件解析与进度渲染 |
