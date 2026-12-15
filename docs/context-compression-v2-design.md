# 上下文压缩算法 v2 技术设计方案

状态：待审阅确认（设计阶段，未修改业务代码与数据库迁移脚本）。

---

## 1. 背景与现有实现缺口

当前仓库上下文压缩实现位于以下核心组件与设计文档中：
- 设计说明：[context-compression-optimization-plan.md](file:///Users/xqy/Documents/code/athena/docs/context-compression-optimization-plan.md)
- 跨轮次装配与压缩：[RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java)、[RunContextCompressionSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextCompressionSupport.java)、[RunContextTranscriptSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextTranscriptSupport.java)
- Run 内压缩与入口截断：[MidRunContextCompactor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java)
- 预算计算：[ContextBudgetCalculator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ContextBudgetCalculator.java)
- 历史回查与快照：[SessionHistoryRecallService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/SessionHistoryRecallService.java)、[RunContextSnapshotStore.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunContextSnapshotStore.java)

对照高稳定性、高准确率、低幻觉率与前缀缓存稳定目标，现有实现存在以下 7 项具体缺口：

1. **多代递归自由文本摘要导致信息漂移**
   `RunContextCompressionSupport.tryCompressHistory` 与 `MidRunContextCompactor.runAutocompactStep` 将既有摘要文本与新增消息拼接后整段重写。多轮累积后，早期精确标识、数值口径与被覆盖的旧决定缺少结构化隔离，摘要模型输出无代码侧核验，容易产生改写、遗漏或前后矛盾。
2. **Microcompact 清理后触发 Autocompact 产生信息断层**
   `MidRunContextCompactor.compactIfNeeded` 先执行 `runMicrocompactStep` 将早于最近 2 轮的工具结果原地替换为 `[旧工具输出已清理 | tool_call_id=...]`，若清理后仍高于触发阈值再执行 `runAutocompactStep`，此时摘要模型输入的是已被替换的占位符，无法提取早先工具返回的真实结论与关键数据。
3. **待压缩文本超出压缩模型窗口时直接跳过摘要**
   `RunContextCompressionSupport.exceedsCompressionWindow` 在 `compInputTokens > compUsableWindow` 时返回 `true`，导致 `tryCompressHistory` 返回 `null`（`summarizeMidRunTrajectory` 返回 `Optional.empty()`），放弃摘要生成并回退至按轮次丢弃历史，长历史或长轨迹场景下会丢失整段上下文。
4. **LLM 压缩后仍超过硬上限时缺少兜底守卫**
   `RunContextCompressionSupport.applyDeterministicFallbackIfNeeded` 在 `state.compressedByLlm() == true` 时直接返回；`MidRunContextCompactor.compactIfNeeded` 在 `outcome.succeeded() == true` 时直接返回，即使压缩后总 Token 仍大于 `hardInputLimitTokens`，也不会继续执行硬上限裁剪，存在主模型请求超窗失败风险。
5. **近期原文保留预算 `recentBudgetTokens` 未实际启用**
   `ContextBudgetCalculator.computeBudget` 已计算 `recentBudgetTokens`，但跨轮次压缩 `findLatestUserIndex` 仅保留最新一条 `user` 消息，其余全部压入摘要，近期多轮连贯语境在触发压缩瞬间全部失去原文。
6. **工具输出固定位置截断与回查能力受限**
   `MidRunContextCompactor.truncateToolResultForContext` 对超过 `4,000` 字符的输出固定截取首 `2,500` + 尾 `1,000` 字符，未识别 JSON、表格或日志堆栈边界；`SessionHistoryRecallService` 仅支持子串搜索与按字符偏移分片读取，无法按摘要中的 `seq` 区间展开原文，也无法在单个大工具结果内部按关键词检索。
7. **瞬态动态召回记忆插槽破坏跨轮次 KV Prompt Cache**
   `RunContextCompressionSupport.assembleMainChatMessages` 每轮在最新 `user` 提问前临时插入 `<user_recalled_memories> + assistant ACK`。进入下一轮时，上一轮前的该组瞬态消息被移除并迁移至新一轮提问前，导致上一轮提问与回复在下一轮发生前缀缓存失效并触发重复预填充。

---

## 2. 核心算法架构（Hybrid：不可变分块 + 结构化工作状态账本 + 协议级工具调用索引）

v2 算法统一覆盖**跨轮次对话历史**、**Run 内主执行轨迹**与**子智能体执行轨迹**，采用三大核心组件协同工作，业务语义抽取由压缩模型统一承担，代码侧不编写任何业务正则或领域词典：

1. **L0 / L1 不可变分块（Episode Chunks）**
   - **L0 叶分块**：将滑出近期原文窗口的历史按完整轮次切分为有界分块。每个 L0 分块只调用一次压缩模型生成结构化摘要，写入后内容不可变，避免多代递归重写导致的语义漂移。每个分块显式记录覆盖边界 `[start_seq, end_seq]`（跨轮次）或 `[start_round, end_round]`（Run 内）。
   - **L1 阶段分块**：当活跃 L0 分块总数或总 Token 超出摘要预算上限时，将最早相邻的若干 L0 分块折叠归并为 1 个 L1 阶段分块，保留子块 ID 列表、`start_seq..end_seq` 边界及合并后的协议级工具调用索引，原 L0 标记为已折叠。
2. **结构化工作状态账本（Working State Ledger）**
   - 维护会话或 Run 的当前工作状态，包含 6 个强类型分区：
     - **LLM Patch 维护区（5 个，均受逐字引文核验约束）**：`goals`（目标）、`constraints`（约束）、`decisions`（决策，显式区分 `active` 与 `superseded` 及 `supersedes_id`）、`todos`（待办，显式区分 `open`、`done`、`cancelled`）、`compliance_gates`（合规门禁与阻断条件，由压缩模型按语义识别，适配任意业务域与自然语言表述）。业务事实统一沉淀在各分块 `key_facts` 中。
     - **代码侧确定性写入区（1 个，直接读取协议字段，零文本解析）**：`side_effects`（已提交/被拒/失败的外部写操作台账，直接由 `RunToolCallEntity` 的 `protocol_tool_call_id`、`function_name`、`status`、`error_code`、`ApprovalDecision`、副作用级别与幂等键生成，防止正式签发 Offer、发起第三方背调、冻结招聘需求或校招批量签发 Offer 等不可逆操作重复提交）。
   - 每次生成新 L0 分块时，压缩模型输出对前 5 个分区的增量 Patch（`add` / `supersede` / `update`），由代码侧确定性归并器合入当前账本快照，同时代码侧确定性刷新 `side_effects`。
3. **协议级工具调用索引（Protocol Tool Index）**
   - 直接读取 `RunToolCallEntity` 协议元数据（`protocol_tool_call_id`、`function_name`、`status`、`error_code`、`seq` / `round`），零业务正则、零领域耦合，独立保存并附挂在分块中供按需回查。
4. **角色与子智能体隔离边界**
   - 主 Run（如 `recruiter`、`hiring_manager`、`approver`）与受限角色子智能体（例如招聘场景下的 `interviewer` 面评互盲/脱敏简历子智能体）的压缩状态严格隔离，禁止受限子智能体读取或继承父会话的 Ledger 或 Episodes，防止越权泄露他人面评、候选人隐匿信息或未公开的薪资定级数据。

### 统一执行流程

```mermaid
flowchart TD
    A["上下文装配 / Run 轮次检查"] --> B["计算 BudgetSpec（Trigger / Target / HardLimit / Recent）"]
    B --> C{"totalTokens > effectiveTriggerTokens ?"}
    C -- "否（无需压缩）" --> D["按 KV Cache 稳定顺序组装消息"]
    C -- "是" --> E["确定近期原文保留边界（Cross-Turn 按 recentBudgetTokens / Mid-Run 保留最近 K 轮）"]
    E --> F["定位待压缩未归档前缀（直读 DB 原始消息与原始工具结果）"]
    F --> G["自适应有界切分：按完整轮次切分为 1..N 个待处理区间"]
    G --> H["聚合协议工具索引 + PII 预脱敏 + 调用压缩模型（Strict json_schema, temp=0）"]
    H --> I["逐字引文子串与结构边界核验（Schema / 证据指针 / verbatim_spans 子串 / 同行同对象共现）"]
    I -- "校验通过或剔除个别违规项后完整" --> J["合并 Ledger Patch + 写入不可变 L0 分块"]
    I -- "存在伪造引用、跨行串值或核心缺失" --> K["定向纠正重试（最多 1 次）"]
    K -- "重试通过" --> J
    K -- "仍失败或模型异常" --> L["回退生成确定性抽取式 L0 分块（零 LLM 幻觉）"]
    L --> J
    J --> M{"活跃分块 Token > summaryBudgetTokens ?"}
    M -- "是" --> N["将最早相邻 L0 分块折叠为 L1 阶段分块（含引文核验与抽取式回退）"]
    M -- "否" --> O{"totalTokens <= effectiveTargetTokens ?"}
    N --> O
    O -- "否且仍有可滑出历史" --> F
    O -- "是或已无可压缩历史" --> P["统一后置硬上限守卫（<= hardInputLimitTokens）"]
    P --> D
```

---

## 3. 预算模型、双水位迟滞与原文保留策略

### 3.1 预算公式（基于 `ContextBudgetCalculator`）

给定主模型配置 `runtime`、压缩策略 `policy` 与工程默认配置 `llmProperties`：

1. **可用输入窗口**：
   $$\text{usableInputWindow} = \max\left(1,\; \text{contextWindowTokens} - \min\left(\text{maxOutputTokens},\; \left\lfloor \frac{\text{contextWindowTokens}}{2} \right\rfloor\right)\right)$$
2. **触发水位（Trigger Watermark）**：
   $$\text{effectiveTriggerTokens} = \min\left(\text{policy.triggerTokens},\; \left\lfloor \text{usableInputWindow} \times \text{policy.triggerRatio} \right\rfloor\right)$$
3. **目标回落水位（Target Watermark，双水位迟滞）**：
   $$\text{effectiveTargetTokens} = \max\left(1,\; \min\left(\left\lfloor \text{effectiveTriggerTokens} \times \frac{\text{targetRatio}}{\text{triggerRatio}} \right\rfloor,\; \left\lfloor \text{usableInputWindow} \times \text{targetRatio} \right\rfloor,\; \text{effectiveTriggerTokens} - 1\right)\right)$$
   - `trigger_ratio` 默认 `0.75`，`target_ratio` 默认 `0.55`，约束 $0 < \text{targetRatio} < \text{triggerRatio} < 1$。
   - 仅当 $\text{totalTokens} > \text{effectiveTriggerTokens}$ 时启动压缩；启动压缩后持续滑出早期完整轮次，直到 $\text{totalTokens} \le \text{effectiveTargetTokens}$（或抵达近期原文最小保护边界），避免在单一阈值附近每轮反复触发压缩并破坏 KV Prompt Cache 前缀稳定性。
4. **硬上限（Hard Input Limit）**：
   $$\text{hardInputLimitTokens} = \max\left(1,\; \left\lfloor \text{usableInputWindow} \times 0.95 \right\rfloor\right)$$
5. **近期原文预算与摘要预算**：
   $$\text{recentBudgetTokens} = \max\left(1,\; \min\left(\left\lfloor \text{effectiveTriggerTokens} \times \text{recentRatio} \right\rfloor,\; \text{recentTokenCap}\right)\right)$$
   $$\text{summaryBudgetTokens} = \max\left(1,\; \min\left(\left\lfloor \text{effectiveTriggerTokens} \times \text{summaryRatio} \right\rfloor,\; \text{summaryTokenCap}\right)\right)$$

### 3.2 跨轮次保留与执行时机

- **执行时机**：主 Run 启动前同步执行（`RunContextCompressionSupport`），压缩期间通过既有 `CompressionEventListener` 推送 `context_compression_started` / `context_compression_completed` SSE 事件。
- **近期原文窗口选择**：
  - 按 `user` 边界将未压缩历史划分为完整轮次（每轮包含 1 条 `user` 及其后续 `assistant` 消息）。
  - 始终无条件保留最新一轮（当前 `user` 提问）。
  - 从倒数第二轮起向前累加 Token，在满足累计原文 Token $\le \text{recentBudgetTokens}$ 且保留后整体可回落至 $\text{effectiveTargetTokens}$ 的前提下，保留尽可能多的完整近期轮次。
  - 若压缩后整体仍高于 `effectiveTargetTokens`，允许继续将非最新轮次的早期完整轮次滑出至压缩区。

### 3.3 Run 内（主 Run 与子智能体）执行流程

- **保留窗口**：保留最近 `K` 轮工具调用轨迹原文（`K = llmProperties.midRunKeepRecentToolRounds`，默认 `2` 轮）。
- **直读原始数据源**：触发压缩时，Run 内历史按内存区间关联的 `protocol_tool_call_id` 直接读取内存原始映射或数据库 `execution_messages` 中的原始工具返回文本（仅经结构感知截断限流，跳过 Microcompact 占位符替换）。
- **内存态数据结构**：Run 内使用与跨轮次相同的 `Ledger + Episode(L0/L1) + EntityIndex` 内存状态对象，并在进入等待/挂起状态时同步序列化至 Redis `RunContextSnapshotStore`（Schema v2）。
- **KV Prompt Cache 严格 Append-Only 4 段前缀结构**：
  取消每轮在最新 `user` 提问前临时插入的瞬态 `<user_recalled_memories>` 插槽，确保历史序列严格只追加（Append-Only）：
  1. `system`：系统提示词、安全边界、工具规范（引导主模型在需要跨会话长期记忆时主动调用 `memory_search`）
  2. 静态参考上下文 `user` + `assistant` ACK：项目指令、个人偏好、`<user_pinned_memories>`（按压缩周期或会话基线冻结，避免会话中途记忆变更引发前缀失效）、`<working_state_ledger>`、`<context_episodes>`（含 L1/L0 分块与协议级工具调用索引）
  3. 近期完整对话原文（跨轮次近期轮次，严格 Append-Only，不插入瞬态召回消息）
  4. 最新 `user` 提问及当前 Run 执行轨迹（主模型按需调用 `memory_search` 获取跨会话长期记忆，工具调用与返回自然追加在轨迹尾部，不破坏历史前缀缓存）

---

## 4. Strict `json_schema` 协议与完整数据契约

### 4.1 协议扩展

在 `OpenAiStreamingClient.ChatCompletionRequest` 与 `OpenAiStreamSupport.buildParams` 中增加 `ResponseFormatSpec`（支持 `json_schema` 模式，`strict = true`）。所有压缩请求固定使用 `temperature = 0.0`、`top_p = null`、`tools = null`。

### 4.2 L0 分块压缩 Schema（`context_episode_compression_v2`）

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["episode_summary", "ledger_patches", "key_facts", "evidence_refs"],
  "properties": {
    "episode_summary": {
      "type": "string",
      "description": "本分块内核心诉求、执行过程与结果的高度概括，禁止包含未在原文出现的数据"
    },
    "key_facts": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": [
          "fact",
          "subject",
          "scope_hint",
          "evidence_ref",
          "verbatim_spans"
        ],
        "properties": {
          "fact": { "type": "string" },
          "subject": { "type": ["string", "null"] },
          "scope_hint": { "type": ["string", "null"] },
          "evidence_ref": { "type": "string" },
          "verbatim_spans": {
            "type": "array",
            "items": { "type": "string" },
            "description": "1-3 段逐字摘自 evidence_ref 对应原始文本的连续短引文（保留关键标识、数值与极性表达）"
          }
        }
      }
    },
    "ledger_patches": {
      "type": "object",
      "additionalProperties": false,
      "required": ["goals", "constraints", "decisions", "todos", "compliance_gates"],
      "properties": {
        "goals": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["op", "id", "text", "status", "evidence_ref", "verbatim_spans"],
            "properties": {
              "op": { "type": "string", "enum": ["add", "update"] },
              "id": { "type": "string" },
              "text": { "type": "string" },
              "status": { "type": "string", "enum": ["active", "completed", "cancelled"] },
              "evidence_ref": { "type": "string" },
              "verbatim_spans": { "type": "array", "items": { "type": "string" } }
            }
          }
        },
        "constraints": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["op", "id", "text", "evidence_ref", "verbatim_spans"],
            "properties": {
              "op": { "type": "string", "enum": ["add", "remove"] },
              "id": { "type": "string" },
              "text": { "type": "string" },
              "evidence_ref": { "type": "string" },
              "verbatim_spans": { "type": "array", "items": { "type": "string" } }
            }
          }
        },
        "decisions": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["op", "id", "text", "supersedes_id", "evidence_ref", "verbatim_spans"],
            "properties": {
              "op": { "type": "string", "enum": ["add", "supersede"] },
              "id": { "type": "string" },
              "text": { "type": "string" },
              "supersedes_id": { "type": ["string", "null"] },
              "evidence_ref": { "type": "string" },
              "verbatim_spans": { "type": "array", "items": { "type": "string" } }
            }
          }
        },
        "todos": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["op", "id", "text", "status", "evidence_ref", "verbatim_spans"],
            "properties": {
              "op": { "type": "string", "enum": ["add", "update"] },
              "id": { "type": "string" },
              "text": { "type": "string" },
              "status": { "type": "string", "enum": ["open", "done", "cancelled"] },
              "evidence_ref": { "type": "string" },
              "verbatim_spans": { "type": "array", "items": { "type": "string" } }
            }
          }
        },
        "compliance_gates": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["op", "id", "subject", "gate_summary", "status", "evidence_ref", "verbatim_spans"],
            "properties": {
              "op": { "type": "string", "enum": ["add", "update"] },
              "id": { "type": "string" },
              "subject": { "type": ["string", "null"] },
              "gate_summary": { "type": "string" },
              "status": { "type": "string", "enum": ["blocked", "pending", "passed"] },
              "evidence_ref": { "type": "string" },
              "verbatim_spans": { "type": "array", "items": { "type": "string" } }
            }
          }
        }
      }
    },
    "evidence_refs": {
      "type": "array",
      "items": { "type": "string" },
      "description": "本分块引用的原始定位指针，格式为 msg_seq:<seq>、exec_seq:<seq>、round:<n> 或 tool_call_id:<id>"
    }
  }
}
```

### 4.3 L0 -> L1 阶段折叠 Schema（`context_episode_fold_v2`）

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["stage_title", "stage_summary", "retained_facts", "evidence_refs"],
  "properties": {
    "stage_title": { "type": "string" },
    "stage_summary": { "type": "string" },
    "retained_facts": {
      "type": "array",
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": [
          "fact",
          "subject",
          "scope_hint",
          "evidence_ref",
          "verbatim_spans"
        ],
        "properties": {
          "fact": { "type": "string" },
          "subject": { "type": ["string", "null"] },
          "scope_hint": { "type": ["string", "null"] },
          "evidence_ref": { "type": "string" },
          "verbatim_spans": {
            "type": "array",
            "items": { "type": "string" },
            "description": "精确沿用子 L0 分块已核验的逐字引文"
          }
        }
      }
    },
    "evidence_refs": {
      "type": "array",
      "items": { "type": "string" }
    }
  }
}
```

### 4.4 确定性渲染模板

代码侧渲染器将结构化账本与分块数据转换为固定格式的精简文本（省略原始 JSON Schema 包装字段），注入 `<reference_context>`（跨轮次）或 `<run_execution_summary>`（Run 内）：

```xml
<working_state_ledger covered_through_seq="42">
[已执行/被拒写操作台账（协议记录）]
- (tool_call_id:call_bg_09 | ats_trigger_background_check | status=completed | idempotency=bg_cand_108)
- (tool_call_id:call_offer_02 | ats_issue_offer | status=cancelled | approval=rejected)
[合规门禁状态]
- [blocked] CAND-108: 背调结论为红灯，禁止签发 Offer [原文: "CAND-108", "背调结论：红灯"] [证据: tool_call_id:call_bg_09]
- [pending] CAND-205: 候选人书面背调授权已完成；Offer 月薪超出 P7 带宽上限，待 HRD 审批 [原文: "CAND-205", "书面授权：已签署", "超出带宽上限"] [证据: tool_call_id:call_cand_205]
[目标]
- (goal_1 | active) ... [原文: "..."] [证据: msg_seq:3]
[约束]
- (cons_1) ... [原文: "..."] [证据: msg_seq:5]
[有效决策]
- (dec_2, 覆盖 dec_1) 候选人 CAND-205 定薪调整为 Offer v2：月薪 38000 × 15 + 签约奖金 30000（覆盖 Offer v1） [原文: "CAND-205", "Offer v2", "38000", "签约奖金 30000"] [证据: msg_seq:28]
[待办事项]
- (todo_1 | open) ... [原文: "..."] [证据: tool_call_id:call_abc]
</working_state_ledger>

<context_episodes>
[L1 阶段分块 | seq:1..24 | 子块: ctxep_1,ctxep_2]
阶段概述：...
关键事实与原文引文：
- [主体: CAND-205 | 口径: REQ-2026-RD01/Offer-v2] 终面通过并进入定薪审批 [原文: "CAND-205", "REQ-2026-RD01", "终面推荐：Strong Hire"] [证据: tool_call_id:call_001]
协议工具调用索引：
- tool_call_id: call_001 | ats_get_candidate_detail | status=completed
- tool_call_id: call_002 | ats_list_open_requisitions | status=completed

[L0 分块 | seq:25..42 | id: ctxep_3]
摘要：...
...
</context_episodes>
```

---

## 5. 防幻觉逐字引文核验与纠错状态机（Verbatim Span Verifier）

压缩模型返回 JSON 后，必须经过代码侧 `VerbatimSpanVerifier` 逐项核验，未经核验的文本严禁写入账本或注入主模型上下文。

### 5.1 四项通用确定性核验规则（零业务正则与领域词典）

1. **Schema 与引用关系合法性**：校验必填字段非空、枚举合法；`supersede` 操作引用的 `supersedes_id` 必须存在于既有账本或当前批次新增项中，且无循环引用；每条 `key_fact` 与 `ledger_patch` 项必须包含 1 至 3 条非空 `verbatim_spans`。
2. **证据指针白名单校验**：每条项的 `evidence_ref` 必须真实存在于合法定位白名单中（L0 分块取自当前分块输入消息与工具调用的原始定位指针集合；L0 -> L1 折叠取自所有子 L0 分块合法 `evidence_ref` 的并集）；不存在的引用判定为**伪造引用**并剔除。
3. **原文逐字子串匹配校验（Verbatim Substring Match）**：
   - 对 `verbatim_spans` 与 `evidence_ref` 对应的预脱敏原始文本执行空白折算（连续空白折算为单空格）与全角/半角引号规范化；
   - L0 分块校验每段 `verbatim_span` 均为该 `evidence_ref` 对应原始文本的**真实连续子串**；L0 -> L1 折叠校验每段 `verbatim_span` 属于对应子 L0 分块已核验 `verbatim_spans` 集合。任意数字改动、ID 捏造或极性反转均无法通过连续子串匹配，直接判定为**幻觉冲突**。
4. **结构边界同记录共现校验（防跨主体错配）**：
   - 若 `evidence_ref` 对应的来源文本为 JSON 数组或表格（Markdown 表格 / CSV / TSV），校验同一条目的全部 `verbatim_spans` 落在**同一个 JSON 数组元素对象**或**同一表格行**内；
   - 若来源文本为非结构化纯文本，校验同一条目的全部 `verbatim_spans` 落在限定字符距离窗口（默认 400 字符）内。无需理解任何业务字段语义即可确定性拦截跨行串值。

### 5.2 核验与纠错状态机

```mermaid
stateDiagram-v2
    [*] --> GENERATED: 压缩模型返回 Strict JSON
    [*] --> FALLBACK_EXTRACTIVE: 首次压缩模型调用超时/异常
    GENERATED --> VERIFIED: 4 项通用规则全部通过
    GENERATED --> REPAIRED: 剔除个别无合法引文条目后剩余核心结构完整
    GENERATED --> TARGETED_RETRY: 存在伪造引用、非原文子串或跨行跨对象串值冲突
    TARGETED_RETRY --> VERIFIED: 携带不匹配 span 与合法证据白名单重试 1 次后通过
    TARGETED_RETRY --> REPAIRED: 重试 1 次后经剔除局部违规项修复
    TARGETED_RETRY --> FALLBACK_EXTRACTIVE: 重试仍失败或模型超时/报错
    VERIFIED --> [*]: 写入 L0/L1 分块与 Ledger
    REPAIRED --> [*]: 写入 L0/L1 分块与 Ledger（记录 repaired 状态）
    FALLBACK_EXTRACTIVE --> [*]: 生成确定性抽取式分块（零 LLM 幻觉）
```

**确定性抽取式回退（`FALLBACK_EXTRACTIVE`）结构**：
- 不包含任何 LLM 生成的改写文本；
- 按时间顺序保留每轮 `user` 提问首句/尾句、`assistant` 结论句以及完整协议级工具调用索引（`tool_call_id`、工具名、状态、错误码），附带 `seq` 范围标记，供主模型直接检索或调用回查工具展开原文。

### 5.3 个人敏感信息（PII）分级脱敏与自洽核验

- **先脱敏、再压缩与核验**：`PiiMaskingSupport` 先对高敏感 PII（18 位身份证号、银行卡号、11 位手机号、个人邮箱）执行通用格式确定性掩码（如 `138****1234`），再将脱敏文本同时作为压缩模型输入与 `VerbatimSpanVerifier` 的子串校验基准。由于压缩模型提取的 `verbatim_spans` 直接源自脱敏后文本，核验器无需任何特判即可保持完全自洽，且高敏感 PII 不会进入外部压缩模型或持久化账本/分块表（需要核验原始敏感字段时，统一通过 `tool_call_id` 指针按需读取 `execution_messages` 原值）。

---

## 6. 自适应有界分块、L0 -> L1 两级折叠与后置硬上限守卫

### 6.1 自适应有界分块

为消除待压缩历史超过压缩模型窗口导致跳过摘要的问题，定义单块最大输入预算：
$$\text{chunkMaxInputTokens} = \min\left(\text{llmProperties.compressionChunkMaxInputTokens},\; \left\lfloor \text{compUsableWindow} \times 0.60 \right\rfloor\right)$$
- 按完整轮次（跨轮次按 `user` 边界，Run 内按 `assistant(tool_calls) + tool` 完整轮次）按序贪心分组，确保每个分块输入加上系统提示与既有账本快照后严格 $\le \text{compUsableWindow} \times 0.85$。
- 若单个工具轮次本身超过 $\text{chunkMaxInputTokens}$，先对其中大体积工具输出执行 `StructuredToolOutputTruncator` 二次限流后再装入分块，绝不跳过整块压缩。

### 6.2 L0 -> L1 两级折叠

- 当活跃分块总 Token 超过 `summaryBudgetTokens`，且活跃 L0 分块数量 $\ge \text{llmProperties.episodeFoldMinCount}$（默认 `4`）时，选取最早相邻的 $M = \min(\text{llmProperties.episodeFoldBatchSize}, \text{activeL0Count})$ 个 L0 分块（`episodeFoldBatchSize` 默认 `4`）归并为 1 个 L1 阶段分块：
  - `child_episode_ids` 记录被折叠的 L0 ID 有序列表；
  - `start_seq` 取首块 `start_seq`，`end_seq` 取末块 `end_seq`；
  - `tool_index_json` 由代码侧对所有子块协议工具索引做确定性并集合并，不经 LLM 重写；
  - 折叠输出同样经过 `VerbatimSpanVerifier` 校验；校验失败回退至子块标题 + 合并工具索引的确定性拼接；
  - 被折叠的 L0 记录通过 `folded_into_episode_id` 指向 L1 节点，仍保留于数据库供溯源与按 `seq` 区间展开。

### 6.3 统一后置硬上限守卫（Post-Assembly Budget Guard）

在最终消息列表提交主模型之前，执行统一硬上限守卫，保证 $\text{totalTokens} \le \text{hardInputLimitTokens}$：

1. **Level 1**：若尚未触发过折叠，强制折叠最老 L0 分块为 L1；
2. **Level 2**：缩减近期原文保留轮次（跨轮次至少保留最新 1 轮 `user`；Run 内至少保留最近 1 轮工具交互）；
3. **Level 3**：卸载最老 L1/L0 分块的摘要正文，仅保留其 `[id | seq:start..end]` 与 `tool_call_id` 索引提示（可按需回查）；
4. **Level 4**：若单条当前提问或单条最新工具结果本身超出 `hardInputLimitTokens`，对近期工具结果执行可逆占位符清理（Run 内）或触发安全截断，并记录 `hard_limit_guard_applied` 指标。

---

## 7. 工具输出结构感知截断与回查工具升级

### 7.1 `StructuredToolOutputTruncator`（入口截断升级）

#### 7.1.1 格式探测与截断优先级

替代当前 `MidRunContextCompactor.truncateToolResultForContext` 的固定字符位置截断，在字符数超过 `maxToolResultContextChars`（默认 `4,000`）时，按以下格式优先级探测并截断（同时保证 UTF-16 代理对边界安全，不切断辅助平面字符，如 Emoji 或扩展区汉字）：

1. **JSON 对象 / 数组**：解析失败则降级普通文本。
   - 数组：保留总条数元信息、前 `N` 条与最后 `1` 条完整元素；若元素为包含主键字段（如 `candidate_id`、`requisition_id`、`interview_id`、`offer_id`）的对象，在截断头附带全部省略行的轻量主键清单，并附带禁止基于截断样本直接汇总或估算的显式提示。
   - 对象：保留顶层键清单、关键状态字段（`status`、`error`、`code`、`total`、`count`、`id`）及受限长度的字段预览，超出字段标注原长度。
2. **表格文本（Markdown 表格 / CSV / TSV）**：保留表头行（前 `1-2` 行）、总行数统计、前若干行与最后 `2` 行，并在截断说明中附带省略行首列主键清单及禁止基于截断样本直接统计的显式提示。
3. **日志与堆栈文本（含时间戳行或 `ERROR`/`Exception`/`Traceback`/`Caused by`）**：保留首 `15` 行、所有匹配错误特征的聚焦行（含前后各 `2` 行上下文，上限去重）以及尾 `15` 行。
4. **普通文本**：按换行符边界截取首部与尾部，中间附带原长与 `get_tool_call_result(tool_call_id=..., query=...)` 提示。

#### 7.1.2 超阈值结构化列表沙箱外置策略

当超阈值的结构化列表（JSON 数组 / CSV / 表格）且当前会话启用了沙箱能力时，`ToolOutputFileOffloader` 将完整原值同步落盘为只读会话文件（复用 `session_files`），并在截断提示中返回文件路径与列名 Schema，引导主模型通过沙箱 Python 脚本执行全量精确统计（如批量候选人筛选过滤、校招群面定级汇总、招聘漏斗转化率、Time-to-Fill、渠道 ROI 与面试官 SLA 统计）。

### 7.2 回查工具契约扩展

在 [SessionHistoryRecallService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/SessionHistoryRecallService.java)、[BuiltinCoreToolProvider.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/BuiltinCoreToolProvider.java) 与 [BuiltinToolExecutor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/BuiltinToolExecutor.java) 中扩展：

1. **`search_session_history` 新增参数**：
   - `start_seq`（可选整数）、`end_seq`（可选整数）：提供时按 `sequence BETWEEN start_seq AND end_seq` 直接按序展开原始 `conversation_messages`（分页上限受 `effectiveHistorySearchMaxLimit` 约束），用于主模型凭摘要中的 `[证据: msg_seq:N]` 精准还原原文。
   - `scope` 保持兼容，当按 `query` 检索时同步匹配 `session_context_episodes.summary_json` 与 `tool_index_json` 命中的分块区间并附带 `episode_id` 与 `seq` 范围。
2. **`get_tool_call_result` 新增参数**：
   - `query`（可选字符串）：提供时在原始 `result` 或 `arguments` 中按大小写不敏感关键词（支持多词空格分词）检索所有命中行，返回最多 `20` 个命中片段（每片段包含前后各 `2` 行上下文与行号/字符偏移），单次总输出不超过 `effectiveToolCallResultMaxLength`，避免主模型多次按偏移量分页读取数十 KB 的工具输出。

---

## 8. 数据库全新两表分离 DDL、Redis 快照与配置设计

### 8.1 Flyway 迁移草案（`V2__context_compression_v2.sql`）

1. **策略表新增 `target_ratio`**：
   - `llm_compression_policy_versions` 新增 `target_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.55`；
   - 对存量策略行执行回填 `UPDATE llm_compression_policy_versions SET target_ratio = LEAST(0.55, trigger_ratio * 0.75) WHERE target_ratio >= trigger_ratio`；
   - 增加检查约束 `CONSTRAINT ck_compression_target_ratio CHECK (target_ratio > 0 AND target_ratio < trigger_ratio)`。
2. **新建 `session_context_episodes`（不可变 L0/L1 分块表）**：
   - 核心字段：`id VARCHAR(128) PRIMARY KEY`、`session_id VARCHAR(64) NOT NULL`、`owner_id VARCHAR(128) NOT NULL`、`level SMALLINT NOT NULL`（`0` 或 `1`）、`start_seq BIGINT NOT NULL`、`end_seq BIGINT NOT NULL`、`child_episode_ids JSONB NOT NULL DEFAULT '[]'`、`summary_json JSONB NOT NULL`、`tool_index_json JSONB NOT NULL`、`rendered_text TEXT NOT NULL`、`token_count INTEGER NOT NULL`、`verification_status VARCHAR(32) NOT NULL`、`verification_report_json JSONB NOT NULL DEFAULT '{}'`、`folded_into_episode_id VARCHAR(128)`、`run_id VARCHAR(128) NOT NULL`、`policy_version_id VARCHAR(64) NOT NULL`、`compression_model_profile_id VARCHAR(64) NOT NULL`、`created_at TIMESTAMPTZ NOT NULL`。
   - 索引与外键：
     - `CHECK (level IN (0, 1))`、`CHECK (start_seq > 0 AND end_seq >= start_seq)`、`CHECK (token_count >= 0)`
     - `UNIQUE (id, session_id)`
     - 外键关联 `sessions(id, owner_id)`、`runs(id, session_id)`、自引用 `folded_into_episode_id -> (id, session_id)`、`llm_compression_policy_versions(id)`、`llm_model_profile_versions(id)`
     - 范围查询索引 `(session_id, level, start_seq, end_seq)` 与 GIN 索引 `ON session_context_episodes USING GIN (summary_json)`、`ON session_context_episodes USING GIN (tool_index_json)`。
3. **新建 `session_context_ledgers`（版本化工作状态账本表）**：
   - 核心字段：`id VARCHAR(128) PRIMARY KEY`、`session_id VARCHAR(64) NOT NULL`、`owner_id VARCHAR(128) NOT NULL`、`covered_through_sequence BIGINT NOT NULL`、`parent_ledger_id VARCHAR(128)`、`ledger_json JSONB NOT NULL`、`active_episode_ids JSONB NOT NULL DEFAULT '[]'`、`rendered_text TEXT NOT NULL`、`token_count INTEGER NOT NULL`、`run_id VARCHAR(128) NOT NULL`、`execution_epoch BIGINT NOT NULL`、`idempotency_key VARCHAR(128) NOT NULL`、`policy_version_id VARCHAR(64) NOT NULL`、`compression_model_profile_id VARCHAR(64) NOT NULL`、`compression_prompt_version_id VARCHAR(128) NOT NULL`、`created_at TIMESTAMPTZ NOT NULL`。
   - 索引与约束：
     - `CHECK (covered_through_sequence > 0)`、`CHECK (execution_epoch > 0)`、`CHECK (token_count >= 0)`
     - `UNIQUE (id, session_id)`、`UNIQUE (run_id, idempotency_key)`
     - 外键关联 `sessions(id, owner_id)`、自引用 `parent_ledger_id -> (id, session_id)`、`runs(id, session_id)`、`llm_compression_policy_versions(id)`、`llm_model_profile_versions(id)`、`system_prompt_versions(id)`
     - 覆盖查询索引 `(session_id, covered_through_sequence DESC, created_at DESC)`。
4. **替换旧表 `session_context_summaries` 与维护任务同步**：
   - 在迁移脚本中移除旧表 `session_context_summaries`（若需保留离线备份可先重命名或直接 `DROP TABLE`），同步删除旧实体 `SessionContextSummaryEntity` 与 `SessionContextSummaryMapper`；
   - 更新 [DatabaseMaintenanceMapper.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java) 中的会话清理逻辑，按外键顺序先置空 `parent_ledger_id` / `folded_into_episode_id`，再清理 `session_context_ledgers` 与 `session_context_episodes`。

### 8.2 Redis 挂起恢复快照（`RunContextSnapshotStore`）

- 将 `RunContextSnapshotStore.SCHEMA_VERSION` 升级至 `2`（不匹配时安全回退全量重建）；
- `RunContextSnapshot` 新增可选字段 `MidRunCompressionState midRunState`（包含内存态 `ledger`、`episodes`、已压缩轮次边界 `compressedThroughExecSeq`），确保审批挂起或子智能体挂起恢复时延续压缩状态，避免重复压缩。

### 8.3 配置项与管理端暴露边界

1. **策略表与管理端（仅暴露 `target_ratio`）**
   - 后端涉及：`LlmCompressionPolicyVersionEntity.java`、`LlmModels.java`、`LlmModelValidator.java`（校验 `0 < targetRatio < triggerRatio`）、`ModelProfileService.java`。
   - 前端涉及：`frontend/src/shared/api/schema.d.ts`、`frontend/src/features/admin/modelLlm.ts`、`frontend/src/features/admin/ModelProfileDialogs.tsx`、`frontend/src/features/admin/AdminModelsPage.tsx` 及对应单测。
2. **后端工程参数（`LlmProperties` 统一管理，不暴露管理端表单）**
   - `defaultTargetRatio = 0.55`（范围 `(0, 1)`，且需小于 `defaultTriggerRatio`）
   - `compressionChunkMaxInputTokens = 16000`
   - `episodeFoldMinCount = 4`
   - `episodeFoldBatchSize = 4`
   - `midRunKeepRecentToolRounds = 2`
   - `maxToolResultContextChars = 4000`
   - `compressionMaxRetries = 1`
   - `piiMaskingEnabled = true`
   - `toolOutputOffloadToFileEnabled = true`

---

## 9. 模块划分与分阶段实施路线

### 9.1 核心类与职责边界（遵循 `ArchitectureGuardrailTest` 无循环依赖约束）

- `com.athena.llm.client`：`OpenAiStreamingClient` / `OpenAiStreamSupport` 增加 Strict `json_schema` 请求参数支持。
- `com.athena.run.entity` & `com.athena.run.mapper`：`SessionContextEpisodeEntity`、`SessionContextLedgerEntity` 及对应 Mapper。
- `com.athena.run.worker.compression`（上下文压缩核心子包）：
  - `CompressionModels`：Ledger、Episode、Patch、ProtocolToolIndex、VerificationReport 等不可变 Record 定义与 Strict JSON Schema 常量。
  - `ProtocolToolIndexBuilder`：基于 `RunToolCallEntity` 的纯协议元数据聚合器（零业务正则）。
  - `PiiMaskingSupport`：高敏感 PII（身份证、银行卡、手机号、个人邮箱）确定性分级掩码处理器。
  - `StructuredToolOutputTruncator` & `ToolOutputFileOffloader`：JSON / 表格 / 日志 / 普通文本结构感知截断器，以及大列表落盘只读会话文件外置组件。
  - `VerbatimSpanVerifier`：4 项通用逐字引文与结构边界核验器、局部违规剔除修复与确定性抽取式回退生成器。
  - `LedgerStateReducer`：确定性 Ledger Patch 归并器与渲染器。
  - `ContextEpisodeEngine`：自适应有界分块、L0 生成、L0 -> L1 折叠与统一后置硬上限守卫（跨轮次与 Run 内共用核心引擎）。
- `com.athena.run.worker`：`ContextBudgetCalculator`（接入 `targetRatio`）、`RunPromptContextSupport`（移除每轮瞬态 `<user_recalled_memories>` 自动插槽并稳定 `<user_pinned_memories>` 快照）、`RunContextCompressionSupport`（接入持久化双表、近期轮次窗口与 Append-Only 消息组装）、`MidRunContextCompactor`（直读 DB/内存原始工具结果并驱动 `ContextEpisodeEngine`）。
- `com.athena.run.service`：`SessionHistoryRecallService`（新增 `start_seq..end_seq` 与工具结果内 `query` 检索）、`RunContextSnapshotStore`（v2 快照）。

### 9.2 分阶段实施路线

1. **阶段 1（协议与工具层基础）**：扩展 `OpenAiStreamingClient` Strict `json_schema` 支持；实现 `StructuredToolOutputTruncator`、`ToolOutputFileOffloader`、`PiiMaskingSupport` 与 `ProtocolToolIndexBuilder`。
2. **阶段 2（数据结构、迁移与配置）**：编写 Flyway `V2__context_compression_v2.sql`；更新实体/Mapper、`DatabaseMaintenanceMapper`、`LlmProperties`、`ContextBudgetCalculator` 及管理端 `target_ratio` 前后端改造。
3. **阶段 3（核心压缩与核验引擎）**：实现 `VerbatimSpanVerifier`、`LedgerStateReducer`、`ContextEpisodeEngine`（含自适应分块、L0->L1 折叠、抽取式回退与后置硬上限守卫）。
4. **阶段 4（全链路接入与回查增强）**：接入 `RunContextCompressionSupport`、`MidRunContextCompactor`、`RunContextSnapshotStore`（v2）及 `SessionHistoryRecallService` / `BuiltinToolExecutor`。
5. **阶段 5（集成测试与量化评测）**：编写无 Mock 集成测试与量化压缩评测套件并全量验收。

---

## 10. 验收标准与量化评测体系（无 Mock 集成测试）

严格遵循仓库无 Mock 测试策略，使用真实 PostgreSQL（复用 `RunIntegrationTestSupport` / `LlmPostgresTestSupport`）与本地 `LocalHttpTestServer`（模拟 Strict `json_schema` 响应、伪造引用响应、非原文子串与跨行串值响应及超时异常）。

### 10.1 核心集成测试矩阵

1. **Strict `json_schema` 协议与逐字引文核验状态机测试**：覆盖正常通过（`verified`）、剔除个别无合法引文条目后修复（`repaired`）、伪造 `tool_call_id` 或非原文子串触发定向重试 1 次后恢复、连续失败触发确定性抽取式回退（`fallback_extractive`）。
2. **双水位迟滞、Append-Only 前缀缓存与近期原文保留测试**：验证到达 `trigger_ratio (0.75)` 触发后回落至 `target_ratio (0.55)` 以下，且在后续未再次触达 `0.75` 前不重复触发压缩；验证未触发压缩期间消息序列严格 Append-Only（无瞬态动态召回消息插拔），主模型可按需调用 `memory_search`；验证 `recentBudgetTokens` 保留近期完整轮次。
3. **自适应有界分块与 L0 -> L1 折叠测试**：注入超过压缩模型窗口 `2.5x` 的历史与多轮 L0 分块，验证切分顺序压缩、L0 -> L1 折叠血缘关系及后置硬上限守卫（`totalTokens <= hardInputLimitTokens`）。
4. **Run 内直读原始工具输出与挂起恢复测试**：验证工具输出超过 `4,000` 字符的结构感知截断、Mid-Run 压缩直读原始输出而非占位符，以及 Redis `SCHEMA_VERSION = 2` 快照保存与挂起恢复。
5. **回查工具与管理端策略测试**：验证 `search_session_history(start_seq, end_seq)`、`get_tool_call_result(query)` 及管理端 `target_ratio` 校验（`0 < target_ratio < trigger_ratio`）。
6. **招聘领域专项对抗评测测试（基于 `hr_ats` 与 `enterprise_recruitment` 场景数据）**：
   - **多候选人混排防串值用例**：同岗位多名候选人的面评评分、期望薪资、职级定级与背调灯色触发 3 次以上压缩，校验每位候选人的属性绑定准确率 100%，并拦截人工注入的跨行串值篡改；
   - **Offer 多版本与排期修订覆盖用例**：Offer v1 -> Counter-offer v2 谈薪修订与面试改期压缩后，校验账本仅保留最新有效方案且旧版本标记 `superseded`；
   - **招聘合规门禁与拒批防重用例**：无书面授权拦截背调、背调红灯阻断、超薪资带宽审批驳回或用户拒绝 `ats_issue_offer` 触发压缩后继续追问，校验账本 `side_effects` 与 `compliance_gates` 完整保留阻断状态且不重复签发 Offer；
   - **批量候选人列表完整性与沙箱统计用例**：超 `4,000` 字符候选人/校招群面名单入上下文，校验截断头包含全量 `candidate_id` 主键清单且正确落盘只读会话文件供沙箱计算漏斗转化率与薪资预算，同时验证候选人高敏感 PII 在摘要落库中零明文泄露。

### 10.2 压缩质量量化指标与可观测日志

`RunContextAssembler.logCompressionEvent` 扩展记录 `target_tokens`、`episodes_created`、`episodes_folded`、`verification_status`、`hallucination_rejected_count`、`retry_count`、`extractive_fallback_count`、`hard_limit_guard_level`。

| 指标名称 | 定义 | 验收目标 |
| :--- | :--- | :--- |
| 协议工具调用召回率 | 压缩后分块索引中保留的 `tool_call_id`、工具名、状态与错误码占比 | 100%（由协议级索引直接保证） |
| 主体-属性绑定准确率 | 多候选人混排压缩后，候选人与对应薪资、定级、面评及背调状态的正确绑定占比 | 100%（由同记录结构边界核验保证） |
| 负向极性与门禁保真率 | 原文存在背调红灯、未授权、HC 冻结、审批驳回等阻断状态时在摘要与账本中的保留率 | 100%（由逐字引文子串匹配保证） |
| 伪造引用与篡改拦截率 | 核验器识别并拦截虚构 `seq`/`tool_call_id`、篡改数值或跨行串值的比例 | 100%（评测集注入样本全部拦截） |
| 摘要 PII 明文泄露率 | 身份证、银行卡、手机号、个人邮箱在持久化摘要与索引中出现明文的占比 | 0% |
| 未压缩前缀 Append-Only 稳定性 | 未触发压缩的连续轮次间，历史前缀字节级保持一致（无瞬态消息插拔）的轮次占比 | 100% |
| 硬上限违约率 | 装配与压缩完成后 `totalTokens > hardInputLimitTokens` 的次数占比 | 0% |
| 超窗跳过率 | 因待压缩历史大于压缩模型窗口而直接放弃压缩的占比 | 0% |
| 决策覆盖一致性 | 历史被新决策取代后，账本仅保留 `active` 最新决策并正确标记 `superseded` 的比例 | 100% |
| 双水位连续抖动率 | 一次跨轮次压缩完成后紧接着下一轮立即再次触发压缩的比率 | 0%（单轮增量不超过 `trigger - target` 时） |
