# 上下文压缩策略优化技术设计方案（Claude Code / Codex 极简架构）

状态：已完成重构并进入验证。

---

## 1. 设计原则与核心规则

参照 **Claude Code**（Microcompact + Autocompact）与 **Codex**（入口工具截断 + 单阈值整段替换）的设计思路，将上下文压缩收敛为 3 条规则：

1. **规则一：工具输出入上下文即截断（Codex 风格）**
   - 完整工具输出照常写入数据库 `execution_messages`。
   - 进入模型上下文内存序列时，单条 `tool` 返回超过 `4,000` 字符即保留首 `2,500` 字符 + 尾 `1,000` 字符，中间附带 `tool_call_id` 提示可调用 `get_tool_call_result` 查询完整原值（未挂载该工具时自动省略回查指令）。
2. **规则二：单一阈值 + 整段压缩（Claude Code / Codex 风格）**
   - 动态触发阈值：`effectiveTriggerTokens = min(trigger_tokens, floor(usableInputWindow * trigger_ratio))`（其中 `usableInputWindow = contextWindowTokens - min(maxOutputTokens, contextWindowTokens / 2)`）。
   - **跨轮次触发（主 Run 启动前同步写路径）**：保留最新一条 `user` 轮次，将其之前的历史**整段**压缩成一条新摘要落库 `session_context_summaries`。
   - **Run 内触发（主 Run 与子智能体共用，纯内存态，无 Redis 检查点）**：
     - **Step 1 — Microcompact**：将早于最近 `2` 轮的旧 `tool` 输出清理为极短占位符（仅保留 `tool_call_id` 与回查提示，零 LLM 成本）。
     - **Step 2 — Autocompact**：若仍超阈值，将当前 Run 除最近 `2` 轮外的早期执行轨迹整段替换为一条纯内存态 `<run_execution_summary>` 摘要消息。
3. **规则三：统一兜底**
   - 当未配置策略、压缩模型调用失败或待压缩文本超出压缩模型自身可用窗口时，若总 Token 仍低于 `95%` 硬上限 `hardInputLimitTokens` 则原样透传；若超过硬上限，则从最老消息按完整轮次（跨轮次按 `user` 边界、Run 内按 `assistant(tool_calls) + tool` 成对轮次）丢弃，绝不向 `session_context_summaries` 写入脏摘要。

---

## 2. 流程图

```mermaid
flowchart TD
    A["Run 启动 (RunExecutor)"] --> B["解析有效 tools 并计算 Schema Token"]
    B --> C{"depth == 0 ?"}

    C -- "主 Run" --> D["加载最新摘要 + 历史 + 记忆拆分(Pinned vs Recalled)"]
    D --> E{"总 Token > effectiveTriggerTokens ?"}
    E -- "否" --> F["组装 KV Cache 稳定前缀 + 动态召回区 + 最新提问"]
    E -- "是" --> G["整段压缩最新 user 之前全部历史 -> 写入 session_context_summaries"]
    G -- "成功" --> F
    G -- "失败/超窗/无策略" --> H{"总 Token <= hardInputLimitTokens ?"}
    H -- "是" --> F
    H -- "否" --> I["按 user 边界丢弃最老历史轮次"] --> F

    C -- "子智能体 (depth > 0)" --> J["加载自身执行轨迹"]
    F --> K["进入 LLM + 工具循环"]
    J --> K

    K --> L{"循环内总 Token > effectiveTriggerTokens ?"}
    L -- "否 (前缀字节级稳定)" --> M["发起主模型流式请求"]
    L -- "是" --> N["Microcompact: 清理早于最近 2 轮的旧工具输出"]
    N --> O{"仍 > effectiveTriggerTokens ?"}
    O -- "否" --> M
    O -- "是" --> P["Autocompact: 整段替换为纯内存态 <run_execution_summary>"]
    P -- "成功" --> M
    P -- "失败/超窗/无策略" --> Q{"总 Token <= hardInputLimitTokens ?"}
    Q -- "是" --> M
    Q -- "否" --> R["按完整 tool 轮次丢弃最老执行轮次"] --> M

    M --> S["工具返回入上下文前按 4000 字符头尾截断 (DB 保留完整原值)"] --> K
```

---

## 3. 保留的架构增强

- **策略模型 `trigger_ratio`**：Flyway `V2__add_compression_trigger_ratio.sql` 为 `llm_compression_policy_versions` 增加 `trigger_ratio`（默认 `0.75`，校验 `(0, 1)`），管理端模型配置页同步支持展示与编辑。
- **KV Prompt Cache 稳定前缀拆分**：`MemoryService.buildMemoryPromptSections` 拆分常驻记忆 `<user_pinned_memories>` 与动态召回记忆 `<user_recalled_memories>`；后者置于最新一条 `user` 消息之前（配对 ACK），使未触发压缩期间的历史前缀字节级稳定。
- **统一结构化摘要模板**：跨轮次与 Run 内共用同一套简洁分段结构（目标与约束 / 关键事实、精确标识与工具调用 ID / 已确认决定与已完成操作 / 待办与未决问题）。
- **子智能体默认挂载 `get_tool_call_result`**：`SubagentRunCoordinator` 默认在 `allowedToolIds` 中纳入 `builtin_tool_call_result_get`，确保子智能体在入口截断或 Microcompact 清理后可按 `tool_call_id` 精查原值。
- **SSE 进度与用量隔离**：仅在触发 LLM 摘要（跨轮次或 Run 内 Autocompact）时推送 `context_compression_started` / `context_compression_completed` 事件；压缩模型消耗的 Token 单独记录 `context_compression_event` 日志，不混入主 Run `usage`。
