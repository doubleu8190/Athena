# 上下文压缩算法 v2 技术设计方案（精简版）

状态：待审阅确认（设计阶段，未修改业务代码与数据库迁移脚本）。

---

## 1. 背景与现有实现缺口

对照高稳定性、高准确率、低幻觉率与前缀缓存稳定目标，当前实现（[RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java)、[RunContextCompressionSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextCompressionSupport.java)、[MidRunContextCompactor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java)、[ContextBudgetCalculator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ContextBudgetCalculator.java)、[SessionHistoryRecallService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/SessionHistoryRecallService.java)）存在 7 项缺口：

1. **多代递归摘要信息漂移**：跨轮次与 Run 内均将既有摘要与新消息合并重写，无结构化隔离与代码侧核验，导致精确标识、数值口径与被覆盖决策出现改写或遗漏。
2. **Microcompact 占位符导致信息断层**：Run 内先将旧工具输出替换为占位符，随后触发 Autocompact 时压缩模型只能读取占位符。
3. **超压缩模型窗口直接跳过摘要**：`exceedsCompressionWindow` 返回 `true` 后放弃摘要并回退按轮次丢弃历史。
4. **LLM 压缩后仍超硬上限缺少兜底**：`compressedByLlm=true` 或 `outcome.succeeded()=true` 时不再执行硬上限裁剪，总 Token 仍可能超过 `hardInputLimitTokens`。
5. **`recentBudgetTokens` 未实际启用**：跨轮次仅保留最新一条 `user` 消息，其余全部压入摘要。
6. **工具输出固定位置截断与回查能力受限**：超过 `4,000` 字符采用固定首尾截断，未识别 JSON/表格/日志边界；回查工具不支持 `seq` 区间展开与工具结果内关键词检索。
7. **瞬态动态召回记忆插槽破坏 KV Prompt Cache**：每轮在最新 `user` 提问前临时插入 `<user_recalled_memories> + assistant ACK`，下一轮迁移位置导致上一轮提问与回复发生前缀缓存失效。

---

## 2. 核心算法架构

v2 算法统一覆盖**跨轮次对话历史**、**Run 内主执行轨迹**与**子智能体执行轨迹**，业务语义抽取由压缩模型统一承担，代码侧不编写业务正则或领域词典：

1. **L0 / L1 不可变分块（Episode Chunks）**
   - **L0 叶分块**：按完整轮次将滑出近期窗口的历史切分为有界分块，单块仅调用一次压缩模型，写入后内容不可变，记录 `[start_seq, end_seq]`（跨轮次）或 `[start_round, end_round]`（Run 内）。
   - **L1 阶段分块**：活跃分块 Token 超出 `summaryBudgetTokens` 时，将最早相邻的 L0 分块折叠为 1 个 L1 阶段分块，保留 `child_episode_ids`、`start_seq..end_seq` 及合并后的协议级工具调用索引。
2. **结构化工作状态账本（Working State Ledger）**
   - **LLM Patch 维护区（单数组多类型）**：通过 `kind` 枚举统一承载 `goal`（目标）、`constraint`（约束）、`decision`（决策，含 `supersedes_id`）、`todo`（待办）与 `gate`（合规门禁与阻断条件，由压缩模型按语义识别）。
   - **代码侧确定性写入区（`side_effects`）**：直接读取 `RunToolCallEntity` 的 `protocol_tool_call_id`、`function_name`、`status`、`error_code`、`ApprovalDecision`、副作用级别与幂等键生成，防止正式签发 Offer、发起背调、需求冻结或校招批量签发 Offer 等不可逆操作重复提交。
3. **协议级工具调用索引（Protocol Tool Index）**：直接聚合 `RunToolCallEntity` 协议元数据并附挂于分块 `payload_json`，供按需回查。
4. **角色与子智能体隔离边界**：主 Run（`recruiter`、`hiring_manager`、`approver`）与受限角色子智能体（如 `interviewer` 面评互盲/脱敏简历子智能体）压缩状态严格隔离，禁止受限子智能体读取或继承父会话 Ledger 或 Episodes。

```mermaid
flowchart TD
    A["上下文装配 / Run 轮次检查"] --> B["计算 BudgetSpec（Trigger / Target / HardLimit / Recent）"]
    B --> C{"totalTokens > effectiveTriggerTokens ?"}
    C -- "否（无需压缩）" --> D["按严格 Append-Only 4 段顺序组装消息"]
    C -- "是" --> E["确定近期原文保留边界（Cross-Turn 按 recentBudgetTokens / Mid-Run 保留最近 2 轮）"]
    E --> F["直读 DB 原始消息与原始工具结果，按完整轮次有界切分"]
    F --> G["聚合协议工具索引 + PII 预脱敏 + 调用压缩模型（Strict json_schema, temp=0）"]
    G --> H["逐字引文子串与结构边界核验（4 项通用规则）"]
    H -- "通过或剔除局部违规项修复" --> I["合并 Ledger Patch + 写入 L0 分块"]
    H -- "伪造引用 / 非原文子串 / 跨行串值" --> J["定向纠正重试（最多 1 次）"]
    J -- "重试通过" --> I
    J -- "仍失败或调用异常" --> K["回退生成确定性抽取式 L0 分块（零 LLM 幻觉）"]
    K --> I
    I --> L{"活跃分块 Token > summaryBudgetTokens ?"}
    L -- "是" --> M["将最早相邻 L0 分块折叠为 L1 分块（含核验与抽取式回退）"]
    L -- "否" --> N{"totalTokens <= effectiveTargetTokens ?"}
    M --> N
    N -- "否且仍有可滑出历史" --> F
    N -- "是或已无可压缩历史" --> O["统一后置硬上限守卫（<= hardInputLimitTokens）"]
    O --> D
```

---

## 3. 预算模型、双水位迟滞与 Append-Only 前缀缓存

### 3.1 预算公式（基于 `ContextBudgetCalculator`）

1. **可用输入窗口**：$\text{usableInputWindow} = \max\left(1,\; \text{contextWindowTokens} - \min\left(\text{maxOutputTokens},\; \left\lfloor \frac{\text{contextWindowTokens}}{2} \right\rfloor\right)\right)$
2. **触发水位**：$\text{effectiveTriggerTokens} = \min\left(\text{policy.triggerTokens},\; \left\lfloor \text{usableInputWindow} \times \text{policy.triggerRatio} \right\rfloor\right)$（`trigger_ratio` 默认 `0.75`）
3. **目标回落水位**：$\text{effectiveTargetTokens} = \max\left(1,\; \min\left(\left\lfloor \text{effectiveTriggerTokens} \times \frac{\text{targetRatio}}{\text{triggerRatio}} \right\rfloor,\; \left\lfloor \text{usableInputWindow} \times \text{targetRatio} \right\rfloor,\; \text{effectiveTriggerTokens} - 1\right)\right)$（`target_ratio` 默认 `0.55`，约束 $0 < \text{targetRatio} < \text{triggerRatio} < 1$）。仅当 $\text{totalTokens} > \text{effectiveTriggerTokens}$ 时触发压缩，并持续滑出早期完整轮次直至 $\text{totalTokens} \le \text{effectiveTargetTokens}$。
4. **硬上限与预算**：$\text{hardInputLimitTokens} = \max(1, \lfloor \text{usableInputWindow} \times 0.95 \rfloor)$；`recentBudgetTokens` 与 `summaryBudgetTokens` 沿用既有比例与上限公式。

### 3.2 跨轮次与 Run 内原文保留及 Append-Only 装配

- **跨轮次（Run 启动前同步执行）**：按 `user` 边界划分完整轮次，无条件保留最新 1 轮，从倒数第二轮向前在 `recentBudgetTokens` 内保留尽可能多的完整轮次；未满足回落水位时允许继续滑出非最新轮次。
- **Run 内（主 Run 与子智能体）**：保留最近 `2` 轮完整工具轨迹；触发压缩时按 `protocol_tool_call_id` 直读内存原始映射或数据库 `execution_messages` 原始工具结果（仅经结构感知截断，跳过 Microcompact 占位符）。
- **KV Prompt Cache 严格 Append-Only 4 段结构**（取消每轮瞬态 `<user_recalled_memories>` 插槽）：
  1. `system`：系统提示词、安全边界、工具规范（引导主模型按需主动调用 `memory_search` 获取跨会话长期记忆）；
  2. 静态参考上下文 `user` + `assistant` ACK：项目指令、个人偏好、`<user_pinned_memories>`（按压缩周期或会话基线冻结）、`<working_state_ledger>`、`<context_episodes>`；
  3. 近期完整对话原文（严格 Append-Only）；
  4. 最新 `user` 提问及当前 Run 执行轨迹（按需调用的 `memory_search` 结果自然追加在轨迹尾部）。

---

## 4. 统一 Strict `json_schema` 协议与确定性渲染

### 4.1 协议扩展与统一 Schema（`context_episode_v2`）

在 `OpenAiStreamingClient.ChatCompletionRequest` 与 `OpenAiStreamSupport.buildParams`（经由 `applyStreamAndToolOptions`）增加原生 Strict `json_schema` 支持，所有压缩请求固定 `temperature = 0.0`、`top_p = null`、`tools = null`。L0 生成与 L0 -> L1 折叠共用同一套 `context_episode_v2` Schema（L0 -> L1 折叠时提示输出 `ledger_patches: []`，代码侧忽略该字段，且要求 `verbatim_spans` 精确沿用子 L0 已核验引文）：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["summary", "facts", "ledger_patches", "evidence_refs"],
  "properties": {
    "summary": { "type": "string" },
    "facts": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["fact", "subject", "scope_hint", "evidence_ref", "verbatim_spans"],
        "properties": {
          "fact": { "type": "string" },
          "subject": { "type": ["string", "null"] },
          "scope_hint": { "type": ["string", "null"] },
          "evidence_ref": { "type": "string" },
          "verbatim_spans": { "type": "array", "items": { "type": "string" } }
        }
      }
    },
    "ledger_patches": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["kind", "op", "id", "subject", "text", "status", "supersedes_id", "evidence_ref", "verbatim_spans"],
        "properties": {
          "kind": { "type": "string", "enum": ["goal", "constraint", "decision", "todo", "gate"] },
          "op": { "type": "string", "enum": ["upsert", "supersede", "close"] },
          "id": { "type": "string" },
          "subject": { "type": ["string", "null"] },
          "text": { "type": "string" },
          "status": { "type": "string", "enum": ["active", "blocked", "pending", "done", "superseded"] },
          "supersedes_id": { "type": ["string", "null"] },
          "evidence_ref": { "type": "string" },
          "verbatim_spans": { "type": "array", "items": { "type": "string" } }
        }
      }
    },
    "evidence_refs": {
      "type": "array",
      "items": { "type": "string" },
      "description": "格式为 msg_seq:<seq>、exec_seq:<seq>、round:<n> 或 tool_call_id:<id>"
    }
  }
}
```

### 4.2 确定性渲染模板

代码侧按固定模板将 Ledger 与活跃分块渲染至 `<reference_context>` 或 `<run_execution_summary>`：

```xml
<working_state_ledger covered_through_seq="42">
[已执行/被拒写操作台账（协议记录）]
- (tool_call_id:call_bg_09 | ats_trigger_background_check | status=completed | idempotency=bg_cand_108)
- (tool_call_id:call_offer_02 | ats_issue_offer | status=cancelled | approval=rejected)
[合规门禁状态]
- [blocked] CAND-108: 背调结论为红灯，禁止签发 Offer [原文: "CAND-108", "背调结论：红灯"] [证据: tool_call_id:call_bg_09]
- [pending] CAND-205: 书面授权已签署；Offer 月薪超出 P7 带宽上限，待 HRD 审批 [原文: "CAND-205", "书面授权：已签署", "超出带宽上限"] [证据: tool_call_id:call_cand_205]
[目标 / 约束 / 有效决策 / 待办]
- (decision | dec_2, 覆盖 dec_1) CAND-205 定薪调整为 Offer v2：月薪 38000 × 15 + 签约奖金 30000 [原文: "CAND-205", "Offer v2", "38000", "30000"] [证据: msg_seq:28]
</working_state_ledger>

<context_episodes>
[L1 阶段分块 | seq:1..24 | 子块: ctxep_1,ctxep_2]
摘要：...
- [主体: CAND-205 | 口径: REQ-2026-RD01/Offer-v2] 终面通过并进入定薪审批 [原文: "CAND-205", "REQ-2026-RD01", "Strong Hire"] [证据: tool_call_id:call_001]
协议工具调用索引：tool_call_id: call_001 (ats_get_candidate_detail, completed)
</context_episodes>
```

---

## 5. 防幻觉逐字引文核验、PII 脱敏与兜底守卫

### 5.1 四项通用逐字引文核验规则（`VerbatimSpanVerifier`）

1. **Schema 与引用关系合法性**：必填字段与枚举合法；`supersede` 的 `supersedes_id` 存在于既有账本或当前批次且无环；每条 `fact` 与 `ledger_patch` 含 1 至 3 条非空 `verbatim_spans`。
2. **证据指针白名单校验**：`evidence_ref` 存在于合法定位白名单（L0 取自当前分块输入指针；L1 取自子 L0 合法 `evidence_ref` 并集），不存在则判定为伪造引用并剔除。
3. **原文逐字子串匹配校验**：对 `verbatim_spans` 与来源原始文本做空白折算与全角/半角引号规范化后，L0 校验每段引文均为该 `evidence_ref` 对应文本的真实连续子串；L1 校验每段引文属于子 L0 已核验 `verbatim_spans` 集合。
4. **结构边界同记录共现校验**：来源为 JSON 数组或表格（Markdown/CSV/TSV）时，同一条目的全部 `verbatim_spans` 必须落在同一个 JSON 数组元素对象或同一表格行内；纯文本则落在 400 字符窗口内，确定性拦截跨候选人串值。

```mermaid
stateDiagram-v2
    [*] --> GENERATED: 压缩模型返回 Strict JSON
    [*] --> FALLBACK_EXTRACTIVE: 首次调用超时/异常
    GENERATED --> VERIFIED: 4 项规则全部通过
    GENERATED --> REPAIRED: 剔除局部违规条目后剩余结构完整
    GENERATED --> TARGETED_RETRY: 伪造引用、非原文子串或跨行跨对象串值
    TARGETED_RETRY --> VERIFIED: 携带不匹配 span 重试 1 次后通过
    TARGETED_RETRY --> REPAIRED: 重试 1 次后经局部剔除修复
    TARGETED_RETRY --> FALLBACK_EXTRACTIVE: 重试失败或调用异常
    VERIFIED --> [*]: 写入 L0/L1 分块与 Ledger
    REPAIRED --> [*]: 写入 L0/L1 分块与 Ledger（repaired）
    FALLBACK_EXTRACTIVE --> [*]: 确定性抽取式分块（每轮首尾句 + 协议工具索引）
```

### 5.2 PII 预脱敏与自适应分块 / 硬上限守卫

- **先脱敏、再压缩与核验**：`ToolOutputIngressSupport` 对 18 位身份证号、银行卡号、11 位手机号、个人邮箱执行通用格式掩码（如 `138****1234`），将脱敏文本同时作为压缩模型输入与 `VerbatimSpanVerifier` 校验基准，实现零特判自洽且高敏感 PII 不落库摘要表。
- **自适应有界分块**：单块上限 $\text{chunkMaxInputTokens} = \min(\text{compressionChunkMaxInputTokens}, \lfloor \text{compUsableWindow} \times 0.60 \rfloor)$，按完整轮次分组顺序处理；单轮超限先做结构感知截断再入块，消除超窗跳过。
- **L0 -> L1 两级折叠**：活跃 L0 数量 $\ge \text{episodeFoldBatchSize}$（默认 `4`）且总摘要超 `summaryBudgetTokens` 时，折叠最早相邻 `episodeFoldBatchSize` 个 L0 为 L1，原 L0 通过 `folded_into_episode_id` 保留溯源。
- **统一后置硬上限守卫**：提交主模型前强制保证 $\text{totalTokens} \le \text{hardInputLimitTokens}$，按序执行：Level 1 强制折叠 L0->L1 -> Level 2 缩减近期保留轮次（至少保留最新 1 轮） -> Level 3 卸载最老分块正文仅留 `[id | seq:start..end]` -> Level 4 对超限工具结果执行占位符清理或安全截断。

---

## 6. 工具输出结构感知截断与回查工具升级

1. **格式探测与截断优先级（`ToolOutputIngressSupport`）**：超过 `maxToolResultContextChars`（默认 `4,000`）时保证 UTF-16 代理对安全，按序探测：
   - **JSON 对象/数组**：数组保留总条数、前 `N` 与最后 `1` 条，附带省略行主键清单（`candidate_id`、`requisition_id`、`interview_id`、`offer_id`、`id`）及禁止基于截断样本直接估算提示；对象保留顶层键、状态字段及预览。
   - **表格（Markdown/CSV/TSV）**：保留表头、总行数、首尾行、省略行首列主键清单及禁止直接统计提示。
   - **日志与堆栈**：保留首 15 行、`ERROR`/`Exception`/`Traceback`/`Caused by` 聚焦行（前后各 2 行）与尾 15 行。
   - **普通文本**：按换行符边界首尾截断并附带 `get_tool_call_result` 提示。
2. **沙箱文件外置**：超阈值结构化列表且会话启用沙箱时，同步落盘只读 `session_files` 并返回路径与列名 Schema，引导模型通过 Python 脚本精确统计（批量筛选、校招群面汇总、漏斗转化率、Time-to-Fill、渠道 ROI、面试官 SLA）。
3. **回查工具扩展**：`search_session_history` 新增 `start_seq` / `end_seq` 按序展开原始消息，按 `query` 搜索时联合匹配 `session_context_episodes.payload_json`；`get_tool_call_result` 新增 `query` 参数在原始入参或结果中返回最多 20 个关键词命中片段（前后各 2 行上下文）。

---

## 7. 数据库 DDL、快照与配置

### 7.1 Flyway 迁移（`V2__context_compression_v2.sql`）

1. **`llm_compression_policy_versions`**：新增 `target_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.55`，回填存量行 `LEAST(0.55, trigger_ratio * 0.75)`，添加 `CHECK (target_ratio > 0 AND target_ratio < trigger_ratio)`。
2. **`session_context_episodes`**：保留 `id`、`session_id`、`owner_id`、`level (0/1)`、`start_seq`、`end_seq`、`child_episode_ids (JSONB)`、`payload_json (JSONB，含 summary/facts/tool_index)`、`token_count`、`verification_status`、`folded_into_episode_id`、`run_id`、`created_at`；约束 `CHECK (level IN (0, 1))`、`CHECK (start_seq > 0 AND end_seq >= start_seq)`、`CHECK (token_count >= 0)`、`UNIQUE (id, session_id)`；索引 `(session_id, level, start_seq, end_seq)` 与 `GIN (payload_json)`。
3. **`session_context_ledgers`**：保留 `id`、`session_id`、`owner_id`、`covered_through_sequence`、`parent_ledger_id`、`ledger_json (JSONB)`、`active_episode_ids (JSONB)`、`token_count`、`run_id`、`idempotency_key`、`policy_version_id`、`created_at`；约束 `CHECK (covered_through_sequence > 0)`、`CHECK (token_count >= 0)`、`UNIQUE (id, session_id)`、`UNIQUE (run_id, idempotency_key)`；索引 `(session_id, covered_through_sequence DESC, created_at DESC)`。
4. **旧表替换**：移除 `session_context_summaries` 及旧实体/Mapper，更新 [DatabaseMaintenanceMapper.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java) 按外键顺序清理新表。

### 7.2 Redis 快照与配置

- **`RunContextSnapshotStore`**：升级 `SCHEMA_VERSION = 2`，新增可选 `MidRunCompressionState midRunState` 支持挂起恢复。
- **管理端（仅暴露 `target_ratio`）**：涉及 `LlmCompressionPolicyVersionEntity`、`LlmModels`、`LlmModelValidator`、`ModelProfileService` 及前端 `schema.d.ts`、`modelLlm.ts`、`ModelProfileDialogs.tsx`、`AdminModelsPage.tsx`。
- **`LlmProperties`（5 项后端配置）**：`defaultTargetRatio = 0.55`、`compressionChunkMaxInputTokens = 16000`、`episodeFoldBatchSize = 4`、`maxToolResultContextChars = 4000`、`piiMaskingEnabled = true`。

---

## 8. 模块划分与分阶段实施路线

### 8.1 核心组件（遵循 `ArchitectureGuardrailTest` 无循环依赖约束）

- `com.athena.llm.client`：`OpenAiStreamingClient` / `OpenAiStreamSupport` 增加 Strict `json_schema` 支持。
- `com.athena.run.worker.compression`（4 个核心组件）：
  1. `CompressionModels`：Record 定义、统一 Strict JSON Schema、确定性 `Ledger` 归并及渲染器；
  2. `ToolOutputIngressSupport`：结构感知截断、沙箱只读文件外置与通用 PII 掩码；
  3. `VerbatimSpanVerifier`：4 项通用逐字引文与结构边界核验、局部剔除修复及确定性抽取式回退；
  4. `ContextEpisodeEngine`：自适应有界分块、协议工具索引聚合、L0/L1 折叠及后置硬上限守卫。
- `com.athena.run.worker` & `com.athena.run.service`：`ContextBudgetCalculator`、`RunPromptContextSupport`（移除瞬态 `<user_recalled_memories>` 插槽并稳定 `<user_pinned_memories>`）、`RunContextCompressionSupport`、`MidRunContextCompactor`、`SessionHistoryRecallService`、`RunContextSnapshotStore`。

### 8.2 三阶段实施路线

1. **阶段 1（协议、存储与入口基础）**：Strict `json_schema` 协议、Flyway `V2` 迁移、实体/Mapper、`DatabaseMaintenanceMapper`、`LlmProperties`、`target_ratio` 前后端改造与 `ToolOutputIngressSupport`。
2. **阶段 2（核心引擎与全链路接入）**：`CompressionModels`、`VerbatimSpanVerifier`、`ContextEpisodeEngine`、Append-Only KV 前缀与 `RunContextCompressionSupport` / `MidRunContextCompactor` / `RunContextSnapshotStore` / 回查工具扩展。
3. **阶段 3（无 Mock 集成测试与招聘专项对抗评测）**：真实 PostgreSQL + 本地 `LocalHttpTestServer` 全量验收。

---

## 9. 验收标准与量化评测指标（无 Mock 集成测试）

使用真实 PostgreSQL 与本地 `LocalHttpTestServer` 覆盖基础矩阵（Strict `json_schema` 状态机、双水位与 Append-Only 前缀、自适应分块与 L0->L1 折叠、Mid-Run 直读原始输出与挂起恢复、回查工具与 `target_ratio` 校验）及 4 类招聘领域专项对抗评测（基于 `hr_ats` 与 `enterprise_recruitment`）：
1. **多候选人混排防串值**：同岗位多名候选人面评、期望薪资、定级与背调灯色多轮压缩与跨行篡改拦截；
2. **Offer 多版本与排期修订**：Offer v1 -> Counter-offer v2 与面试改期覆盖；
3. **招聘合规门禁与拒批防重**：无授权拦截背调、背调红灯、超带宽审批驳回或拒绝 `ats_issue_offer` 后追问不重复签发；
4. **批量候选人列表完整性与沙箱统计**：超 `4,000` 字符名单含全量 `candidate_id` 并落盘沙箱文件计算漏斗转化率，同时校验候选人 PII 零明文泄露。

| 指标名称 | 定义 | 验收目标 |
| :--- | :--- | :--- |
| 协议工具调用召回率 | 压缩后分块索引中保留的 `tool_call_id`、工具名、状态与错误码占比 | 100% |
| 主体-属性绑定准确率 | 多候选人混排压缩后，候选人与对应薪资、定级、面评及背调状态的正确绑定占比 | 100% |
| 负向极性与门禁保真率 | 背调红灯、未授权、HC 冻结、审批驳回等阻断状态在摘要与账本中的保留率 | 100% |
| 伪造引用与篡改拦截率 | 核验器识别并拦截虚构 `seq`/`tool_call_id`、篡改数值或跨行串值的比例 | 100% |
| 摘要 PII 明文泄露率 | 身份证、银行卡、手机号、个人邮箱在持久化摘要与索引中出现明文的占比 | 0% |
| 未压缩前缀 Append-Only 稳定性 | 未触发压缩的连续轮次间，历史前缀字节级保持一致（无瞬态消息插拔）的轮次占比 | 100% |
| 硬上限违约率 / 超窗跳过率 | `totalTokens > hardInputLimitTokens` 占比 / 因超压缩模型窗口放弃压缩占比 | 0% / 0% |
| 决策覆盖一致性 / 双水位抖动率 | 账本仅保留 `active` 最新决策比例 / 单轮增量未超阈值差时连续触发压缩比率 | 100% / 0% |
