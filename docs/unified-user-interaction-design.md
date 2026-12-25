# 用户输入与工具审批统一交互设计

## 1. 背景与目标

### 1.1 现状问题
在当前实现中，用户输入（`request_user_input`）与工具审批在后端状态、提交接口与前端组件中完全分离：
- **状态与事件分离**：`RunStatus` 分别定义了 `WAITING_FOR_INPUT` 与 `WAITING_FOR_APPROVAL`；`RunEventType` 分别定义了 `RUN_WAITING_FOR_INPUT` 与 `RUN_WAITING_FOR_APPROVAL`。
- **同轮次串行挂起**：[ToolRoundCoordinator.java](../backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java) 在同一轮同时返回 `pendingApprovals` 与 `pendingUserInput` 时，先挂起 `WAITING_FOR_APPROVAL` 并将 `request_user_input` 记为 `APPROVED`，审批通过恢复执行时再次在 `PREPARE` / `executeApprovedTools` 中挂起 `WAITING_FOR_INPUT`。
- **接口与前端割裂**：后端分别提供单条用户输入应答接口（`RunService.submitInput`）与单条工具审批接口（`RunService.decideToolApproval`），前端在主对话区与子任务卡片中分开渲染两类交互，同一批次无法一次展示并统一提交。

### 1.2 设计目标
1. 统一用户输入与工具审批的处理流程、等待状态与待处理项模型。
2. 当同一轮工具调用同时包含用户输入与待审批工具时，一次性挂起并在前端并列展示给用户。
3. 用户完成本批次所有决策后，通过单次批量提交接口将全部审批决策与用户输入应答提交至后端；后端在单事务内完成校验与落库，一次性将 Run 重新置为 `QUEUED`。
4. 恢复执行时，`RunExecutor` 的 `PREPARE` 阶段与 `ToolRoundCoordinator.executeApprovedTools` 不再包含 `WAITING_FOR_INPUT` 挂起分支（配套流程见 [run-step-cancellation-design.md](./run-step-cancellation-design.md)）。

---

## 2. 统一交互模型与状态机

### 2.1 状态与事件收敛

| 维度 | 现状 | 目标模型 |
| :--- | :--- | :--- |
| 等待状态（`RunStatus`） | `WAITING_FOR_INPUT`、`WAITING_FOR_APPROVAL` | 统一等待状态（如 `WAITING_FOR_USER_ACTION`） |
| 挂起事件（`RunEventType`） | `RUN_WAITING_FOR_INPUT`、`RUN_WAITING_FOR_APPROVAL` | 统一挂起事件（如 `RUN_WAITING_FOR_USER_ACTION`），负载包含本批次全部待处理项摘要 |
| 决策事件（`RunEventType`） | `INPUT_REQUEST_ANSWERED`、`TOOL_APPROVAL_DECIDED` | 保留原细粒度事件或新增批次完成事件，用于前端刷新与审计 |

迁移方案（已定案）：采用**直接收敛**策略。一次性将后端 `RunStatus`、`RunEventType`、前端枚举、OpenAPI Schema 及数据库状态值与 `CHECK` 约束迁移至 `waiting_for_user_action` 与 `run_waiting_for_user_action`，移除 `waiting_for_input`、`waiting_for_approval` 及对应旧事件，不保留双写过渡层。

数据库迁移要点：新增 Flyway SQL 迁移脚本，将 `runs` 表存量 `waiting_for_input` / `waiting_for_approval` 记录迁移为 `waiting_for_user_action`，并同步重建包含旧状态字面量的 `CHECK` 约束与部分索引（如存在）。

### 2.2 统一待处理项模型

将待审批工具调用与待用户输入请求抽象为同一列表结构 `pending_interactions`，每项通过 `type` 区分：

| 字段 | 类型 | 说明 |
| :--- | :--- | :--- |
| `id` | `String` | 交互项唯一标识（工具审批对应 `call_id`，用户输入对应 `input_request_id`） |
| `type` | `Enum` | `tool_approval` / `user_input` |
| `protocol_tool_call_id` | `String` | 协议层工具调用 ID |
| `tool_name` | `String` | 工具名称或函数名 |
| `approval_payload` | `Object` | `type = tool_approval` 时填充：参数摘要、风险提示、脚本校验哈希（`expected_script_sha`）等 |
| `input_payload` | `Object` | `type = user_input` 时填充：问题文本（`question`）、选项列表（`options`）、是否多选（`allow_multiple`）等 |

### 2.3 交互流转图

```mermaid
flowchart TD
    Round["ToolRoundCoordinator.executeRound"] --> Collect["同轮分类工具调用<br/>收集 pendingApprovals + pendingUserInput"]
    Collect -->|"任一非空"| SaveCtx["保存上下文快照"]
    SaveCtx --> Suspend["单事务挂起为统一等待状态<br/>落库 PENDING_APPROVAL 与 RunInputRequest<br/>其余延后工具/子智能体记为 APPROVED"]
    Suspend --> Notify["发布统一挂起事件<br/>（子 Run 同步通知父 Run）"]
    Notify --> UI["前端并列展示本批次全部待处理项<br/>（工具审批卡片 + 用户输入表单）"]
    UI --> Submit["用户完成全部决策后<br/>单次批量提交 POST .../interactions/submit"]
    Submit --> Validate["单事务原子校验：<br/>Run 状态、幂等键、批次项完整性与脚本哈希"]
    Validate -->|"校验通过"| Persist["批量落库审批决策、用户输入消息与工具结果<br/>一次性将 Run 置为 QUEUED"]
    Persist --> Resume["Worker 领取后进入 PREPARE<br/>仅执行已审批常规工具/子智能体委派"]
    Validate -->|"校验失败"| Reject["返回 400/409，保持等待态不变"]
```

---

## 3. 后端改动范围

### 3.1 `ToolRoundCoordinator`
- `executeRound` 统一判断 `!staging.pendingApprovals.isEmpty() || staging.pendingUserInput != null`。
- 合并 `suspendForToolApproval` 与 `suspendForUserInput` 为统一方法 `suspendForUserInteractions`：
  - 单事务内调用 `runMapper.markWaitingStatusIfOwner` 将 Run 置为统一等待状态。
  - 插入所有 `pendingApprovals`（状态 `PENDING_APPROVAL`）。
  - 若存在 `pendingUserInput`，写入提问对话消息（`ConversationMessageEntity`）与 `RunInputRequestEntity`（状态 `PENDING`）。
  - 其余同轮可执行的常规工具与子智能体委派仍以 `APPROVED` 落库，等待恢复后在 `PREPARE` 执行。
  - 发布统一挂起事件；子 Run 同步通知父 Run 状态变更。
- `executeApprovedTools` 移除 `isRequestUserInputCall` 与 `handleApprovedUserInput` 分支，不再返回 `WAITING_FOR_INPUT`。

### 3.2 `RunService` 与 `RunController`
- 新增批量提交接口（示例路径：`POST /api/sessions/{sessionId}/runs/{runId}/interactions/submit`）：
  - 请求体包含：
    - `request_id`：幂等键。
    - `approvals`：本批次所有工具审批决策列表（`call_id`、`decision`、`expected_script_sha`）。
    - `inputs`：本批次所有用户输入应答列表（`input_request_id`、`text`）。
  - 处理规则（单事务内执行）：
    1. 幂等重放检查（新增对应 `RunRequestOperation` 枚举项）。
    2. 锁定 Run 并校验处于统一等待状态。
    3. 查询当前 Run 下全部 `PENDING_APPROVAL` 工具调用与全部 `PENDING` 输入请求，校验提交集合完整覆盖当前批次（若存在未决策项或未知项，直接抛出 `400/409` 并回滚事务）。
    4. 逐项应用工具审批决策（复用 `applyToolApprovalDecision`，含脚本哈希校验）。
    5. 逐项写入用户输入应答消息、更新 `RunInputRequestEntity` 状态为 `ANSWERED`，并写入对应 `TOOL` 执行消息与工具调用完成状态（主 Run 同步更新 `context_cutoff_sequence`）。
    6. 将 Run 状态一次性流转为 `QUEUED`，发布对应事件与 `RUN_QUEUED`；子 Run 在事务提交后通知父 Run 状态变更。
- 详情与列表查询返回聚合后的 `pending_interactions` 列表，供前端直接渲染。
- 直接以统一批量提交接口替换旧单条 `submitInput` 与 `decideToolApproval` 接口，移除对应旧控制器端点；`RunRequestOperation` 新增批量提交操作项，历史记录仅保留读取兼容，停止新写入旧操作类型。

### 3.3 `SubagentProjectionService` 与 `RunMapper`
- `RunMapper`：更新活跃状态过滤 SQL（`queued`, `running`, `waiting_for_user_action`, `waiting_for_subagents`, `cancelling`）与 `markWaitingStatusIfOwner` 注释/参数。
- `SubagentProjectionService`：聚合子 Run 状态时识别统一等待状态，并透出其 `pending_interactions` 供父界面直接展示与提交。

---

## 4. 前端与协议改动范围

| 模块 | 文件 | 变更说明 |
| :--- | :--- | :--- |
| API 契约 | `frontend/src/shared/api/schema.d.ts` | 同步 `RunStatus`、`pending_interactions` 模型及批量提交请求/响应类型。 |
| 状态与常量 | `frontend/src/features/chat/model.ts` | 统一等待状态标签与辅助判定函数。 |
| SSE 解析 | `frontend/src/features/chat/runStream.ts`、`frontend/src/features/chat/sseParsers.ts` | 解析统一挂起事件并触发消息与待处理项刷新。 |
| 会话控制器 | `frontend/src/features/chat/useRunStream.ts`、`frontend/src/features/chat/useSessionChatController.ts` | 将 `isWaitingInput` 与 `isWaitingApproval` 收敛为统一的等待交互状态，管理本地草稿（各审批项选择与各输入框内容）及整体提交锁。 |
| UI 组件 | 主对话区交互面板、`frontend/src/features/chat/SubagentTaskGroup.tsx` | 同一面板内并列渲染 `tool_approval` 卡片与 `user_input` 表单；全部必选项完成后启用统一“提交”按钮，单次请求提交全部决策。 |

---

## 5. 测试验证策略

### 5.1 后端集成测试（真实 PostgreSQL，无 Mock）
1. **纯工具审批批次**：同轮多个待审批工具，一次性挂起，批量提交后直接进入 `QUEUED` 并在 `PREPARE` 执行已审批工具。
2. **纯用户输入批次**：同轮单个 `request_user_input`，挂起后通过统一批量提交接口提交应答并入队。
3. **混合批次（用户输入 + 工具审批）**：同轮同时返回 `request_user_input`、待审批工具与普通工具：
   - 验证仅产生一次挂起事件，数据库同时存在 `PENDING` 输入请求、`PENDING_APPROVAL` 工具调用与 `APPROVED` 普通工具。
   - 验证批量提交后事务原子落库，Run 仅入队一次，恢复后 `PREPARE` 不再返回 `WAITING_FOR_INPUT`。
4. **完整性校验与幂等性**：缺少任一审批项或输入项时返回 `400/409` 且状态保持等待；重复 `request_id` 幂等返回原结果。
5. **子 Run 场景**：子 Run 混合批次挂起时，父 Run 状态投影包含待处理项，提交后子 Run 提交事务完成并通知父 Run。

### 5.2 前端组件与 E2E 测试
1. 混合批次下同时渲染工具审批选项与用户输入表单。
2. 未完成全部决策时提交按钮保持禁用或给出缺失项提示。
3. 完成全部决策后点击提交仅发出一次批量请求，提交成功后交互面板切换为运行中状态。
4. 主对话区与 `SubagentTaskGroup` 展开面板行为一致。
