# Athena Graph Engine 阶段 3 实施方案：跨角色可编辑中断与全场景时间旅行

> 关联设计文档：[athena-graph-engine-design.md](./athena-graph-engine-design.md)
> 基线版本：`feat/graph-engine` 阶段 2 切换完成（含 `V25__cutover_graph_engine_and_drop_legacy_runs.sql`）

---

## 1. 现状诊断与架构推翻决策

阶段 2 已完成旧过程式 `runs` 表的清理（[V25__cutover_graph_engine_and_drop_legacy_runs.sql](../backend/src/main/resources/db/migration/V25__cutover_graph_engine_and_drop_legacy_runs.sql)），但控制面 API、中断处理、分支读写模型与前端交互层仍保留了旧架构的线性假设。阶段 3 推翻以下四项旧设计并建立新基准：

| 模块 | 现状 | 推翻与重构方案 |
| :--- | :--- | :--- |
| 会话与执行控制面 | [RunController.java](../backend/src/main/java/com/athena/run/controller/RunController.java) 与 [RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java) 以 `session_id` 为唯一入口；`ix_graph_runs_session_active` 按会话锁死并发；`retryRun` 在原分支原地重试 | 废弃 `session` 级单线并发约束，以 `Thread` / `ThreadBranch` 作为执行与并发边界（仅保留 `uq_graph_runs_active_branch`）；新增 `/api/v1/threads/{thread_id}/*` 分支与分叉接口，将重试、编辑历史消息、切换模型统一收敛为 `forkAndResume` |
| 人工中断与审批链路 | `POST /api/v1/sessions/{session_id}/runs/{run_id}/interactions/submit` 仅限会话发起人调用，仅支持 `APPROVE`/`REJECT`；[LeasedCheckpointStore.java](../backend/src/main/java/com/athena/graph/checkpoint/LeasedCheckpointStore.java) 仅直读 `actor_ids`/`role_ids` | 废弃旧 `interactions/submit` 接口，统一收敛至票据中心 `/api/v1/approvals/*`；引入 `InterruptRoutingResolver` 解析组织架构与角色组，支持审批改参、会签/或签、转派、超时升级与跨角色待办收件箱 |
| 对话消息读模型 | `conversation_messages_view` 按 `(session_id, branch_id, sequence)` 存储，未建模分支祖先链；分叉后无法在不复制全量历史的情况下按分支还原完整对话流 | 重构消息读模型查询语义：每条消息绑定 `(thread_id, branch_id, checkpoint_id, sequence)`，分叉分支记录 `fork_after_sequence` 与 `created_from_branch_id`，通过递归 CTE 沿分支祖先链拼装该分支的确定性消息视图，禁止复制历史消息行 |
| 前端聊天与交互模型 | [SessionChatPage.tsx](../frontend/src/features/chat/SessionChatPage.tsx) 与 [InteractionDockCard.tsx](../frontend/src/features/chat/InteractionDockCard.tsx) 假设消息流单线且所有中断由发起人本人处理 | 重构聊天页状态为 `activeBranchId` 驱动；拆离跨角色审批待办中心（`/approvals`）；会话内区分“本人可操作交互卡片（含改参表单、计划步骤编辑）”与“跨角色等待脱敏状态卡片” |

---

## 2. 数据库 Schema 演进（`V26` 迁移）

新增迁移脚本 `V26__stage3_cross_role_interrupts_and_branching.sql`，变更如下：

### 2.1 解除旧会话级单线约束并补全分支谱系字段

```sql
-- 1. 解除 session 级单活跃 Run 限制，允许同一会话下不同分支独立执行或处于等待态（保留 uq_graph_runs_active_branch）
DROP INDEX IF EXISTS ix_graph_runs_session_active;

-- 2. 扩充 thread_branches，支持确定性祖先消息拼接与分叉元数据
ALTER TABLE thread_branches
    ADD COLUMN IF NOT EXISTS fork_after_sequence BIGINT NULL,
    ADD COLUMN IF NOT EXISTS fork_reason         VARCHAR(32) NOT NULL DEFAULT 'ROOT',
    ADD COLUMN IF NOT EXISTS metadata            JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE thread_branches
    ADD CONSTRAINT ck_thread_branches_fork_reason
    CHECK (fork_reason IN ('ROOT', 'USER_EDIT', 'USER_RETRY', 'MODEL_SWITCH', 'ADMIN_DEBUG', 'EVAL_REPLAY'));
```

### 2.2 扩充 `interrupt_tickets` 并新增审批流转审计表 `interrupt_ticket_actions`

支持跨角色路由快照、会签（`ALL`）/或签（`ANY`）、转派链与超时策略：

```sql
ALTER TABLE interrupt_tickets
    ADD COLUMN IF NOT EXISTS initiator_id          VARCHAR(128) NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    ADD COLUMN IF NOT EXISTS approval_mode         VARCHAR(16)  NOT NULL DEFAULT 'ANY',
    ADD COLUMN IF NOT EXISTS required_actor_ids    TEXT[]       NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS timeout_action        VARCHAR(24)  NOT NULL DEFAULT 'EXPIRE',
    ADD COLUMN IF NOT EXISTS escalation_policy     JSONB        NULL,
    ADD COLUMN IF NOT EXISTS summary_for_initiator VARCHAR(256) NULL,
    ADD COLUMN IF NOT EXISTS updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW();

ALTER TABLE interrupt_tickets
    ADD CONSTRAINT ck_interrupt_tickets_approval_mode
    CHECK (approval_mode IN ('ANY', 'ALL'));

ALTER TABLE interrupt_tickets
    ADD CONSTRAINT ck_interrupt_tickets_timeout_action
    CHECK (timeout_action IN ('EXPIRE', 'REJECT', 'ESCALATE'));

CREATE TABLE interrupt_ticket_actions (
    id              VARCHAR(64)  PRIMARY KEY,
    ticket_id       VARCHAR(64)  NOT NULL REFERENCES interrupt_tickets (id) ON DELETE CASCADE,
    actor_id        VARCHAR(128) NOT NULL REFERENCES users (id) ON DELETE RESTRICT,
    action_type     VARCHAR(24)  NOT NULL,
    edited_payload  JSONB        NULL,
    target_actor_id VARCHAR(128) NULL REFERENCES users (id) ON DELETE RESTRICT,
    comment         TEXT         NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_interrupt_ticket_actions_type CHECK (
        action_type IN ('APPROVE', 'EDIT_APPROVE', 'REJECT', 'REASSIGN', 'ESCALATE', 'EXPIRE', 'CANCEL')
    )
);
CREATE INDEX ix_interrupt_ticket_actions_ticket
    ON interrupt_ticket_actions (ticket_id, created_at ASC);
```

### 2.3 补全 `tool_call_audit` 双版本审批字段与 `conversation_messages_view` 分支索引

- 核对并补齐 `tool_call_audit` 中 `proposed_arguments`、`approved_arguments`、`approved_by`、`approved_at`、`ticket_id` 字段及按 `ticket_id` 的索引，确保审批改参双版本审计落盘。
- 在 `conversation_messages_view` 上建立 `(thread_id, branch_id, checkpoint_id)` 索引，支持前端直接从任意消息定位对应的 `checkpoint_id` 执行分叉。

---

## 3. 后端内核与领域服务设计

### 3.1 `InterruptRoutingResolver` 与跨角色中断状态机

新增模块 `com.athena.graph.interrupt`：

1. **路由解析器 `InterruptRoutingResolver`**：
   - 在 `LeasedCheckpointStore.commitInterrupt` 写入 `interrupt_tickets` 前，通过注入的 `InterruptRoutingResolver` 将 `InterruptSpec.routingPolicy` 解析为 `ResolvedInterruptRoute(assignedActorIds, assignedRoleIds, approvalMode, requiredActorIds, expiresAt, timeoutAction, summaryForInitiator)`。
   - 支持四类路由模式（依托现有 [org](../backend/src/main/java/com/athena/org) 域表 `users`、`departments`、`user_departments`、`dept_admin_scopes`）：
     - `SESSION_OWNER`：绑定 `initiatorId`。
     - `INITIATOR_MANAGER`：查询发起人所属主部门（`user_departments`）及 `dept_admin_scopes` 覆盖该部门的部门管理员；若部门无管理员，沿 `departments.parent_id` 向上回溯直至命中或回退至 `SUPER_ADMIN` 角色组。
     - `ROLE_GROUP`：解析为 `assignedRoleIds`（如 `DEPT_ADMIN`、`SUPER_ADMIN`）及可选部门范围限定。
     - `EXPLICIT_USERS`：绑定显式用户列表，读取 `approval_mode`（`ANY` 或签 / `ALL` 会签）。
   - 生成面向发起人的脱敏提示 `summary_for_initiator`（如“等待部门审批人处理”），隐藏敏感路由细节。

2. **统一决策服务 `ApprovalTicketService`**：
   - 鉴权：加载票据后校验当前操作人满足 `actorId ∈ assigned_actor_ids` 或 `userRole ∈ assigned_role_ids`；支持 `REASSIGN`（转派给指定具备相应权限的用户，更新 `assigned_actor_ids` 并追加 `interrupt_ticket_actions`）。
   - 并发互斥：使用 `SELECT ... FROM interrupt_tickets WHERE id = ? FOR UPDATE` 锁定票据行。
   - 状态收敛：
     - 或签（`ANY`）：首个有效 `APPROVE` / `EDIT_APPROVE` / `REJECT` 立即终结票据状态。
     - 会签（`ALL`）：任意 `REJECT` 立即终结票据为 `REJECTED`；`APPROVE` / `EDIT_APPROVE` 记录至 `interrupt_ticket_actions`，仅当 `required_actor_ids` 全部同意后终结票据（会签场景下若存在改参，以最终版本为准并要求其余审批人重新确认或由 `editable_schema` 限制仅单人审批允许改参）。
   - 唤醒图执行：同一事务内锁定同 `run_id` 下全部票据；当该 Run 下所有 `PENDING` 票据均已收敛时，汇总所有票据决策构造 `resumePayloads` 与 `interruptNamespaces`，将 `graph_runs` 状态从 `WAITING_FOR_INTERACTION` 置回 `QUEUED`（`trigger_type = RESUME_INTERRUPT`），并发布队列唤醒事件。

3. **超时调度器 `InterruptTimeoutScheduler`**：
   - 定时扫描 `ix_interrupt_tickets_pending_expires` 中 `expires_at <= NOW()` 的 `PENDING` 票据（`FOR UPDATE SKIP LOCKED`）。
   - 按 `timeout_action` 执行：
     - `EXPIRE` / `REJECT`：将票据置为 `EXPIRED` / `REJECTED`，写入 `interrupt_ticket_actions`，若同 Run 无剩余 `PENDING` 票据则唤醒 Run 走拒批分支或终止 Run。
     - `ESCALATE`：依据 `escalation_policy` 重新计算审批人并延长 `expires_at`，记录 `ESCALATE` 动作并推送新待办通知。

### 3.2 审批改参安全闭环贯通

打通 [ApprovalRoutingInterceptor.java](../backend/src/main/java/com/athena/graph/middleware/tool/ApprovalRoutingInterceptor.java) 与 [PostEditRevalidationInterceptor.java](../backend/src/main/java/com/athena/graph/middleware/tool/PostEditRevalidationInterceptor.java) 在真实执行链路中的四步闭环：

1. **可编辑字段掩码生成**：`ApprovalRoutingInterceptor` 保持现有 `stripLockedFields`，从 `inputSchema` 剔除 `athena.security.identity-bound-params` 对应的受保护字段，生成 `editable_schema` 存入票据。
2. **改参提交预处理**：`ApprovalTicketService` 接收 `EDIT_APPROVE` 请求时，只接受 `editable_schema.properties` 内声明的字段覆盖，直接拒绝提交请求中包含受保护身份字段或未声明字段的篡改载荷（返回 `422 editable_field_violation`）。
3. **恢复期二次校验与身份重绑定**：
   - 在 [ConversationGraphFactory.java](../backend/src/main/java/com/athena/graph/topology/ConversationGraphFactory.java) 的 `runSingleToolExec` 恢复路径中，读取 `resumePayload`：
     - 若为 `REJECTED` / `EXPIRED`，不调用工具，直接返回结构化拒批工具结果写回 `canonical_history`。
     - 若为 `APPROVED`，标记 `invocation.approved(true)` 并进入拦截器链。
     - 若为 `EDITED_APPROVED`，以修订后参数构造 `ToolInvocation`，标记 `resumedAfterEdit = true`、`approved = false`（或在风险升级规则命中新阈值时由 `PostEditRevalidationInterceptor` 强制二次中断）。
   - `PostEditRevalidationInterceptor` 按序执行：
     1. 针对完整 `inputSchema` 执行 JSON Schema 校验；
     2. 调用 `IdentityBindingPort` 强制以**原始任务发起人**（`initiatorId`）身份覆写受保护字段；
     3. 调用 `ResourceAccessPort` 重新核验发起人实时 RBAC 权限（防范审批等待期间权限漂移）；
     4. 重新匹配 `CapabilityPolicy.matchApprovalOverride`；若修订后的参数触发更高风控规则（如金额/影响范围超过原审批组上限），抛出新的 `ToolApprovalInterruptException` 触发升级审批。
4. **双版本审计落盘**：工具执行完成后，`tool_call_audit` 同步记录 `proposed_arguments`（模型原始入参）、`approved_arguments`（改参后最终生效入参）、`approved_by`、`approved_at` 与 `ticket_id`。

### 3.3 全场景时间旅行与 `forkAndResume` 内核原语

新增服务 `TimeTravelService`（包路径 `com.athena.graph.timetravel`），统一支撑用户编辑消息分叉、重试/换模型、以及后续阶段 4/5 的 Admin 调试与 Eval 回放：

```java
public record ForkRequest(
        String threadId,
        String targetCheckpointId,
        String sourceBranchId,
        String branchName,
        ForkReason forkReason,
        Map<String, Object> statePatch,
        String overrideModelProfileId,
        String overrideGraphVersionId,
        boolean resumeImmediately,
        Map<String, Object> newUserInput) {
}
```

核心执行流程（单事务原子提交）：

1. **基点校验**：读取 `(threadId, "", targetCheckpointId)` 对应的 `CheckpointEntity`，校验归属权与状态合法性（不允许直接从 `INTERRUPTED` 中间冻结态无补丁分叉，除非显式传入 `statePatch` 或回退到其 `parent_checkpoint_id`）。
2. **创建新分支 `ThreadBranchEntity`**：
   - 计算 `fork_after_sequence`：查询 `targetCheckpointId` 时刻 `canonical_history` 的最大 `sequence`（或 `conversation_messages_view` 中对应最大序号）。
   - 插入新 `thread_branches` 记录：`created_from_branch_id = sourceBranchId`，`base_checkpoint_id = targetCheckpointId`，`head_checkpoint_id = targetCheckpointId`，`fork_after_sequence = maxSeq`，`status = ACTIVE`（Eval 场景为 `EVAL`）。
3. **可选 `statePatch` 注入**：
   - 若 `statePatch` 非空，校验目标 Channel 允许修补且符合 `StateCodec` 规范，直接在 `targetCheckpointId` 之上创建一个新的 `PATCH` Checkpoint（新 `checkpoint_id`，`parent_checkpoint_id = targetCheckpointId`，新写入变更 Channel 的 `checkpoint_blobs`，未变更 Channel 复用原版本号），并更新新分支的 `head_checkpoint_id`。
4. **分支切换与立即重跑**：
   - 若为用户态分叉，更新 `threads.active_branch_id = newBranch.id`。
   - 若 `resumeImmediately = true`，在新分支上创建 `graph_runs`（`trigger_type = FORK_RETRY` 或 `USER_MESSAGE`，`base_checkpoint_id = newBranch.headCheckpointId`，`model_profile_id = overrideModelProfileId`）并入队调度。
5. **分支隔离上下文压缩**：
   - 因 `working_context`（`WorkingContextView`、`EpisodeRefs`、`active_window_start_seq`、`prompt_cache_anchor`）已作为版本化 Channel 存入 `checkpoint_blobs`，新分支从 `targetCheckpointId` 加载到的上下文快照独立，后续在新分支触发 `ContextCompactionNode` 产生新的 `blobVersion`，不会污染原分支。

**祖先链消息读模型查询**：

查询指定 `branchId` 的完整消息流时，使用 PostgreSQL 递归 CTE 沿 `thread_branches.created_from_branch_id` 向上回溯至 `ROOT` 分支，每一段仅截取 `sequence <= child.fork_after_sequence` 的消息，按 `sequence ASC` 合并输出：

```sql
WITH RECURSIVE branch_chain AS (
    SELECT id, created_from_branch_id, NULL::BIGINT AS max_seq, 0 AS depth
    FROM thread_branches
    WHERE id = #{branchId} AND thread_id = #{threadId}
    UNION ALL
    SELECT p.id, p.created_from_branch_id, c.fork_after_sequence AS max_seq, c.depth + 1
    FROM thread_branches p
    JOIN branch_chain c ON p.id = c.created_from_branch_id
)
SELECT m.*
FROM conversation_messages_view m
JOIN branch_chain bc ON m.branch_id = bc.id
WHERE m.thread_id = #{threadId}
  AND (bc.max_seq IS NULL OR m.sequence <= bc.max_seq)
ORDER BY m.sequence ASC, m.id ASC;
```

每个用户消息节点同时返回其在 `thread_branches` 中以该消息对应 `checkpoint_id` 为分叉基点的兄弟分支列表（`siblingBranches`），前端可直接渲染 `< 2 / 3 >` 分支切换器。

### 3.4 `PLAN_REVIEW` 计划审阅接入

- 在 [ConversationGraphFactory.java](../backend/src/main/java/com/athena/graph/topology/ConversationGraphFactory.java) 中新增内置工具/节点能力 `propose_execution_plan`（或允许会话/Run 选项开启 `plan_mode` 路由至 [BuiltInTopologies.java](../backend/src/main/java/com/athena/graph/topology/BuiltInTopologies.java) 的 `planAndExecute` 子图）：
  - 生成结构化计划列表 `List<PlanStep(id, title, description, toolHint, enabled)>`；
  - 触发 `InterruptType.PLAN_REVIEW`，`editable_schema` 允许用户增删改步骤与调整顺序，`routing_policy = {"mode": "SESSION_OWNER"}`；
  - 用户确认或修订后，通过统一票据接口 `POST /api/v1/approvals/{ticket_id}/decision` 提交修订后的计划 JSON，恢复图执行并将修订后计划写入 `plan` Channel。

---

## 4. REST API 与 SSE 协议重构

### 4.1 API 路由契约

移除旧 `POST /api/v1/sessions/{session_id}/runs/{run_id}/interactions/submit`，统一升级为三组资源路由：

| 路由 | 权限 | 说明 |
| :--- | :--- | :--- |
| `GET /api/v1/threads/{thread_id}/branches` | 会话用户 / `SuperAdmin` | 返回该 Thread 下分支树结构、活跃分支 ID 及各分叉点映射 |
| `POST /api/v1/threads/{thread_id}/branches/{branch_id}/activate` | 会话用户 | 切换 `threads.active_branch_id` 并返回该分支最新消息快照与活跃 Run |
| `GET /api/v1/threads/{thread_id}/branches/{branch_id}/messages` | 会话用户 / `SuperAdmin` | 基于祖先链 CTE 返回指定分支的完整消息流（每条消息携带 `checkpoint_id` 与兄弟分支信息） |
| `POST /api/v1/threads/{thread_id}/runs` | 会话用户 | 在指定 `branch_id`（默认当前活跃分支）发起新 Run |
| `POST /api/v1/threads/{thread_id}/fork` | 会话用户 / `SuperAdmin` | 统一时间旅行入口：基于 `target_checkpoint_id` 创建新分支，支持 `state_patch`（仅 `SuperAdmin`）、`override_model_profile_id`、`new_user_input` 与 `resume_immediately` |
| `GET /api/v1/approvals/inbox` | 登录用户 | 查询当前用户个人及所属角色组名下 `PENDING` / 已处理票据列表，支持按 `status`、`interrupt_type` 分页与未读计数 |
| `GET /api/v1/approvals/{ticket_id}` | 命中路由审批人 / 发起人（脱敏） / `SuperAdmin` | 查询票据详情、可编辑 Schema、模型原始参数、脱敏业务摘要与 `interrupt_ticket_actions` 流转历史 |
| `POST /api/v1/approvals/{ticket_id}/decision` | 命中路由审批人 | 提交 `APPROVE` / `EDIT_APPROVE` / `REJECT` / `REASSIGN`，附带 `edited_payload` / `target_actor_id` / `comment` 与幂等 `request_id` |

`SessionController` 的会话详情接口同步返回 `thread_id` 与 `active_branch_id`，使前端无须额外往返即可衔接 `threads` API。

### 4.2 SSE 事件帧扩展

在既有 [RedisGraphStreamSink.java](../backend/src/main/java/com/athena/run/graph/RedisGraphStreamSink.java) 的 `updates` 模式中新增三类标准化帧：

- `interrupt_created`：携带 `ticket_id`、`interrupt_type`、`is_self_actionable`（当前订阅用户是否命中审批路由）、`summary_for_initiator`、`editable_schema`、`expires_at`。
- `interrupt_resolved`：携带 `ticket_id`、`status`（`APPROVED` / `EDITED_APPROVED` / `REJECTED` / `EXPIRED`）、`resolved_by_display_name`、`remaining_pending_count`。
- `branch_head_updated`：携带 `branch_id`、`head_checkpoint_id`、`active_branch_id`。

同时增加审批待办轻量通知通道（基于现有 Redis Pub/Sub 推送 `approvals:user:{userId}`，或在全局壳层轮询 `GET /api/v1/approvals/inbox?summary=true`），用于驱动侧边栏待办角标更新。

---

## 5. 前端工作台重构方案

### 5.1 新增跨角色审批待办中心（`/approvals`）

- 在 [AppRoutes.tsx](../frontend/src/app/AppRoutes.tsx) 注册懒加载路由 `/approvals` 与 `/approvals/:ticketId`；在侧边栏导航（[navigation.ts](../frontend/src/app/shell/navigation.ts)）新增“审批待办”入口及实时待处理数量角标。
- 新增特性目录 `frontend/src/features/approvals/`：
  - `ApprovalsInboxPage.tsx`：支持“待我处理 / 我发起的 / 已处理”三个标签页，按中断类型（工具审批、计划审阅、人工任务、未知副作用确认）筛选，展示剩余超时倒计时。
  - `ApprovalTicketDetailDrawer.tsx`：
    - 展示发起人信息、会话上下文摘要、工具名称与模型原始参数（只读对照）；
    - 基于 `editable_schema` 动态渲染可编辑表单组件（受保护身份字段不展示输入控件，标注“系统锁定”）；
    - 提供“通过”、“修改参数并通过”（展示字段 Diff 二次确认）、“驳回”（必填原因回流给模型修正）与“转派”（选择同域审批人）四个操作；
    - 展示 `interrupt_ticket_actions` 流转与会签进度条。

### 5.2 会话分支交互视图重构（`frontend/src/features/chat/`）

- **状态模型升级**：将 [useSessionChatController.ts](../frontend/src/features/chat/useSessionChatController.ts) 切换为 `(threadId, activeBranchId)` 驱动；消息列表由 `GET /api/v1/threads/{threadId}/branches/{branchId}/messages` 驱动，移除旧单线拼接逻辑。
- **分支切换与时间旅行操作**：
  - 在 [ChatMessageRow.tsx](../frontend/src/features/chat/ChatMessageRow.tsx) 的用户消息底部渲染分支导航控件 `< 2 / 3 >`（当存在兄弟分支时显示），点击调用 `activate` 切换分支并加载对应历史。
  - 用户消息支持“编辑并重发”（基于前驱 `checkpoint_id` 调用 `fork` 创建新分支并输入新文本）；助手消息支持“重试”与“切换模型重跑”（均调用 `fork` 生成新分支，保留原回答对比）。
- **中断卡片重构（[InteractionDockCard.tsx](../frontend/src/features/chat/InteractionDockCard.tsx)）**：
  - 所有提交动作统一改为调用 `POST /api/v1/approvals/{ticket_id}/decision`。
  - 当 `is_self_actionable === false`（跨角色审批）时，渲染只读等待卡片，展示 `summary_for_initiator`（如“等待部门审批人处理”）、超时倒计时与取消按钮，隐藏审批操作按钮。
  - 当 `interrupt_type === 'TOOL_APPROVAL'` 且 `is_self_actionable === true` 时，复用 `EditableSchemaForm` 支持会话内直接改参审批。
  - 当 `interrupt_type === 'PLAN_REVIEW'` 时，渲染 `PlanReviewCard`，支持增删步骤、修改步骤描述、拖拽/上下移动排序后一键确认执行或驳回重规划。

---

## 6. 实施顺序与里程碑

按前后端依赖线性拆分为 5 个子迭代：

1. **子迭代 3.1：Schema 与分支内核基座**
   - 落地 `V26` 迁移；更新 `ThreadBranchEntity`、`InterruptTicketEntity`、新增 `InterruptTicketActionEntity` 与 MyBatis Mapper。
   - 实现 `TimeTravelService.forkAndResume` 与祖先链 CTE 消息查询，完成分叉隔离上下文压缩的后端集成测试。
2. **子迭代 3.2：跨角色路由与改参安全闭环**
   - 实现 `InterruptRoutingResolver`（接入 `org` 模块）、`ApprovalTicketService`、`InterruptTimeoutScheduler`。
   - 在 `ConversationGraphFactory` 与 `PostEditRevalidationInterceptor` 贯通 `EDITED_APPROVED` 恢复路径、身份重绑定、二次 RBAC、风控升级与双版本 `tool_call_audit`。
3. **子迭代 3.3：统一 REST API、SSE 升级与 `PLAN_REVIEW`**
   - 新增 `ThreadBranchController` 与 `ApprovalTicketController`，移除旧 `interactions/submit` 端点；升级 `updates` SSE 事件帧。
   - 接入 `PLAN_REVIEW` 计划审阅中断与恢复链路。
4. **子迭代 3.4：前端审批待办中心与会话分支重构**
   - 实现 `/approvals` 页面、动态可编辑表单组件、会话内分支切换/编辑分叉/换模型重跑、跨角色等待态卡片与 `PlanReviewCard`。
5. **子迭代 3.5：集成测试与全链路 E2E 验收**
   - 补齐后端无 Mock 集成测试与前端文档驱动 E2E 测试，执行静态检查与全量回归。

---

## 7. 测试与验收方案

遵循无 Mock 集成测试与文档驱动 E2E 测试原则：

### 7.1 后端集成测试（基于真实 PostgreSQL + Redis + Spring 容器）

1. **跨角色路由与并发互斥测试**：
   - 验证 `SESSION_OWNER`、`INITIATOR_MANAGER`（含部门向上回溯）、`ROLE_GROUP`、`EXPLICIT_USERS`（`ANY` 或签并发抢占仅首个生效、`ALL` 会签全员通过后唤醒）。
   - 验证 `REASSIGN` 转派后原审批人失去权限、新审批人可决策；验证 `InterruptTimeoutScheduler` 的 `EXPIRE`、`REJECT` 与 `ESCALATE` 行为。
2. **审批改参安全闭环测试**：
   - 提交包含锁定身份字段（如 `operator_id`、`applicant_no`）的改参请求，验证被 `422` 拦截。
   - 审批人 B 合法修改业务参数并通过后，验证 `PostEditRevalidationInterceptor` 强制绑定原始发起人 A 的身份字段、校验发起人 A 的实时 RBAC 权限、并在 `tool_call_audit` 留存原始/修订双版本参数。
   - 审批等待期间吊销发起人 A 的资源权限，恢复时验证返回 `post_edit_access_denied` 而非越权执行。
   - 改参后触发更高风险阈值，验证自动产生二次升级审批中断。
3. **全场景时间旅行与分支隔离压缩测试**：
   - 在第 3 轮对话后从第 1 轮 `checkpoint_id` 执行 `forkAndResume`，验证新分支祖先消息与原分支在第 1 轮前一致、第 2 轮起完全独立。
   - 在分支 B 触发 `ContextCompactionNode` 更新 `WorkingContextView` 后，验证分支 A 的 `WorkingContextView`、`EpisodeRefs` 与后续对话不受影响。
   - 管理员传入 `statePatch` 分叉重跑，验证生成独立 Patch Checkpoint 且原分支历史不可变。

### 7.2 端到端（E2E）验收场景

1. **跨人审批改参 E2E**：员工 A 发起触发高风险工具的对话 → A 界面显示脱敏等待状态 → 部门主管 B 登录进入 `/approvals` 查看待办 → 修改业务参数并提交“改参通过” → A 界面通过 SSE 实时恢复执行并输出最终结果 → 审计表可查双版本参数与审批人 B。
2. **会话分支与时间旅行 E2E**：员工 A 完成多轮对话 → 编辑第 1 条用户消息并分叉重跑 → 界面出现 `< 2 / 2 >` 分支切换器 → 切换回分支 1 验证历史消息与上下文完整保留 → 在分支 2 对助手回复执行“切换模型重跑”生成分支 3。
3. **计划审阅 E2E**：发起复杂任务触发 `PLAN_REVIEW` → 前端删除 1 个步骤并修改 1 个步骤描述后确认 → 图引擎按修订后计划执行后续节点。

---

## 8. 前提条件与工程风险

1. **组织汇报关系数据依赖**：`INITIATOR_MANAGER` 依赖 `user_departments` 与 `dept_admin_scopes` 的完整配置；若用户未归属任何部门或整条部门树无管理员，需在路由配置中明确兜底角色（默认 `SUPER_ADMIN`），避免票据悬空无审批人。
2. **分支删除与外键约束**：`thread_branches.created_from_branch_id` 存在自引用外键（`ON DELETE RESTRICT`）；用户侧只允许归档（`ARCHIVED`）分支，不允许物理删除非叶子分支，避免破坏子分支的祖先链消息查询。
3. **跨版本 Checkpoint 分叉兼容**：用户对历史会话执行分叉时，默认沿用原 `Checkpoint` 绑定的 `graph_version_id`；仅当管理员显式指定 `overrideGraphVersionId` 时才执行跨版本重放，并要求目标 Channel 的 `StateCodec` 支持历史 `schema_version` 向前反序列化。
4. **旧接口下线同步**：推翻 `interactions/submit` 属于破坏性接口变更，需在同一发布窗口内同步更新前端调用与自动化测试，不保留双轨兼容层。
