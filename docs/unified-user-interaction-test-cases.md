# 用户输入与工具审批统一交互测试用例设计

## 1. 范围与依据

本文档依据 [用户输入与工具审批统一交互设计](./unified-user-interaction-design.md) 与统一停靠卡片改造结果编写，覆盖统一等待状态、统一待处理项模型、批量提交事务、幂等与完整性校验、主子 Run 投影、停靠卡片交互与端到端流程，共 49 条用例。

测试范围：

- 数据库迁移：`waiting_for_input`、`waiting_for_approval` 与 `run_waiting_for_input`、`run_waiting_for_approval` 的历史数据迁移，状态约束、操作枚举约束和活跃 Run 唯一索引重建。
- 后端执行链路：同轮混合工具调用的单次挂起、批量提交、恢复执行、工具审批决策落库、用户输入消息与工具结果落库。
- 接口与事务：`pending_interactions` 聚合投影、批量提交请求校验、沙盒脚本哈希校验、单事务回滚、幂等重放、并发提交。
- 父子 Run：子 Run 统一等待态投影、提交后的父 Run 通知、多个子 Run 的待办隔离。
- 前端与端到端：状态与 SSE 解析、统一停靠卡片挂载与分页、审批安全投影、输入题型、跳过、折叠、快捷键与输入法组合态处理、草稿与提交锁、主子任务统一通道、输入器锁定与一次性提交。
- 受影响回归：普通工具轮次不挂起、等待态取消、活跃 Run 过滤与评测 Run 清理。

不纳入本文档：具体工具的远程业务副作用、LLM 回答质量评测、与统一交互无关的界面视觉规范。

## 2. 验收契约基线

### 2.1 状态、事件与接口

| 项目 | 验收值 |
| --- | --- |
| 统一等待状态 | `waiting_for_user_action` |
| 统一挂起事件 | `run_waiting_for_user_action` |
| 决策事件 | `tool_approval_decided`、`input_request_answered`、`run_queued` |
| 批量提交接口 | `POST /api/v1/sessions/{session_id}/runs/{run_id}/interactions/submit` |
| 批量提交操作记录 | `run_requests.operation = submit_interactions` |
| 历史操作兼容 | `answer`、`decide_tool_approval` 保留读取，新提交不再写入 |
| 旧单条接口 | `POST .../input-requests/{input_request_id}/answer` 与 `POST .../tool-calls/{call_id}/approval` 已移除 |
| 成功响应 | HTTP 200，`RunResponse`；首次提交 `status = queued`、`replayed = false`、`pending_interactions = []` |
| 幂等重放响应 | HTTP 200，`replayed = true`，不产生新的状态迁移、消息、决策、事件或幂等记录 |
| 错误响应 | `{"detail":"<错误码>"}`；参数与绑定错误返回 400/422，状态、哈希与幂等冲突返回 409，资源不存在或越权返回 404 |

### 2.2 批量提交请求

全局 JSON 使用 snake_case。`approvals` 与 `inputs` 均可省略或传空数组，二者不能同时为空。

```json
{
  "request_id": "req_uui_mixed_001",
  "approvals": [
    {
      "call_id": "call_apv_1",
      "decision": "approve",
      "expected_script_sha256": "<脚本审批哈希>"
    }
  ],
  "inputs": [
    {
      "input_request_id": "inpreq_xxx",
      "text": "生产环境"
    }
  ]
}
```

`expected_script_sha256` 仅对 `approve` 状态的沙盒脚本执行调用生效。`reject` 不要求提供哈希，也不校验哈希。

### 2.3 统一待处理项

| 字段 | `type = tool_approval` | `type = user_input` |
| --- | --- | --- |
| `id` | 工具调用的 `call_id` | 输入请求的 `input_request_id` |
| `protocol_tool_call_id` | 协议层工具调用 ID | 提问工具调用的协议层 ID |
| `tool_name` | 被审批工具名称 | `request_user_input` |
| `approval_payload` | 审批卡片投影，非空 | `null` |
| `input_payload` | `null` | 包含 `input_request_id`、`question_message_id`、`question_text`、`options`、`allow_multiple`、`created_at` |

`pending_interactions` 仅由当前处于 `waiting_for_user_action` 且属于当前 Run 的待办生成。审批卡片与输入表单渲染所需的字段分别从 `approval_payload` 与 `input_payload` 读取。

### 2.4 错误码基线

| HTTP 状态 | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `run_interactions_invalid` | `request_id`、审批项或输入项字段非法，或回答超过长度上限 |
| 400 | `run_interactions_empty` | `approvals` 与 `inputs` 同时为空 |
| 400 | `run_interactions_duplicate_item` | 同一列表内出现重复的 `call_id` 或 `input_request_id` |
| 400 | `run_interactions_batch_mismatch` | 提交集合缺失、多余、未知或来自其他 Run |
| 409 | `run_not_waiting_for_user_action` | 新提交到达时 Run 不处于统一等待态 |
| 409 | `sandbox_approval_hash_mismatch` | 沙盒批准缺失哈希或与当前脚本哈希不一致 |
| 409 | `run_request_conflict` | 相同 `request_id` 对应不同请求指纹 |
| 422 | `request_invalid` | JSON 无法解析、枚举值非法或存在未知字段 |
| 404 | `session_not_found`、`run_not_found` | 会话或 Run 不存在、已删除或不属于当前用户 |

### 2.5 停靠卡片变更与契约对齐说明

本版用例按已完成的停靠卡片改造更新，以下基线取代设计文档 §4、§5.2 原文中的“主对话区与子任务展开区并列展示”描述。

1. **统一停靠卡片**：主任务与子智能体的审批、输入及混合挂起全部进入 `InteractionDockCard`。卡片固定在 `SessionComposer` 正上方，单卡分页展示，子智能体项带来源徽标；旧 `PendingInteractionsPanel`、`WaitingInputBanner`、`ToolApprovalPanel`、`SubagentHitlPanels` 与主输入框双轨回答已移除。
2. **审批与输入交互**：审批统一使用编号选项“1 确认执行 / 2 拒绝执行”，选中后由底部主操作按钮提交；输入支持单选、多选、末行自定义回答与“跳过”；安全投影缺失、`can_approve = false` 或沙盒哈希缺失时禁止批准。新增字段与行为以 UUI-31 至 UUI-44 为验收目标。
3. **脚本哈希字段名**：设计文档请求示例使用 `expected_script_sha`；后端 DTO、OpenAPI 生成类型与前端请求使用 `expected_script_sha256`，后端同时接受旧别名 `expected_script_sha`。UUI-05、UUI-20 使用 OpenAPI 规范字段 `expected_script_sha256`，设计文档示例字段需同步。
4. **输入应答字段已对齐**：OpenAPI 的 `UserInputAnswerItem`、前端批量提交请求与后端 DTO 均只包含 `input_request_id`、`text`，不再携带 `input_file_ids`；UUI-05、UUI-17、UUI-36、UUI-45 验证该契约。

### 2.6 停靠卡片交互基线

| 项目 | 验收基线 |
| --- | --- |
| 挂载与标识 | 位于底部吸底区的 `SessionComposer` 正上方，`section#interaction-dock-card`，`aria-label = 待处理交互`；组件使用 `React.memo`，流式文本增量更新不触发无意义重渲染 |
| 分组与顺序 | 主任务组在前；子智能体组按 `task_index` 升序追加；每组只包含本 Run 的待办；同一 Run 的 `pending_interactions` 与旧 `pending_subagent_approvals`、`pending_subagent_inputs` 重复描述同一项时只保留一份 |
| 单卡分页 | 所有待办合并为单一序列，同一时刻只渲染当前 1 项；待办总数大于 1 时顶部显示“上一项 / x / N / 下一项切换”分页控件；每组待办数大于 1 时底部显示该组“本批次已完成 x / y”；无任何待办时不渲染卡片 |
| 来源标识 | 当前项属于子智能体组时显示“来自：#`task_index` 子代理名称”，并在存在任务摘要时显示“任务：摘要”；主任务组不显示来源徽标 |
| 审批投影 | 普通工具只展示白名单 `formatted_arguments`，超过 4 项默认折叠并可展开；技能只使用 `SafeSkillProjection` 或安全阻断提示；沙盒只使用 `SafeSandboxCodePreview` 与安全投影；`hidden_argument_count > 0` 时显示隐藏参数数量，不渲染原始未允许参数 |
| 审批选项 | 使用编号按钮“1 确认执行 / 2 拒绝执行”；选择仅更新本地草稿，底部主操作“提交”后发送；沙盒批准时 `expected_script_sha256` 等于当前 `safe_sandbox_projection.script_sha256`，拒绝不携带哈希 |
| 输入题型 | 有预设选项时按原顺序显示编号选项及末行“其他（自定义回答）”内联文本框；`allow_multiple = true` 时可多选并显示“可多选”；无预设选项时只显示自由输入框 |
| 答案格式 | 单选只保留一个选项或自定义文本；多选按原选项顺序以“、”拼接已选项，已选自定义文本追加在末尾；自由输入与自定义文本去除首尾空白后作为回答；空白回答不计为完成 |
| 跳过 | 仅用户输入项显示“跳过”，审批项不显示；点击或在其按钮上按 Enter 后以固定文本 `跳过此问题，请自行决定` 完成当前输入项；同组仍有其他未完成项时推进到下一个未完成项且不发送请求，当前项为最后缺项时立即以完整批次提交 |
| 主操作按钮 | 当前项未完成时按钮为“提交”且禁用；当前项已完成且同组存在其他未完成项时按钮为“下一项”，点击推进到该组下一个未完成项，不发送请求；当前项已完成且同组全部完成时按钮为“提交”且启用；跨组切换使用顶部分页控件，不触发提交 |
| 折叠展开 | 右上角只提供折叠/展开按钮，不提供关闭按钮；折叠后显示单行紧凑提示、待办总数或摘要，子智能体保留来源徽标；折叠保留草稿；按 Esc 折叠；折叠状态下数字键与 Enter 不触发选择或提交；新的待处理集合从空变为非空时自动展开 |
| 全局快捷键 | 焦点不在输入框、按钮、链接等交互控件上且卡片展开、未处于提交中时：数字键 `1` 至 `9` 选择当前项对应编号选项，`Enter` 触发当前主操作，`Esc` 折叠；`Ctrl`、`Meta`、`Alt` 组合不触发；IME 组合态不触发 |
| 输入框快捷键 | 自定义回答文本框中 `Enter` 触发当前主操作，`Shift + Enter` 换行，`Alt + Enter` 与 IME 组合态不触发；`isComposing = true` 或 `keyCode = 229` 时不提交也不推进，数字与其他字符按普通文本输入 |
| 焦点隔离 | 焦点位于跳过、折叠、审批选项等按钮时，浏览器原生 Enter 只执行该控件动作；全局 Enter 与数字快捷键不抢占 |
| 提交与锁 | 每次提交只针对当前组，载荷包含该组全部审批与输入，不含其他 Run 的项；请求在途时当前组按钮与控件禁用并显示“正在提交…”；同一组重复点击、双击与键盘不产生第二个请求；成功后清除该组并刷新运行状态，其他组可独立操作 |
| 失败处理 | 当前组错误显示在卡片主体下方；失败后保留全部草稿并解除在途锁；相同载荷重试复用 `request_id`，变更任一决策或回答后使用新键；409 批次不一致触发权威同步并清理已失效草稿 |
| 子任务入口 | 子任务卡片与详情抽屉的“前往处理 / 前往补充”调用统一跳转：展开卡片、定位到目标子 Run 的第一个未完成项并滚动到 `#interaction-dock-card`；详情抽屉跳转后关闭 |
| 输入器锁定 | 存在任一主任务或子任务待办时，`SessionComposer` 禁止发送消息与上传附件，提示先完成上方待处理项，发送按钮显示等待提示；“停止任务”按钮保留；全部待办清除后按新的 Run 状态恢复输入规则 |

## 3. 测试策略与公共夹具

### 3.1 执行层次

| 层次 | 标识 | 执行方式 |
| --- | --- | --- |
| 数据迁移与数据库约束 | `MIG` | 在独立 PostgreSQL schema 上先迁移至 V20，写入历史数据后执行 V21，校验数据、约束与索引 |
| 后端集成 | `B-PG` | 使用真实 PostgreSQL、Flyway、MyBatis Mapper、`RunService`、`ToolRoundCoordinator`、`RunExecutor` 与真实事务；涉及队列、租约和 SSE 的用例同时启用真实 Redis；LLM、MCP 及工具执行通过本地可控辅助服务或测试工具提供确定性响应 |
| 前端组件与状态 | `C-UI` | Vitest、Testing Library 渲染真实 `SessionChatPage`、`InteractionDockCard`、`SessionComposer`、`SubagentTaskGroup` 与 Hook，网络边界返回受控响应；覆盖分页、安全投影、输入题型、跳过、折叠、快捷键、IME、提交锁、失败恢复、缓存更新与状态归约 |
| 浏览器端到端 | `E2E` | Playwright 驱动真实前端、真实后端、PostgreSQL 与 Redis；通过可控 LLM 响应生成固定工具批次，业务接口不做路由替换；可读取数据库或接口核对状态 |

后端集成测试不使用 Mock 替代数据库、事务或 Mapper。前端组件测试仅在 HTTP 边界提供受控响应。

### 3.2 公共夹具

| 名称 | 说明 |
| --- | --- |
| 用户与归属 | `usr_owner` 为普通成员，`usr_other` 为另一普通成员；`ses_uui` 仅归 `usr_owner`；`usr_other` 的会话归 `usr_other` |
| 普通工具轮次 | LLM 同轮返回 `call_ok_1`、`call_ok_2` 等无需审批的工具调用，执行次数由测试工具记录 |
| 待审批工具 | `call_apv_1`、`call_apv_2`、`call_apv_3` 为需要人工审批且默认不具 sandbox 类型的工具；审批前执行次数为 0 |
| 沙盒工具 | `call_sbx_1` 为 `sandbox_execute`，脚本内容为 `S`，规范哈希为 `H = sha256(S)` |
| 用户输入工具 | `call_ask_1` 为 `request_user_input`，参数 `question = "请选择发布环境"`、`options = ["测试环境", "生产环境"]`、`allow_multiple = false`；需要多选时使用 `options = ["华东", "华南", "华北"]`、`allow_multiple = true` |
| 子智能体委派 | `call_dispatch_1` 为 `dispatch_subagents`，任务为确定性子任务 `子任务 A`、`子任务 B` |
| 请求键 | 每个独立场景使用独立 `request_id`，例如 `req_uui_07_submit`；需要验证冲突时复用同一键 |

混合批次默认包含 `call_apv_1`、`call_ask_1`、`call_ok_1` 三个调用；纯审批批次默认包含 `call_apv_1`、`call_apv_2`、`call_apv_3`。

### 3.3 公共核对项

- Run 状态以数据库 `runs.status` 与 GET 详情返回值为准。
- 审批决策核对 `run_tool_calls.status`、`approval_decision`、`approval_decided_at`、`finished_at`、`error_code`、`outcome`。
- 用户输入核对 `run_input_requests.status`、`answer_message_id`、`answered_at`、`closed_at`，以及 `conversation_messages` 中提问与回答消息、`execution_messages` 中对应 `TOOL` 结果消息。
- 事件核对 `run_events` 的类型、数量、负载与顺序；失败场景的事件数量保持不变。
- 幂等核对 `run_requests` 中相同作用域与 `request_id` 的记录数量、`operation` 与 `request_fingerprint`。

## 4. 用例汇总

| 编号 | 标题 | 优先级 | 层次 | 依据 |
| --- | --- | --- | --- | --- |
| UUI-01 | 存量等待状态、事件与历史操作迁移 | P0 | MIG | §2.1 |
| UUI-02 | 状态约束、操作枚举约束与活跃唯一索引 | P0 | MIG | §2.1、§3.3 |
| UUI-03 | 统一待处理项聚合投影字段 | P0 | B-PG | §2.2、§3.2、§3.3 |
| UUI-04 | 状态枚举、OpenAPI 与旧端点收敛 | P0 | B-PG | §2.1、§3.2、§4 |
| UUI-05 | 批量提交 HTTP 有效请求契约 | P0 | B-PG | §3.2 |
| UUI-06 | 统一挂起事件与细粒度决策事件 | P1 | B-PG | §2.1、§3.1、§3.2 |
| UUI-07 | 纯工具审批批次的批准、拒绝与恢复执行 | P0 | B-PG | §2.3、§3.1、§3.2、§5.1 |
| UUI-08 | 纯用户输入批次的挂起、应答与恢复执行 | P0 | B-PG | §2.3、§3.1、§3.2、§5.1 |
| UUI-09 | 混合批次一次挂起与各类调用落库 | P0 | B-PG | §1.2、§2.3、§3.1、§5.1 |
| UUI-10 | 混合批次批量提交与恢复执行 | P0 | B-PG | §1.2、§3.1、§3.2、§5.1 |
| UUI-11 | 无交互普通工具轮次不挂起 | P1 | B-PG | §3.1 |
| UUI-12 | 等待态取消与迟到批量提交 | P1 | B-PG | §2.1、§3.2 |
| UUI-13 | 混合批次中的子智能体委派延后派发 | P1 | B-PG | §3.1 |
| UUI-14 | 缺少部分审批项的整批拒绝 | P0 | B-PG | §2.3、§3.2、§5.1 |
| UUI-15 | 缺少输入项且审批已齐全的整批拒绝 | P0 | B-PG | §2.3、§3.2、§5.1 |
| UUI-16 | 未知项、跨 Run 项、重复项与空批次 | P0 | B-PG | §3.2、§5.1 |
| UUI-17 | 请求字段格式、未知字段与长度边界 | P1 | B-PG | §3.2 |
| UUI-18 | 非统一等待态的新提交被拒 | P0 | B-PG | §2.3、§3.2、§5.1 |
| UUI-19 | 认证与 Run 归属隔离 | P0 | B-PG | §3.2 |
| UUI-20 | 沙盒脚本哈希正确的批准与无需哈希的拒绝 | P0 | B-PG | §2.3、§3.2 |
| UUI-21 | 沙盒哈希失配触发整批事务回滚 | P0 | B-PG | §2.3、§3.2、§5.1 |
| UUI-22 | 相同幂等键与相同载荷的重放 | P0 | B-PG | §3.2、§5.1 |
| UUI-23 | 相同幂等键对应不同载荷或不同 Run | P0 | B-PG | §3.2、§5.1 |
| UUI-24 | 并发提交相同幂等键与相同载荷 | P1 | B-PG | §3.2、§5.1 |
| UUI-25 | 并发提交不同幂等键操作同一 Run | P1 | B-PG | §3.2、§5.1 |
| UUI-26 | 子 Run 混合批次挂起与父 Run 投影 | P0 | B-PG | §3.1、§3.3、§5.1 |
| UUI-27 | 子 Run 提交、父 Run 通知与全链路恢复 | P0 | B-PG | §3.2、§3.3、§5.1 |
| UUI-28 | 多个子 Run 同时等待时的待办隔离 | P1 | B-PG | §3.3、§5.1 |
| UUI-29 | 统一等待状态、活动判定与 SSE 归约 | P1 | C-UI | §2.1、§4 |
| UUI-30 | 挂起事件刷新与断线快照恢复 | P1 | C-UI | §4、§5.2 |
| UUI-31 | 停靠位置、单卡分页与空态 | P0 | C-UI | 停靠改造 1 |
| UUI-32 | 审批卡片安全投影与不可批准项 | P0 | C-UI | 停靠改造 1 |
| UUI-33 | 用户输入题型、草稿与答案格式 | P1 | C-UI | 停靠改造 1 |
| UUI-34 | 主操作按钮门禁与“下一项 / 提交”切换 | P0 | C-UI | 停靠改造 1 |
| UUI-35 | 用户输入跳过语义与默认回答 | P1 | C-UI | 停靠改造 1 |
| UUI-36 | 单次批量提交、提交锁与运行态切换 | P0 | C-UI | §4、§5.2、停靠改造 1 |
| UUI-37 | 提交失败后的草稿保留、同步与幂等重试 | P1 | C-UI | 停靠改造 1、2 |
| UUI-38 | 折叠展开、全局快捷键与焦点隔离 | P1 | C-UI | 停靠改造 1 |
| UUI-39 | 自由输入框的 Enter、换行与 IME 组合态 | P0 | C-UI | 停靠改造 1 |
| UUI-40 | 子任务待办统一分组、去重、来源徽标与跳转定位 | P0 | C-UI | 停靠改造 1、2、3 |
| UUI-41 | 多子任务分页切换、并发提交与目标 Run 路由 | P1 | C-UI | 停靠改造 1、2 |
| UUI-42 | 子任务提交成功后的交互记录与父缓存更新 | P1 | C-UI | 停靠改造 2 |
| UUI-43 | 流式输出期间停靠卡片重渲染隔离 | P2 | C-UI | 停靠改造 1 |
| UUI-44 | 待处理项存在时的输入器锁定与停止能力 | P0 | C-UI | 停靠改造 3 |
| UUI-45 | 主对话混合批次停靠卡片全链路 | P0 | E2E | §5.2、停靠改造 1、4 |
| UUI-46 | 子任务混合批次跳转、提交与父任务汇聚全链路 | P0 | E2E | §5.2、停靠改造 1、3、4 |
| UUI-47 | 页面刷新与流恢复后的停靠批量待办 | P1 | E2E | §4、§5.2、停靠改造 1 |
| UUI-48 | 两个子任务并发等待与停靠卡片独立提交 | P1 | E2E | §3.3、§5.2、停靠改造 1、2 |
| UUI-49 | 统一等待态的活跃过滤与评测清理回归 | P2 | B-PG | §3.3 |

## 5. 用例明细

### 5.1 数据迁移与接口契约

#### UUI-01 存量等待状态、事件与历史操作迁移

- **优先级 / 层次**：P0 / MIG
- **依据**：设计 §2.1
- **前置数据**：在独立 schema 中先迁移至 V20。为 `queued`、`running`、`waiting_for_input`、`waiting_for_approval`、`waiting_for_subagents`、`cancelling`、`completed`、`failed`、`cancelled` 各写入一条 Run；活跃状态分别放在不同会话，避免受到旧活跃唯一索引限制。写入旧类型 `run_waiting_for_input`、`run_waiting_for_approval` 与其他 Run 事件，写入 `answer`、`decide_tool_approval` 与其他操作类型的 `run_requests` 历史记录，并记录原始 `id`、时间戳、负载与序列号。
- **步骤**：执行 V21 迁移；查询 `flyway_schema_history`、`runs`、`run_events`、`run_requests`。
- **预期结果**：
  1. V21 执行成功且记录为成功状态。
  2. `waiting_for_input`、`waiting_for_approval` 的 Run 全部变为 `waiting_for_user_action`，其他状态记录数量与值保持不变，Run 主键及时间戳保持不变。
  3. 两类旧挂起事件全部变为 `run_waiting_for_user_action`，事件 `sequence`、`payload` 与其他类型事件保持不变。
  4. 历史 `answer`、`decide_tool_approval` 记录保留原值并可正常读取，迁移不改写为 `submit_interactions`。

#### UUI-02 状态约束、操作枚举约束与活跃唯一索引

- **优先级 / 层次**：P0 / MIG
- **依据**：设计 §2.1、§3.3
- **步骤**：在完成 V21 的 schema 与全新执行 V1 至 V21 的 schema 上分别执行约束校验。
  1. 向 `runs.status` 写入旧字面量 `waiting_for_input`、`waiting_for_approval` 与未知值。
  2. 向 `runs.status` 写入 `waiting_for_user_action`、其他合法状态。
  3. 同一会话先插入 `depth = 0`、`status = waiting_for_user_action` 的主 Run，再分别插入同会话的 `queued`、`running`、`waiting_for_user_action`、`waiting_for_subagents`、`cancelling` 主 Run；将首条 Run 改为终态后再次插入活跃主 Run；另插入同会话 `depth > 0` 的子 Run。
  4. 向 `run_requests.operation` 分别写入 `answer`、`decide_tool_approval`、`submit_interactions` 与未知值。
- **预期结果**：
  1. 旧状态字面量与未知状态写入被 `CHECK` 约束拒绝；新等待态与其他合法状态写入成功。
  2. 首个活跃主 Run 存在时，同会话第二个任意活跃状态主 Run 均被 `uq_runs_active_session` 拒绝；首个 Run 进入终态后允许创建新的主 Run；子 Run 不受该唯一索引限制。
  3. `run_requests.operation` 接受 `submit_interactions` 与历史操作类型，拒绝未知操作类型。
  4. 全新数据库迁移路径与存量升级路径得到相同约束和索引定义。

#### UUI-03 统一待处理项聚合投影字段

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.2、§3.2、§3.3
- **前置数据**：主 Run 通过真实工具轮次挂起，批次包含两个待审批工具 `call_apv_1`、`call_apv_2` 与一个待回答输入 `call_ask_1`，输入参数包含问题文本、两个选项与非多选标志。
- **步骤**：分别请求 Run 详情、Run 列表与最新 Run 查询；逐项比对数据库记录；完成批量提交后再次请求详情与列表。
- **预期结果**：
  1. Run 的 `status = waiting_for_user_action`，`pending_interactions` 恰好包含 3 项，无其他 Run 的待办混入。
  2. 两个审批项的 `id = protocol_tool_call_id = call_id`，`type = tool_approval`，`tool_name` 为对应工具名，`approval_payload` 非空且包含审批卡片展示字段，`input_payload = null`。
  3. 输入项的 `id = input_payload.input_request_id = run_input_requests.id`，`type = user_input`，`protocol_tool_call_id` 为 `call_ask_1`，`tool_name = request_user_input`，`approval_payload = null`，`input_payload` 的 `question_text`、`question_message_id`、`options`、`allow_multiple`、`created_at` 与数据库及事件投影一致。
  4. 只有 `options` 非空且 `allow_multiple = true` 时 `allow_multiple` 为 `true`；无选项时 `options` 为空数组且 `allow_multiple = false`。
  5. 详情、列表与最新 Run 查询返回一致的待办集合。提交后响应及后续处于 `queued`、`running`、终态的详情与列表均返回空 `pending_interactions`。

#### UUI-04 状态枚举、OpenAPI 与旧端点收敛

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.1、§3.2、§4
- **步骤**：
  1. 读取运行中服务的 OpenAPI 文档与前端生成类型；检索状态枚举、事件常量和批量提交请求类型。
  2. 启动真实后端，向已移除的两个旧单条端点发送合法旧请求。
  3. 通过统一批量接口提交一个混合批次，检查响应、数据库记录与产生的事件。
- **预期结果**：
  1. OpenAPI 与前端类型中的 Run 状态仅包含 `waiting_for_user_action` 作为人工等待状态，不包含 `waiting_for_input`、`waiting_for_approval`；待处理项类型为 `tool_approval`、`user_input`。
  2. 两个旧单条端点返回 404 或 405，不修改任何 Run、工具调用或输入记录；新批量端点可访问。
  3. 成功提交仅写入 `run_requests.operation = submit_interactions`，不写入 `answer` 或 `decide_tool_approval`；Run 响应与事件负载中不出现旧等待状态和旧挂起事件。

#### UUI-05 批量提交 HTTP 有效请求契约

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2
- **前置数据**：两个独立等待 Run：`run_pure` 仅有 `call_ask_1`；`run_mixed` 包含 `call_apv_1`、`call_ask_1`、`call_ok_1`。
- **步骤**：通过真实 HTTP 与 JSON 解析层提交以下有效变体。
  1. `run_pure` 请求仅含 `request_id` 与 `inputs`，省略 `approvals`。
  2. `run_mixed` 请求含 `request_id`、`approvals`、`inputs`，字段全部 snake_case；审批项不含哈希时传 `null` 或省略哈希字段。
  3. 另建等待 Run，以 `approvals` 非空、`inputs` 省略或 `null` 提交。
- **预期结果**：
  1. 三个请求均返回 200；首次调用 `replayed = false`、`status = queued`、`pending_interactions = []`。
  2. 响应字段名符合 OpenAPI 生成类型，审批项与输入项按请求值落库。
  3. 仅含单类列表的有效请求不触发 `run_interactions_empty`；缺失或 `null` 的另一类列表按空列表处理。
  4. 前端 API 客户端用于批量提交的 URL、方法、字段名与请求体同后端契约一致。

#### UUI-06 统一挂起事件与细粒度决策事件

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §2.1、§3.1、§3.2
- **前置数据**：主 Run，同轮返回 `call_apv_1`、`call_ask_1`、`call_ok_1`；另备纯审批与纯输入两个独立 Run。
- **步骤**：执行各轮次至挂起；查询 `run_events`；提交混合批次并查询新增事件；对失败提交执行相同查询。
- **预期结果**：
  1. 混合、纯审批、纯输入三类批次均只产生一条 `run_waiting_for_user_action`，不产生旧挂起事件。`payload` 包含 `run_id`、`status = waiting_for_user_action` 与 `pending_interactions` 摘要；摘要逐项覆盖本批待审批工具和输入请求，包含标识、类型与工具名，普通延后工具不出现在摘要中。输入请求存在时摘要包含 `question_message_id`。
  2. 提交成功后，每个审批项产生一条 `tool_approval_decided`，负载含对应 `call_id` 与 `decision`；每个输入项产生一条 `input_request_answered`，负载含 `input_request_id` 与 `answer_message_id`；最后产生一条 `run_queued`。
  3. 决策事件先于 `run_queued`，各类事件数量与批次项数一致。
  4. 任一校验失败或哈希失配的事务不产生决策事件与 `run_queued`。

### 5.2 后端主流程

#### UUI-07 纯工具审批批次的批准、拒绝与恢复执行

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.1、§3.2、§5.1
- **前置数据**：普通主 Run，LLM 同轮返回 `call_apv_1`、`call_apv_2`、`call_apv_3`，均为需要审批的普通工具。
- **步骤**：执行轮次至挂起；检查数据库、事件与待处理项；批量提交 `call_apv_1 = approve`、`call_apv_2 = approve`、`call_apv_3 = reject`；在 Worker 领取前检查状态；通过真实队列领取并执行至完成。
- **预期结果**：
  1. 挂起后 Run 为 `waiting_for_user_action`，三个调用均为 `PENDING_APPROVAL`，无 `run_input_requests` 记录，无工具被执行，仅产生一次统一挂起事件。`pending_interactions` 为三个审批项。
  2. 提交后 Run 一次性变为 `queued`，Worker 领取前三个工具执行次数仍为 0；`call_apv_1`、`call_apv_2` 为 `APPROVED`、决策 `approve`、写入审批时间；`call_apv_3` 为 `CANCELLED`、决策 `reject`、写入 `finished_at`、`error_code = tool_approval_rejected`、`outcome.status = cancelled`。
  3. 恢复后 `PREPARE` 仅执行 `call_apv_1`、`call_apv_2`，`call_apv_3` 执行次数为 0；两个已批准调用最终为 `COMPLETED` 且写入结果消息，Run 继续至 `COMPLETED`，全程不再出现等待状态。
  4. 补充子场景：单审批项全部拒绝、以及多项全部拒绝时，提交仍成功入队，Worker 恢复后不执行任何被拒工具并正常结束 Run。

#### UUI-08 纯用户输入批次的挂起、应答与恢复执行

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.1、§3.2、§5.1
- **前置数据**：主 Run，LLM 同轮仅返回 `call_ask_1`，参数为单选或 `allow_multiple = true` 的多选问题。
- **步骤**：执行轮次至挂起；检查相关表与事件；记录会话最后消息序号；批量提交 `inputs = [{ input_request_id, text: "测试环境、生产环境" }]`，`approvals` 省略；检查数据库；通过真实队列恢复执行。
- **预期结果**：
  1. 挂起后 Run 为 `waiting_for_user_action`，仅一条 `run_waiting_for_user_action`；`run_input_requests` 一条 `PENDING`，字段包含问题消息 ID、协议工具调用 ID、选项与多选标志；会话新增一条助手提问消息；`call_ask_1` 工具调用为 `EXECUTING` 且尚无结果；`pending_interactions` 仅有一个 `user_input` 项。
  2. 提交后 Run 为 `queued`，仅一条 `run_queued`；输入请求为 `ANSWERED`，写入 `answer_message_id` 与 `answered_at`；会话新增一条用户回答消息，`reply_to_message_id` 指向提问消息，消息序号单调递增；主 Run 的 `context_cutoff_sequence` 更新为回答消息序号。
  3. 为 `call_ask_1` 生成一条 `TOOL` 执行消息，文本与提交回答一致，工具调用为 `COMPLETED`，关联 `result_message_id` 与完成时间；原始回答内容不丢失。
  4. Worker 恢复后 `PREPARE` 不再因该输入挂起；发往 LLM 的下一轮上下文包含原始 `request_user_input` 工具调用及其回答结果；Run 最终 `COMPLETED`，全程只出现一次挂起事件。

#### UUI-09 混合批次一次挂起与各类调用落库

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §1.2、§2.3、§3.1、§5.1
- **前置数据**：主 Run，LLM 同轮返回 `call_ask_1`、`call_apv_1`、`call_ok_1`；调用顺序可覆盖“输入在前”“审批在前”两种排列。
- **步骤**：执行轮次至挂起；检查数据库、上下文快照、事件与 API 投影；观察短时间窗口内执行器不再推进。
- **预期结果**：
  1. Run 仅经历一次 `RUNNING → waiting_for_user_action`，只产生一条 `run_waiting_for_user_action`，不存在 `waiting_for_input`、`waiting_for_approval` 的中间落库或事件。
  2. 单事务完成后：`call_apv_1` 一行 `PENDING_APPROVAL`；`run_input_requests` 一行 `PENDING` 且提问对话消息已写入；`call_ask_1` 工具调用为 `EXECUTING`；`call_ok_1` 为 `APPROVED`、尚无执行记录与结果消息。
  3. 上下文快照已保存；挂起期间三个调用的工具执行次数均为 0，尤其是已标为 `APPROVED` 的 `call_ok_1` 未提前执行。
  4. 同一 Run 的 `pending_interactions` 同时包含一个审批项与一个输入项，数量与数据库待办一致。挂起更新不满足租约归属条件时，不写入任何待办、不改状态、不发事件。

#### UUI-10 混合批次批量提交与恢复执行

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §1.2、§3.1、§3.2、§5.1
- **前置数据**：沿用 UUI-09 的混合挂起主 Run；记录上下文快照、消息序号与事件序列。
- **步骤**：批量提交 `call_apv_1 = approve` 与 `{ input_request_id, text: "生产环境" }`；查询数据库与事件；通过真实队列领取并执行；检查发往 LLM 的上下文。
- **预期结果**：
  1. 单次提交返回 200，`status = queued`、`replayed = false`、`pending_interactions = []`。`run_tool_calls` 中 `call_apv_1` 变为 `APPROVED`，输入请求变为 `ANSWERED`，`call_ask_1` 变为 `COMPLETED` 且存在对应回答的用户消息与 `TOOL` 结果消息，`call_ok_1` 保持 `APPROVED` 等待恢复。
  2. 过程事件包含一条 `tool_approval_decided`、一条 `input_request_answered`、一条 `run_queued`；整次提交只入队一次，`run_requests` 仅一条 `submit_interactions` 记录。
  3. Worker 恢复进入 `PREPARE` 后执行 `call_apv_1` 与 `call_ok_1`，不再次执行 `call_ask_1`，不返回 `WAITING_FOR_INPUT` 或任何等待态，事件中不出现第二条统一挂起事件。
  4. LLM 下一轮同时收到 `call_apv_1`、`call_ok_1`、`call_ask_1` 各自对应的工具结果；Run 最终 `COMPLETED`，所有工具调用结束且无待办残留。

#### UUI-11 无交互普通工具轮次不挂起

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.1
- **前置数据**：主 Run，LLM 同轮仅返回 `call_ok_1`、`call_ok_2`。
- **步骤**：执行工具轮次至完成；检查状态迁移与事件。
- **预期结果**：两个工具直接执行并完成；Run 不进入 `waiting_for_user_action`，不产生统一挂起事件，不写入输入请求或审批记录，`pending_interactions` 始终为空，后续轮次正常完成。

#### UUI-12 等待态取消与迟到批量提交

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §2.1、§3.2
- **前置数据**：混合批次处于 `waiting_for_user_action` 的主 Run。
- **步骤**：调用取消接口；检查 Run、输入请求与待办投影；再以新 `request_id` 提交完整决策与回答。
- **预期结果**：
  1. 取消后 Run 为 `cancelled`，输入请求为 `closed` 且写入 `closed_at`，详情 `pending_interactions` 为空，产生 `run_cancelled`。
  2. 取消后所有未完成工具均未执行，审批与回答消息未被写入。
  3. 迟到提交返回 409 `run_not_waiting_for_user_action`，不写入决策、回答、消息、事件或幂等记录，Run 保持 `cancelled`。

#### UUI-13 混合批次中的子智能体委派延后派发

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.1
- **前置数据**：主 Run，LLM 同轮返回 `call_apv_1`、`call_ask_1`、`call_dispatch_1`，子智能体配置完整。
- **步骤**：执行轮次至挂起；检查委派调用与子 Run；提交审批与回答；Worker 恢复执行；检查父子状态。
- **预期结果**：
  1. 挂起时 `call_dispatch_1` 以 `APPROVED` 落库，尚未创建子 Run、尚未调用委派工具。
  2. 提交并恢复后，`PREPARE` 执行 `call_dispatch_1` 并创建子 Run，父 Run 进入 `waiting_for_subagents`，不进入 `waiting_for_input` 或再次进入 `waiting_for_user_action`。
  3. 子任务完成后父 Run 被重新入队并完成，主对话只包含父 Run 的提问与最终结果。

### 5.3 校验、事务、幂等与并发

#### UUI-14 缺少部分审批项的整批拒绝

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.2、§5.1
- **前置数据**：等待态主 Run，存在 `call_apv_1`、`call_apv_2`、`call_ask_1` 三个待办。
- **步骤**：提交 `call_apv_1 = approve` 与完整输入回答，忽略 `call_apv_2`；记录提交前后的全部相关表数据。
- **预期结果**：返回 400 `run_interactions_batch_mismatch`；Run 仍为 `waiting_for_user_action`；`call_apv_1` 保持 `PENDING_APPROVAL` 且决策、审批时间为空；输入保持 `PENDING`，无新增消息、工具结果与事件；`run_requests` 未记录该键。随后补齐 `call_apv_2` 使用同一 `request_id` 可提交成功。

#### UUI-15 缺少输入项且审批已齐全的整批拒绝

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.2、§5.1
- **前置数据**：混合等待态主 Run，存在 `call_apv_1` 与 `call_ask_1`。
- **步骤**：提交完整 `call_apv_1` 决策，`inputs` 为空或省略。
- **预期结果**：返回 400 `run_interactions_batch_mismatch`；审批不落库、Run 不流转、输入保持 `PENDING`、无新增消息与事件、无幂等记录；数据与提交前完全一致。

#### UUI-16 未知项、跨 Run 项、重复项与空批次

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2、§5.1
- **前置数据**：每个子场景使用独立混合等待态 Run，包含 `call_apv_1` 与 `call_ask_1`；另有一个其他 Run 的待审批 `call_other` 与输入 `inpreq_other`。
- **步骤与预期**：

| 子场景 | 请求构造 | 预期 |
| --- | --- | --- |
| 未知审批项 | 完整真实项之外追加 `call_unknown` | 400 `run_interactions_batch_mismatch` |
| 未知输入项 | 完整真实项之外追加 `inpreq_unknown` | 400 `run_interactions_batch_mismatch` |
| 跨 Run 项 | 本 Run 完整项之外加入其他 Run 的 `call_other` 或 `inpreq_other` | 400 `run_interactions_batch_mismatch`，其他 Run 数据不受影响 |
| 审批项重复 | 同一 `call_apv_1` 出现两次，决策可相同或相反 | 400 `run_interactions_duplicate_item` |
| 输入项重复 | 同一 `input_request_id` 出现两次 | 400 `run_interactions_duplicate_item` |
| 标识首尾空白重复 | `call_apv_1` 与 `" call_apv_1 "` 同时出现 | 400 `run_interactions_duplicate_item` |
| 空批次 | `approvals`、`inputs` 均省略、均为空数组或均为 `null` | 400 `run_interactions_empty` |

所有子场景均保持 Run 为 `waiting_for_user_action`，不写入任何决策、回答、消息、事件或幂等记录。失败请求的 `request_id` 未被占用，修正后使用同一键可正常提交。

#### UUI-17 请求字段格式、未知字段与长度边界

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.2
- **前置数据**：每组非法输入使用独立等待态 Run，或在一次失败后复用同一 Run；记录快照。
- **步骤与预期**：

| 子场景 | 请求特征 | 预期 |
| --- | --- | --- |
| `request_id` 非法 | 缺失、`null`、空串、纯空白、长度 129 | 400 `run_interactions_invalid` |
| `request_id` 边界 | 长度 1 与长度 128 | 合法，可提交 |
| 审批项字段缺失 | 列表元素为 `null`、缺 `call_id`、`call_id` 纯空白、缺 `decision` | 400 `run_interactions_invalid` |
| 审批决策枚举非法 | `"decision":"maybe"` | 422 `request_invalid` |
| 输入项字段缺失 | 元素为 `null`、缺 `input_request_id`、纯空白 ID、缺 `text` | 400 `run_interactions_invalid` |
| 回答内容非法 | `text` 为 `null`、空串、纯空白、换行与空格组合、长度 32001 | 400 `run_interactions_invalid` |
| 回答长度边界 | `text` 长度 1 与 32000，非纯空白 | 合法，按原文落库 |
| 未知字段 | 请求根对象、审批项或输入项新增后端 DTO 未定义字段，如 `inputs[0].input_file_ids`、`extra` | 422 `request_invalid` |
| 非法 JSON | 缺右括号、字段类型错误 | 422 `request_invalid` |

所有非法请求返回后 Run 仍为 `waiting_for_user_action`，无任何领域数据、事件或幂等记录变化。边界合法请求能够成功提交并仅产生一次入队。

#### UUI-18 非统一等待态的新提交被拒

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.2、§5.1
- **前置数据**：主 Run 分别处于 `queued`、`running`、`waiting_for_subagents`、`cancelling`、`completed`、`failed`、`cancelled`；每个状态使用独立 Run 与新的 `request_id`。
- **步骤**：向每个 Run 发送一个字段合法、非空的批量提交，其中至少包含一个历史审批或输入 ID。
- **预期结果**：全部返回 409 `run_not_waiting_for_user_action`；Run 状态、工具调用、消息、事件、幂等记录均不变。对于已有成功记录的旧 `request_id`，重放仍返回 200 且 `replayed = true`，不受本条限制。

#### UUI-19 认证与 Run 归属隔离

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2
- **前置数据**：`ses_uui/run_owner` 归 `usr_owner` 且处于混合等待态；`ses_other/run_other` 归 `usr_other` 且处于等待态。
- **步骤**：
  1. 未携带认证信息访问批量提交接口。
  2. 以 `usr_other` 登录，向 `ses_uui/run_owner` 提交合法混合批次。
  3. 以 `usr_owner` 登录，使用自己的会话 ID 搭配 `run_other`，以及使用 `ses_other` 搭配 `run_other`。
  4. 以 `usr_owner` 登录，使用不存在的 Run ID。
- **预期结果**：未认证返回 401；跨用户与不存在的会话返回 404 `session_not_found` 或 `run_not_found`，响应不泄露目标 Run 是否存在及其待办；不存在 Run 返回 404 `run_not_found`。所有失败请求对 `run_owner` 与 `run_other` 均无写入，无事件与幂等记录。

#### UUI-20 沙盒脚本哈希正确的批准与无需哈希的拒绝

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.2
- **前置数据**：两个独立等待态 Run，均仅有 `call_sbx_1`，脚本内容为 `S`，当前规范哈希为 `H`。
- **步骤**：
  1. Run A 提交 `decision = approve`、`expected_script_sha256 = H`。
  2. Run B 提交 `decision = reject`，省略哈希或传 `null`。
  3. 观察 Worker 恢复后的执行次数。
- **预期结果**：
  1. Run A 返回 200 并入队；调用为 `APPROVED`、决策 `approve`；恢复后执行一次脚本并完成。
  2. Run B 返回 200 并入队；调用为 `CANCELLED`、决策 `reject`、`error_code = tool_approval_rejected`；恢复后脚本执行次数为 0，Run 正常结束。
  3. 两个 Run 均只写入一条 `run_queued`，无额外等待事件。

#### UUI-21 沙盒哈希失配触发整批事务回滚

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §2.3、§3.2、§5.1
- **前置数据**：等待态主 Run，待办顺序为普通审批 `call_apv_1`、沙盒审批 `call_sbx_1`、输入 `call_ask_1`；当前脚本哈希为 `H`。测试工具记录执行次数。
- **步骤**：单次提交 `call_apv_1 = approve`、`call_sbx_1 = approve` 且 `expected_script_sha256` 分别为错误值 `H'`、空串、`null`、截断哈希；另以正确值 `H` 提交同一 `request_id`。
- **预期结果**：
  1. 四种错误哈希均返回 409 `sandbox_approval_hash_mismatch`，第一个普通审批已进入写入流程也必须回滚。
  2. Run 保持 `waiting_for_user_action`、`event_sequence` 不变；两个调用均为 `PENDING_APPROVAL`，决策、审批时间、完成时间与结果均为空；输入保持 `PENDING`；无用户回答消息、`TOOL` 结果消息或工具执行。
  3. 数据库不存在该 `request_id` 的 `run_requests` 记录，`run_events` 无 `tool_approval_decided`、`input_request_answered`、`run_queued`。
  4. 使用正确哈希 `H` 与同一 `request_id` 重试成功，获取脚本后重新计算仍一致，脚本只执行一次。

#### UUI-22 相同幂等键与相同载荷的重放

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2、§5.1
- **前置数据**：等待态混合主 Run，先完成一次成功批量提交并记录响应、事件数、消息数、决策与幂等记录。
- **步骤**：
  1. Run 处于 `queued` 时原样重发请求。
  2. 交换 `approvals` 数组内顺序、交换 `inputs` 数组内顺序、调整合法哈希大小写与首尾空白后重发同一 `request_id`。
  3. Worker 完成 Run 后再次原样重发。
  4. Worker 恢复执行并比较工具执行次数。
- **预期结果**：
  1. 上述重放均返回 200 与 `replayed = true`，规范化后等价的载荷视为同一请求。
  2. 首次调用后各表写入数量保持不变：一个 `run_requests` 记录、一条 `run_queued`、每条决策事件与回答消息各一条；决策不被改写，Run 不被重复入队或重新打开。
  3. Run 已进入终态时重放仍返回 200，状态字段反映重放时的当前 Run 状态，不执行任何状态回退。
  4. Worker 仅执行一次已批准工具与普通工具，回答仅产生一组用户消息与 `TOOL` 结果。

#### UUI-23 相同幂等键对应不同载荷或不同 Run

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2、§5.1
- **前置数据**：两个等待态 Run：`run_a` 包含两个普通审批 `call_apv_1`、`call_apv_2` 与一个输入项；`run_b` 具有相同待办 ID 的自身记录。先以 `request_id = req_uui_23` 成功提交 `run_a` 的 `approve/reject` 组合与输入回答。
- **步骤**：
  1. 对 `run_a` 使用同一 `request_id`，把一项决策由 `approve` 改为 `reject`。
  2. 对 `run_a` 使用同一 `request_id`，修改输入回答文本；另在请求包含哈希字段的场景中修改已提供的哈希值。
  3. 对 `run_b` 使用同一 `request_id` 与 `run_a` 相同决策载荷提交。
- **预期结果**：
  1. 三种请求均返回 409 `run_request_conflict`。
  2. `run_a` 保持首次提交后的决策与状态，不重新应用或改写；事件、回答、幂等记录数量不变。
  3. `run_b` 保持 `waiting_for_user_action`，其待办不被 `run_a` 的幂等记录覆盖或消费，无新增写入。

#### UUI-24 并发提交相同幂等键与相同载荷

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.2、§5.1
- **前置数据**：等待态混合主 Run，构造完整相同的批量请求；使用两个独立 HTTP 请求或线程加同步屏障同时发起提交。
- **步骤**：并发提交同一 `request_id` 与相同载荷；等待两个调用完成；检查数据库；Worker 恢复执行。
- **预期结果**：两个调用均返回 200，恰有一个 `replayed = false`，另一个 `replayed = true`；数据库仅一条 `run_requests`、一次状态迁移、一条 `run_queued`、每条决策和回答各一份；无死锁、无重复消息或工具结果；恢复后工具仅执行一次。

#### UUI-25 并发提交不同幂等键操作同一 Run

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.2、§5.1
- **前置数据**：等待态主 Run，存在 `call_apv_1` 与 `call_ask_1`；请求 A 为批准并回答“测试环境”，请求 B 为拒绝并回答“生产环境”，使用不同 `request_id`。
- **步骤**：使用同步屏障并发发起两个 HTTP 提交；等待结果；检查数据库一致性；Worker 恢复执行。
- **预期结果**：恰有一个请求返回 200 并入队，另一个返回 409 `run_not_waiting_for_user_action`；最终决策与回答完整来自胜出的同一请求，不出现 A 的审批与 B 的回答混合；`run_requests` 仅记录胜出键；仅有该请求对应的一组事件、消息与一次入队，工具执行结果与胜出决策一致。

### 5.4 子智能体场景

#### UUI-26 子 Run 混合批次挂起与父 Run 投影

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.1、§3.3、§5.1
- **前置数据**：父 Run 已派发一个子智能体并处于 `waiting_for_subagents`，子 Run 已领取执行；子 Run 的 LLM 响应返回 `call_apv_1`、`call_ask_1`、`call_ok_1`。
- **步骤**：执行子 Run 至挂起；检查子 Run 数据库与事件；请求父 Run 详情与列表；检查主对话消息表。
- **预期结果**：
  1. 子 Run 为 `waiting_for_user_action`，数据库状态与 UUI-09 一致，只产生一条子 Run 的 `run_waiting_for_user_action`；父 Run 仍为 `waiting_for_subagents`，尚未被重新入队。
  2. 父 Run 的 `subagent_tasks` 中对应子任务 `status = waiting_for_user_action`，`pending_interactions` 同时包含该子 Run 的审批项与输入项，字段、ID、投影与子 Run 详情一致。
  3. 父 Run 自身 `pending_interactions` 为空；其他无关子任务不受影响；主对话消息表不新增子 Run 的提问消息，子 Run 提问保留在子 Run 执行消息中。

#### UUI-27 子 Run 提交、父 Run 通知与全链路恢复

- **优先级 / 层次**：P0 / B-PG
- **依据**：设计 §3.2、§3.3、§5.1
- **前置数据**：沿用 UUI-26；准备两个互不影响的子智能体场景，一个仅含用户输入，一个为混合批次。记录父子 Run、事件与消息。
- **步骤**：
  1. 向子 Run 的批量提交端点提交其审批与回答。
  2. 事务提交前后检查子 Run、父 Run 状态、投影与父 Run 事件。
  3. 通过真实队列先恢复子 Run 至完成，再恢复父 Run。
  4. 对纯输入子 Run 重复相同流程，校验回答结果注入子 Run 上下文。
- **预期结果**：
  1. 子 Run 单事务变为 `queued`，审批、回答、工具结果、事件与幂等记录的断言与 UUI-10 一致；子 Run 的 `context_cutoff_sequence` 不因回答被改写。
  2. 子 Run 事务提交后，父 Run 收到一条 `subagent_status_changed`，负载包含子 Run ID、父协议调用 ID、子代理标识、`status = queued`；该事件在子 Run 事务提交后可见。
  3. 父 Run 仍为 `waiting_for_subagents`；父投影中子任务状态更新为 `queued`，其 `pending_interactions` 清空，其他子任务保持不变。
  4. 子 Run 恢复后不再挂起并最终 `COMPLETED`；父 Run 被子 Run 终态通知重新入队，恢复后使用子任务结果产出最终回复并 `COMPLETED`。主对话只包含父 Run 的最终回复与用户原始提问。
  5. 纯输入子 Run 的 `TOOL` 消息包含回答文本，恢复后的 LLM 请求中该 `TOOL` 消息紧跟原始助手 `tool_calls` 消息，子 Run 最终完成。

#### UUI-28 多个子 Run 同时等待时的待办隔离

- **优先级 / 层次**：P1 / B-PG
- **依据**：设计 §3.3、§5.1
- **前置数据**：父 Run 同轮派发子任务 A、子任务 B；两个子 Run 分别挂起为混合批次，待办调用 ID 与输入请求 ID 各不相同。
- **步骤**：检查父 Run 两个子任务的待办；仅针对子 Run A 提交完整批次；检查两个子 Run 与父投影；完成 A、B 的后续流程。
- **预期结果**：
  1. 父 Run 同时透出两个子任务各自的 `pending_interactions`，每个子任务仅包含自己的项，数量与类型正确。
  2. 提交 A 后仅 A 变为 `queued` 并清空待办；B 仍为 `waiting_for_user_action`，其审批决策、回答、消息与事件保持不变；父 Run 投影保留 B 的待办并将 A 的状态更新为 `queued`。
  3. 再提交 B 后 B 入队；两个子 Run 均完成后父 Run 才被重新入队并完成，全程无跨子任务消费或重复执行。

### 5.5 前端状态与组件

#### UUI-29 统一等待状态、活动判定与 SSE 归约

- **优先级 / 层次**：P1 / C-UI
- **依据**：设计 §2.1、§4
- **步骤**：
  1. 校验状态常量、活动状态集合、状态标签与辅助判定函数对 `waiting_for_user_action` 及全部其他状态的结果。
  2. 向流状态归约器输入 `run_waiting_for_user_action` 事件、统一等待状态快照与 `run_queued`、`run_started` 事件。
  3. 输入旧事件名 `run_waiting_for_input`、`run_waiting_for_approval` 与旧状态值。
- **预期结果**：
  1. `waiting_for_user_action` 被识别为活跃状态与等待交互状态，具有统一中文标签；辅助函数对旧状态无有效分支。
  2. 统一挂起事件与快照将权威状态归约为 `waiting_for_user_action`，流进入等待模式，不保持无限重连的实时消费状态；收到 `run_queued`、`run_started` 后恢复运行中或排队状态。
  3. 旧事件与旧状态快照不被解析为合法等待状态；前端运行状态联合类型、解析器与等待判定中不存在旧状态分支。工具步骤徽标中独立的工具状态字符串不属于运行状态，不纳入该断言。

#### UUI-30 挂起事件刷新与断线快照恢复

- **优先级 / 层次**：P1 / C-UI
- **依据**：设计 §4、§5.2
- **步骤**：
  1. 运行中仅收到 `run_waiting_for_user_action` 事件，事件负载含本批次全部待处理项摘要；令详情接口返回包含混合 `pending_interactions` 的等待态 Run。
  2. 在同一刷新窗口内连续收到进度事件与统一挂起事件，检查请求合并。
  3. 模拟页面首次加载或断线重连收到 `status = waiting_for_user_action` 的快照，其中任务投影可包含主任务或子任务待办；再模拟提交成功后重连收到 `queued/running`。
- **预期结果**：
  1. 收到统一挂起事件后触发运行详情与消息刷新，停靠卡片依据最新分组投影出现当前批次的待办；等待态停止继续消费文本增量。
  2. 同一短的防抖或批量刷新窗口内仅发起一次有效刷新，不丢弃统一挂起事件。
  3. 快照或重连恢复能够重建停靠卡片，不依赖必须先收到挂起事件；主任务与子智能体的待办都进入同一卡片。提交后重连得到的运行态快照清除已完成组的待办并恢复正常运行展示，无旧事件重复弹出卡片。

#### UUI-31 停靠位置、单卡分页与空态

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 1
- **前置数据**：渲染完整 `SessionChatPage`；主 Run 为 `waiting_for_user_action`，`pending_interactions` 按顺序包含 `call_apv_1`、`call_apv_2` 与 `call_ask_1` 三个待办；会话输入器为空闲状态。
- **步骤**：
  1. 定位停靠卡片、输入器与旧交互面板的 DOM。
  2. 观察当前渲染项、顶部分页控件、底部进度与主操作按钮；依次点击“下一项切换”“上一项”“下一项切换”切换三项。
  3. 分别以单项主任务组、单项子任务组、空待办集合渲染卡片。
- **预期结果**：
  1. 底部吸底区中 `#interaction-dock-card` 位于 `SessionComposer` 正上方，Region 名称为“待处理交互”；页面中不存在旧的底部内联审批卡、`WaitingInputBanner`、`ToolApprovalPanel` 或双轨输入区。
  2. 同一时刻只显示当前 1 项的主体，不把三个审批/输入表单同时展开。顶部“切换待处理项”控件显示 `1 / 3`，首项时“上一项”禁用，末项时“下一项切换”禁用；切换只改变当前项，不调用提交回调。
  3. 当前为第 1 项时底部显示“本批次已完成 0 / 3”；选定一个审批或填写有效回答后仅当前项完成数增加。待办总数大于 1 时始终可通过顶部分页访问任意项。
  4. 总待办数为 1 时不显示分页控件，单组待办数为 1 时不显示该组进度文本；待办集合为空时卡片不渲染任何可见内容，输入器区域不留空白交互壳。
  5. 子任务组单独待办时仍使用同一卡片；跨组切换时页面计数与当前组进度分别按全局待办数和当前组待办数更新。

#### UUI-32 审批卡片安全投影与不可批准项

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 1
- **前置数据**：准备独立审批项：
  - 普通工具 `call_apv_1`，3 项白名单参数，`hidden_argument_count = 1`。
  - 普通工具 `call_apv_many`，6 项白名单参数。
  - 技能工具 `call_skill_ok`，带 `SafeSkillProjection` 且 `can_approve = true`；`call_skill_block` 的 `can_approve = false`；`call_skill_missing` 无安全投影但函数名属于技能调用。
  - 沙盒工具 `call_sandbox`，带完整 `SafeSandboxCodePreview`、`can_approve = true`、非空 `script_sha256 = H`；`call_sandbox_no_sha` 的哈希为空；`call_sandbox_missing` 无安全投影。
- **步骤**：
  1. 分页查看各审批项，核对标题、摘要、参数与选项。
  2. 展开、收起 6 项普通参数详情。
  3. 尝试通过点击或数字键选择不可批准项的“确认执行”，随后选择“拒绝执行”。
  4. 对可批准沙盒项选择“确认执行”，再到同组最后一项后提交，记录载荷。
- **预期结果**：
  1. 每个审批项均提供编号选项“1 确认执行”“2 拒绝执行”；选择只改变本地 `aria-pressed` 状态，底部主操作按钮控制提交，选中本身不发送请求。
  2. 普通工具只渲染 `formatted_arguments` 中的白名单 `label/value`；3 项时全部可见；6 项时默认折叠并显示“查看参数详情（共 6 项）”，展开后可见全部 6 项、再次点击收起。`hidden_argument_count = 1` 时显示“另有 1 个内部参数未向普通用户展示”，不渲染原始未允许参数。
  3. 技能工具只使用 `SafeSkillProjection` 展示安全参数与技能信息；缺少投影时显示阻断提示且“确认执行”禁用。普通工具缺少 `approval_payload` 时该审批项始终无法完成，不导致卡片崩溃。
  4. `can_approve = false` 的技能与沙盒项、“确认执行”按钮为禁用态；点击无效，焦点不在输入控件时按数字键 `1` 也不产生选择。选择“拒绝执行”或数字键 `2` 有效，拒绝项可完成并可提交。
  5. 沙盒项通过 `SafeSandboxCodePreview` 展示脚本与安全字段；无投影或哈希为空时显示风险提示并禁用批准。可批准沙盒项提交时 `expected_script_sha256 = H`；拒绝时不携带哈希。

#### UUI-33 用户输入题型、草稿与答案格式

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 1
- **前置数据**：准备三个独立输入项：
  - 单选：`options = ["测试环境", "生产环境"]`、`allow_multiple = false`。
  - 多选：`options = ["Word", "PDF", "Excel"]`、`allow_multiple = true`。
  - 无选项：`options = []`，问题文本为“请补充发布窗口”。
- **步骤**：
  1. 在单选卡片依次选择两个选项，再激活末行“其他（自定义回答）”并输入文本；清空自定义文本后改回预设选项。
  2. 在多选卡片依次点击 Excel、Word，再激活自定义回答并输入“PPT”。
  3. 在无选项卡片输入带首尾空格与内部换行的文本。
  4. 切到其他待办页再切回，检查各输入草稿与其他审批决策；补齐其他待办并记录最终载荷。
- **预期结果**：
  1. 有预设选项时每项按原顺序显示编号按钮，末行为“其他（自定义回答）”内联文本框；多选卡片显示“可多选”标识。无预设选项时只显示自由输入文本框，编号为 1。
  2. 单选始终只保留一个有效来源：选择新预设会取消预设的“其他”，激活或输入自定义会清除单选预设；选项回答等于选中项文本，自定义回答等于去首尾空白后的文本，空白自定义不构成完成。
  3. 多选可同时保留多个预设与自定义文本；提交时预设按原始选项顺序以“、”拼接，自定义文本追加在末尾，与实际点击顺序无关。上述点击结果序列化为 `Word、Excel、PPT`。
  4. 无选项输入仅以文本框内容为回答，去除首尾空白并保留内部换行，例如 `18:00\n灰度发布`；纯空白视为未完成。
  5. 草稿按 `runId + 待办 ID` 隔离，翻页、切换审批决策、切换其他 Run 的待办均不清空已有草稿；最终每组载荷只包含本组项，每个待办仅出现一次。

#### UUI-34 主操作按钮门禁与“下一项 / 提交”切换

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 1
- **前置数据**：主任务单组依次包含审批 `call_apv_1`、审批 `call_apv_2`、输入 `call_ask_1`；拦截网络与 `onSubmitGroup`。
- **步骤**：
  1. 初始停在第 1 项审批，观察进度与底部按钮。
  2. 选择 `call_apv_1 = 确认执行`，观察按钮文案与状态并点击“下一项”；随后用顶部分页箭头跳到已完成项与未完成项。
  3. 仅完成两个审批，保持输入为空并切到输入页，尝试点击主操作；填写有效输入但保留 `call_apv_2` 未决，观察当前项与按钮行为。
  4. 补齐全部三项，点击底部按钮。
- **预期结果**：
  1. 当前项未完成时进度的完成数为 0，底部按钮文案为“提交”且禁用；点击与键盘 Enter 不推进也不发送请求。
  2. 完成 `call_apv_1` 后进度变为 `1 / 3`，因同组还有未完成项，底部按钮变为“下一项”且启用；点击后定位到该组下一个未完成项 `call_apv_2`，不发送请求。
  3. 顶部分页箭头始终允许查看任意项，不改变完成状态也不触发提交。当前输入为空时进度停在 `2 / 3`、底部为禁用的“提交”；仅当 `call_apv_2` 未决且当前输入已有效完成时，当前项完成且存在下一未完成项，底部为可用的“下一项”，点击回到 `call_apv_2`。
  4. 全部三项完成后进度为 `3 / 3`，底部按钮文案切为“提交”并启用；仅此时点击发出一次针对主 Run 的提交调用。选择选项、切换页面、点击“下一项”整个过程请求数为 0。

#### UUI-35 用户输入跳过语义与默认回答

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 1
- **前置数据**：场景 A 为纯输入单项组 `call_ask_1`；场景 B 为混合组 `[call_apv_1, call_ask_1]`；场景 C 为审批 `call_apv_1`。
- **步骤**：
  1. 分别查看审批页与输入页底部操作区。
  2. 场景 A 在自定义输入框写入“手工回答”后点击“跳过”，检查提交回调与载荷。
  3. 场景 B 先停留在未作答输入页点击“跳过”，检查请求与下一活动项；回到审批页完成批准后切回输入页确认跳过仍为完成状态，再补齐其他缺项观察提交载荷。
  4. 场景 B 改为先完成 `call_apv_1`，停在输入页点击“跳过”；另在场景 A 将焦点置于“跳过”按钮后按 Enter。
- **预期结果**：
  1. “跳过”只出现在用户输入项；审批项底部没有跳过操作。
  2. 场景 A 点击后立即调用一次提交，载荷 `inputs = [{ input_request_id, text: "跳过此问题，请自行决定" }]`、`approvals = []`；已输入的“手工回答”被默认跳过文本替代，不要求额外再点“提交”。
  3. 场景 B 在审批未完成时跳过输入：输入计为完成、按固定默认文本保存，不发送请求，卡片自动推进到同组下一个未完成项 `call_apv_1`；输入的原草稿被跳过文案完成。完成其余项后，最终批次同时包含已批准审批与默认跳过回答。
  4. 场景 B 在其余项均完成时跳过最后缺项，立即以一次调用提交完整批次，其中审批为批准、输入为默认跳过文本；场景 A 焦点位于“跳过”按钮按 Enter 只执行跳过动作，不抢占为提交已输入的自定义回答。

#### UUI-36 单次批量提交、提交锁与运行态切换

- **优先级 / 层次**：P0 / C-UI
- **依据**：设计 §4、§5.2、停靠改造 1
- **前置数据**：主任务单组包含普通审批 `call_apv_1`、沙盒审批 `call_sbx_1`、普通审批 `call_apv_2` 与输入 `call_ask_1`；准备已批准的 `call_apv_1`、`call_sbx_1`、已拒绝的 `call_apv_2` 与带首尾空格的输入回答；通过受控网络响应返回 `status = queued`、`pending_interactions = []`。
- **步骤**：
  1. 逐页完成全部决策，包括先选后提交的单项审批场景；在最后一项完成前观察请求数。
  2. 全部完成后点击一次“提交”，在响应未返回期间重复点击、快速双击、按 Enter，并尝试修改选项与输入、切换分页。
  3. 记录请求并让响应成功返回；观察卡片、Run 状态与输入器。
- **预期结果**：
  1. 任何单项（含仅有一个审批项的纯审批批次）都必须先选择选项再触发底部“提交”，选择动作本身不自动发送；完整决策前请求数为 0。
  2. 完整后仅发出一次 `POST /api/v1/sessions/{session_id}/runs/{runId}/interactions/submit`，路径使用当前组 Run ID，不调用任何旧单条接口。
  3. 请求体含非空 `request_id`、该组全部审批与全部输入：`call_apv_1 = approve`、`call_sbx_1 = approve` 且 `expected_script_sha256 = H`、`call_apv_2 = reject` 且不携带哈希；`inputs` 仅含 `input_request_id` 与去首尾空白的 `text`，不含 `input_file_ids`，不包含其他组或已不存在的待办。
  4. 在途期间当前组底部按钮显示“正在提交…”且禁用，当前组的审批选项、输入框、跳过与主操作均不可修改；重复点击、双击或 Enter 不产生第二个请求，也不改变在途载荷。顶部分页仍可查看其他组，切换不改变在途请求。全局命令锁同时阻止主任务发起并发的取消、重试或消息发送。
  5. 成功后该组从卡片移除：若还有其他组则显示下一组，若没有则 `#interaction-dock-card` 消失；主 Run 状态切换为排队中或运行中，输入器按新状态恢复输入规则或显示停止操作，不再主动发送第二次提交。

#### UUI-37 提交失败后的草稿保留、同步与幂等重试

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 1、2
- **步骤**：
  1. 完成主任务混合组并使首次提交因网络错误或 500 失败；检查卡片内提示、按钮状态、全部草稿与 Run 显示状态。
  2. 保持载荷不变重试；另构造服务端首次已提交成功但响应丢失的场景，客户端相同载荷重试时收到 `replayed = true`。
  3. 另建场景使提交返回 409 `run_interactions_batch_mismatch`，随后详情刷新返回待办集合已变化的等待态 Run。
  4. 在可恢复失败场景修改一项审批决策或输入回答后重试；对子任务组重复一次失败与重试。
- **预期结果**：
  1. 首次失败在当前组卡片主体下方显示用户可理解的错误提示，保持当前组全部审批与输入草稿，不乐观清除组或切换为运行中；提交按钮退出加载态并恢复可操作，其他组不受影响。
  2. 相同载荷重试复用同一 `request_id`，服务端 `replayed = true` 响应被正常接受为成功并移除该组，不产生冲突提示或新键请求。
  3. 409 批次不一致触发权威详情与消息同步；新待办集合到达后按新 ID 清理已不存在的旧草稿，新待办从空草稿开始，旧集合不自动重发。错误提示在下一次重试开始或成功时清除。
  4. 修改决策或回答后使用新的 `request_id` 提交修改后的完整批次。子任务失败仅在该子 Run 所属组显示错误并保留其草稿与请求指纹缓存，其他组保持原状态。

#### UUI-38 折叠展开、全局快捷键与焦点隔离

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 1
- **前置数据**：主任务混合组 `[call_apv_1, call_ask_1]`，输入项预设选项 `测试环境`、`生产环境`；另备无预设选项输入项与纯审批项。
- **步骤**：
  1. 选择审批决策并填写输入草稿，点击右上角折叠按钮；检查头部按钮、折叠条、草稿与键盘行为；再次点击折叠条展开。
  2. 展开后让焦点位于页面非交互区域，依次按数字键 `1`、`2` 于审批项；切到输入项按 `1`、`2`、`3`；切到无选项输入按 `1`。
  3. 对纯审批项按 `1` 选择后按 Enter；对混合组某已完成项按 Enter；对输入组按 Esc。
  4. 将焦点依次放在“跳过”按钮、“收起待处理卡片”按钮、审批选项按钮、输入文本框，分别按 Enter。
  5. 折叠卡片后移除全部待办使卡片隐藏，再收到新的待办集合；另在折叠状态下按数字键与 Enter。
- **预期结果**：
  1. 右上角仅存在折叠/展开按钮，前后均无关闭按钮；折叠后显示单行紧凑提示（包含汇总文案、总待办数及子任务来源徽标，如有），`aria-expanded = false`，不显示审批/输入主体与提交按钮。草稿、已选项与当前项完整保留，展开后可继续操作。
  2. 焦点不在交互控件时：审批项数字 `1` 选择确认、`2` 选择拒绝；带两项选项的输入项 `1`、`2` 选择对应项、`3` 激活自定义回答；无选项输入项 `1` 激活唯一自由输入框。不在范围的数字无动作，所有数字选择都不直接发送请求。
  3. 当前项完成且主操作可用时 Enter 执行该主操作（“下一项”或“提交”）；主操作禁用时 Enter 无动作。Esc 使展开卡片折叠且不提交；折叠状态下数字与 Enter 均不改变草稿或触发提交。
  4. 焦点位于按钮等交互控件时全局快捷键不抢占：焦点在“跳过”按 Enter 执行跳过；焦点在折叠按钮按 Enter 只折叠且不提交已完成的审批；焦点在审批选项按钮按 Enter 仅触发该按钮原生点击，不触发底部提交。
  5. 新的待处理集合从空变为非空时卡片自动展开，不沿用上一批的折叠状态；自动展开不自动选中任何新待办。

#### UUI-39 自由输入框的 Enter、换行与 IME 组合态

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 1
- **前置数据**：场景 A 为纯输入单项组；场景 B 为 `[call_apv_1, call_ask_1]` 且输入项允许自定义回答。
- **步骤**：
  1. 场景 A 在文本框输入第一行，按 `Shift + Enter`，输入第二行，观察文本框值与提交次数。
  2. 场景 A 正常按 `Enter`；另在清空输入仅剩空白时按 `Enter`。
  3. 场景 B 在输入页输入有效自定义回答后按 `Enter`，观察活动项与请求数；再完成审批使全部项完成，回到输入框按 `Enter`。
  4. 构造输入法组合态：分别触发 `isComposing = true` 的 Enter 与 `keyCode = 229` 的 Enter，随后结束组合再按普通 Enter。
  5. 在自由输入框键入包含数字、Enter 换行产生的文本，检查最终载荷。
- **预期结果**：
  1. `Shift + Enter` 在文本框中插入换行，不调用主操作、不发送请求，文本保留为两行；草稿不因多行而丢失。
  2. 有效且当前组全部完成时，正常 `Enter` 触发一次主操作并提交，载荷中 `text` 去除首尾空白且保留内部换行；回答为空或纯空白时主操作不可用，Enter 不提交也不推进。
  3. 场景 B 输入有效但审批未完成时，Enter 触发主操作“下一项”，活动项推进到 `call_apv_1`，请求数仍为 0；全部完成后再按 Enter 才执行提交。
  4. `isComposing = true` 或 `keyCode = 229` 的 Enter 严格忽略：不提交、不推进、不打断组合输入，不调用 `preventDefault` 抢占输入法；组合结束后的普通 Enter 正常触发主操作。
  5. 文本框中的数字与换行作为普通字符进入回答，不触发全局数字选择或 Enter；`Alt + Enter`、带 `Ctrl`、`Meta`、`Alt` 的全局按键组合不触发主操作。

#### UUI-40 子任务待办统一分组、去重、来源徽标与跳转定位

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 1、2、3
- **前置数据**：父 Run 为 `waiting_for_subagents`，无主任务待办；父详情同时返回：
  - 子任务 #1 `调研助手`：`pending_interactions` 含审批 `call_a_apv`、输入 `inpreq_a_in`；旧字段 `pending_subagent_approvals`、`pending_subagent_inputs` 重复包含同两项。
  - 子任务 #2 `代码助手`：`pending_interactions` 含输入 `inpreq_b_in`；另构造兼容夹具仅由旧 `pending_subagent_inputs` 提供该输入。
  - 子任务 #3 `复核助手`：`pending_interactions` 含审批 `call_c_apv`，其任务序号为 3。
- **步骤**：
  1. 加载会话，检查停靠卡片分组、条目总数、顺序与来源徽标；检查子任务卡片状态与按钮文案。
  2. 在 #1 组完成第一项后，将卡片折叠，再点击 `调研助手` 任务卡上的“前往处理”；检查活动项、卡片展开状态、滚动调用与焦点消费。
  3. 点击 #2 纯输入任务的“前往补充”；打开 #3 的详情抽屉并点击“前往补充/前往处理”；检查关闭抽屉、定位与滚动；另在无待办时确认不显示入口。
  4. 检查网络请求与旧双轨回答控件。
- **预期结果**：
  1. `interactionDockGroups` 仅生成子智能体组，按 `task_index` 排序为 #1、#2、#3；同一 Run 中审批按 `type + call_id`、输入按 `type + input_request_id` 去重，重复的旧字段与 `pending_interactions` 不产生重复页。纯子任务输入也进入同一停靠卡片，不再出现旧 `pureSubagentInputs` 或主输入框定向回答分支。
  2. 子任务页显示“来自：#1 调研助手”“来自：#3 复核助手”，存在任务摘要时显示“任务：摘要”；纯输入任务按钮为“前往补充”，含审批或混合任务按钮为“前往处理”。
  3. “前往处理 / 前往补充”只切换停靠卡片目标，不提交任何审批或回答。跳转展开已折叠卡片，优先定位到目标组中第一个未完成项（首项已完成时定位第二项），无未完成项时定位该项组第一项；消费焦点后清除 `focusedDockRunId`。
  4. 任务卡跳转与详情抽屉跳转均调用 `#interaction-dock-card` 的 `scrollIntoView({ behavior: "smooth", block: "center" })`；详情抽屉跳转后关闭。无待办的任务不显示跳转按钮，点击已有待办任务不触发旧回答接口。

#### UUI-41 多子任务分页切换、并发提交与目标 Run 路由

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 1、2
- **前置数据**：父 Run 无主任务待办；子任务 A（#1 调研助手）含 `[call_a_apv, inpreq_a_in]`，子任务 B（#2 财务助手）含 `[inpreq_b_in, call_b_apv]`；准备可分别挂起与完成的受控网络响应。
- **步骤**：
  1. 观察总页数并在 A、B 两组页间切换；在 A 选择审批、在 B 输入回答，再切回核对草稿。
  2. 补齐 A 并点击提交，保持 A 的响应未返回；切到 B 并完成 B 的提交；分别检查两个在途请求。
  3. 先让 A 成功返回，再让 B 返回；每次检查父缓存、子 Run 缓存、卡片当前页与输入器。
  4. 令 B 返回错误，再重试成功。
- **预期结果**：
  1. 卡片将 A、B 合并为单一分页序列 `[a_apv, a_in, b_in, b_apv]`，切换边界时来源徽标从“来自：#1 调研助手”切到“来自：#2 财务助手”；两组相同字面值的待办 ID 也按 `runId + itemId` 隔离草稿，互不覆盖。
  2. A 提交只向 `/runs/{subA}/interactions/submit` 发送，载荷仅含 `call_a_apv` 与 `inpreq_a_in`；B 提交只向 `/runs/{subB}/interactions/submit` 发送，载荷仅含 B 的两项。两个请求各自拥有独立 `request_id`，在途状态与结果互不覆盖；A 提交期间 B 仍可切换、编辑与独立提交。
  3. A 成功后仅从父 Run 的 `pending_subagent_approvals`、`pending_subagent_inputs` 剔除 A，`subagent_tasks` 中仅 A 的 `pending_interactions` 清空且状态更新为返回状态；B 的待办与草稿保持。卡片剩余 B 时自动落在有效页，全部完成后卡片隐藏。
  4. B 失败时仅 B 所属组显示错误并保留请求指纹，A 的成功不受影响；B 重试成功使用原键，最终所有待办清除且不再出现错误。

#### UUI-42 子任务提交成功后的交互记录与父缓存更新

- **优先级 / 层次**：P1 / C-UI
- **依据**：停靠改造 2
- **前置数据**：父 Run 投影存在等待子任务 `sub_b`；查询缓存中该子 Run 含 `input_interactions = [{ input_request_id: "inpreq_old", question_text: "历史问题", status: "answered", answer_text: "历史回答" }, { input_request_id: "inpreq_b_in", question_text: "请选择发布环境", status: "pending", answer_text: null }]`；本次提交回答 `inpreq_b_in = "生产环境"`。
- **步骤**：
  1. 场景 A 令提交成功响应返回 `status = queued` 且 `input_interactions = []` 的精简 Run；检查各 Query 缓存。
  2. 场景 B 令成功响应的 `input_interactions` 非空且来自服务端权威值；检查缓存采用结果。
  3. 成功后再次准备同一子 Run 的下一批独立待办，检查申请使用的幂等键与缓存。
- **预期结果**：
  1. 场景 A 合并后的子 Run 缓存不丢失原交互记录：`inpreq_b_in` 状态变为 `answered`、`answer_text = "生产环境"`、`answered_at` 有值；历史 `inpreq_old` 的记录与历史回答原样保留；返回 Run 的其他字段采用服务端值。
  2. 父 Run 的 `run` 缓存中该子任务 `pending_interactions` 清空、状态更新，旧 `pending_subagent_approvals` 与 `pending_subagent_inputs` 中该子 Run 项被移除，其他子任务保留；同时触发子 Run 详情与工具调用查询失效刷新以及主对账。
  3. 场景 B 优先采用服务端返回的非空 `input_interactions`，不把旧缓存记录覆盖到权威列表上。
  4. 成功后清理该子 Run 的提交指纹与 `request_id` 缓存；下一批独立待办不复用旧键。失败路径保留缓存供相同载荷重试，见 UUI-37 与 UUI-41。

#### UUI-43 流式输出期间停靠卡片重渲染隔离

- **优先级 / 层次**：P2 / C-UI
- **依据**：停靠改造 1
- **前置数据**：主 Run 处于 `waiting_for_user_action` 且有混合待办；通过稳定引用传入 `groups`、`sessionId`、`onSubmitGroup`，或渲染完整会话页并驱动 SSE 文本增量。
- **步骤**：
  1. 校验 `InteractionDockCard` 导出组件具有 `React.memo` 包装。
  2. 记录挂载后渲染次数、当前活动项、草稿与滚动位置；在同一等待态下高频推送 `text_delta`、`reasoning_delta` 等流式片段，保持待办分组与回调引用不变。
  3. 解除草稿或待办变化，确认真实 props 变化能够触发更新。
- **预期结果**：
  1. 停靠卡片由 `React.memo` 包装，会话页传入的提交回调、焦点回调与待办分组引用保持稳定。
  2. 高频流式片段仅更新消息与临时文本区域，停靠卡片额外渲染次数为 0，活动页、已选决策、输入草稿、折叠状态与滚动位置均不重置。
  3. 待办集合、焦点 Run、错误或提交状态真实变化时卡片正常重渲染并反映新状态，memo 不导致界面陈旧。

#### UUI-44 待处理项存在时的输入器锁定与停止能力

- **优先级 / 层次**：P0 / C-UI
- **依据**：停靠改造 3
- **前置数据**：场景 A 主 Run 为混合等待态；场景 B 父 Run 为 `waiting_for_subagents` 且仅子智能体有混合待办，主任务无待办；场景 C 提交全部决策后的 Run 状态。
- **步骤**：
  1. 分别在场景 A、B 观察 `SessionComposer` 的发送按钮、文本框提示、附件上传入口、底部提示文案与停止按钮。
  2. 在待办未清时尝试点击发送、按 Enter 提交普通草稿、点击上传或拖入文件；点击“停止任务”。
  3. 在场景 A 完成提交使待办清除且 Run 进入 `queued/running`，再等待其进入终态；观察输入器解锁条件。
- **预期结果**：
  1. 场景 A 与仅子任务待办的场景 B 均设置 `hasPendingInteractions = true`：发送按钮禁用并显示“请先完成待处理项”，文本框提示优先显示“请先完成上方的待处理事项…”，底部提示为“请先完成上方的待处理事项（确认操作或补充信息），提交后将自动继续。”；附件上传按钮禁用，拖入与粘贴附件不产生上传。
  2. 普通消息发送、Enter 与附件操作均不产生新消息、新 Run 或上传请求；草稿文本可保留。
  3. “停止任务”按钮在待处理期间保持可见且可用，点击调用取消接口并按既有规则处理 Run 与待办，不被发送锁定逻辑隐藏或禁用。
  4. 待办全部清除后“请先完成待处理项”的待办专用锁定解除：Run 仍为 `queued/running` 时按普通活跃状态规则禁用发送并显示运行中或停止相关文案，终态后恢复普通发送；全程不出现旧 `WaitingInputBanner` 或主输入框内嵌审批/定向回答控件。

### 5.6 浏览器端到端

E2E 使用真实前端、真实后端、PostgreSQL 与 Redis。通过本地受控的 OpenAI 兼容服务按顺序返回固定工具调用或文本，使工具批次可重复；浏览器对业务 API 不设置路由拦截。

#### UUI-45 主对话混合批次停靠卡片全链路

- **优先级 / 层次**：P0 / E2E
- **依据**：设计 §5.2、停靠改造 1、4
- **步骤**：
  1. 以 `usr_owner` 登录并创建会话，发送触发混合批次的请求。受控 LLM 第一轮返回 `call_ok_1`、`call_apv_1`、`call_apv_2`、`call_ask_1`，其中两个待审批项为需要确认的普通测试工具，测试工具记录执行。
  2. 等待 Run 进入统一等待态，核对输入器上方出现 `#interaction-dock-card`，区域名称为“待处理交互”；此时输入器发送与附件被锁定。
  3. 在第 1 个审批页观察未选择时“提交”禁用；选择 `call_apv_1` 确认执行，等待底部文案变为“下一项”并点击，进入第 2 个审批页；选择 `call_apv_2` 拒绝执行，再点击“下一项”进入输入页。
  4. 选择输入回答“生产环境”，核对进度 `3 / 4` 与“提交”启用；点击一次提交并监听网络。
  5. 等待 Run 从等待态切换为排队中或运行中，由真实 Worker 恢复执行到完成；检查页面、数据库与最终回复，刷新页面再次核对。
- **预期结果**：
  1. 页面只出现一张停靠卡片，同一时刻显示当前 1 项；顶部分页显示 `1 / 4`，子任务来源徽标不存在，旧内联面板不出现。挂起前及等待期间工具执行次数为 0。
  2. 未完成完整决策时没有批量提交请求；完整后恰好一次 `POST /api/v1/sessions/{session_id}/runs/{parentRunId}/interactions/submit`，请求体含全部审批与回答，字段名符合契约、无旧接口请求。
  3. 数据库 Run 由 `waiting_for_user_action` 单次进入 `queued`，审批决策、输入回答、用户消息、`TOOL` 结果与事件数量同提交内容一致；恢复后 `call_apv_1` 与 `call_ok_1` 各执行一次，被拒绝的 `call_apv_2` 未执行，Run 最终 `COMPLETED`。
  4. 提交成功后停靠卡片消失，输入器待办锁定解除并按运行态显示；最终助手回复可见，刷新页面后回复、状态与数据库一致。

#### UUI-46 子任务混合批次跳转、提交与父任务汇聚全链路

- **优先级 / 层次**：P0 / E2E
- **依据**：设计 §5.2、停靠改造 1、3、4
- **前置配置**：父代理可调用 `dispatch_subagents`，已配置子代理 `调研助手`，并另备一个仅返回 `request_user_input` 的纯输入子任务场景；测试工具与受控 LLM 允许父、子 Run 的固定脚本响应。
- **步骤**：
  1. 用户发送触发父 Run 委派的请求；父 Run 派发子 Run 后进入等待子智能体。子 Run 返回 `call_sub_apv`、`call_sub_ask`、`call_sub_ok` 的混合批次并挂起。
  2. 在父对话协作任务区域观察子任务状态与“前往处理”入口；先折叠停靠卡片，再点击“前往处理”。
  3. 核对停靠卡片自动展开、滚动定位到目标、来源徽标为“来自：#1 调研助手”且显示任务摘要；完成审批、输入并提交，记录请求 URL、Run ID 与请求体。
  4. 等待子 Run 完成、父 Run 汇聚结果并完成；检查数据库、停靠卡片、输入器与页面最终报告。另在另一轮仅有纯输入待办的子任务上打开详情抽屉，核对“前往补充”同样关闭抽屉并定位卡片。
- **预期结果**：
  1. 子任务卡片等待待办数量准确，仅子任务有停靠待办时父对话输入器仍显示待办锁定提示；来源徽标与任务摘要来自该子任务元数据。
  2. 点击“前往处理”后卡片展开并定位到该组第一个未完成项，页面滚动到 `#interaction-dock-card`；跳转不产生审批或回答请求。
  3. 仅向子 Run ID 对应端点发送一次批量请求，请求体只含该子 Run 的待办，无主 Run 或其他子 Run 项；单次提交锁与字段契约生效，不存在 `waiting_for_input` 中间态。
  4. 提交成功后组内待办清除、来源徽标消失或转入下一组，子 Run 完成一次后父 Run 自动重新入队并产出最终报告；数据库仅一条子 Run 提交记录、一条子 Run 入队事件及相应父 Run 状态通知，无父 Run 被直接以子 Run 待办提交的记录。

#### UUI-47 页面刷新与流恢复后的停靠批量待办

- **优先级 / 层次**：P1 / E2E
- **依据**：设计 §4、§5.2、停靠改造 1
- **步骤**：
  1. 触发主对话混合批次并等待停靠卡片出现，记录初始待办 ID、总数与页面内容；翻页确认各项。
  2. 在未提交时刷新页面；等待会话与运行详情重新加载。
  3. 在停靠卡片中重新完成全部决策并一次提交；在提交响应前使浏览器短暂断网或中断 SSE，恢复后继续观察；若首次响应未到达则使用相同载荷重试。
  4. 观察运行恢复、最终结果、停靠卡片与网络请求计数。
- **预期结果**：
  1. 刷新后 Run 仍为统一等待态，停靠卡片依据详情 `pending_interactions` 重新出现，分页总数、待办顺序、类型与 ID 和刷新前一致；不出现旧等待状态、重复待办、旧事件面板或并排多卡。
  2. 刷新后重新填写可以完成提交，请求只发送一次，或在网络重试下复用同一 `request_id` 由服务端重放，数据只应用一次。
  3. SSE 恢复或快照重连后，停靠卡片与运行状态依据权威值展示；提交成功清除待办并取消输入器锁定，界面继续展示排队、运行直至最终完成，不重复消费工具结果或重复提交。
  4. 若刷新期间仅有子智能体待办，卡片自动展开并显示来源徽标，输入器仍保持待办锁定。

#### UUI-48 两个子任务并发等待与停靠卡片独立提交

- **优先级 / 层次**：P1 / E2E
- **依据**：设计 §3.3、§5.2、停靠改造 1、2
- **前置配置**：父代理可并发派发两个子任务 `调研助手`、`财务助手`，两个子代理分别返回可区分的混合批次，调用 ID 与输入请求 ID 不同。
- **步骤**：
  1. 触发父 Run 同时派发两个子 Run；等待两个子 Run 均进入统一等待态。
  2. 在父对话观察两个子任务待办数量；在停靠卡片用顶部分页切换确认两组的来源徽标与内容，并在两组分别留下草稿。
  3. 切到 `调研助手` 完成并提交；等待其入队或运行，观察卡片当前页、另一子任务与输入器。
  4. 切到 `财务助手` 完成并提交；等待两个子 Run 完成与父 Run 最终回复，核对网络请求与数据库。
- **预期结果**：
  1. 只有一张停靠卡片，分页总数等于两个子任务去重后的待办总数；每页显示正确来源徽标，A、B 的审批与输入不混入或重复。
  2. 草稿在分页切换后保留；提交 A 仅向 A 的 Run ID 发送且请求体只包含 A 的完整待办，卡片移除 A 的页并保留 B 的待办与草稿，输入器仍保持待办锁定。
  3. 提交 B 同样仅向 B 的 Run ID 发送一次，包含 B 的完整待办；两张组提交成功后停靠卡片消失，输入器待办锁定解除并按父 Run 状态展示。
  4. 两个子 Run 均完成后父 Run 自动重新入队并聚合两者结果；数据库各有一条对应提交记录、一次各自状态迁移，无跨子 Run 消费或重复执行。

### 5.7 受影响回归

#### UUI-49 统一等待态的活跃过滤与评测清理回归

- **优先级 / 层次**：P2 / B-PG
- **依据**：设计 §3.3
- **前置数据**：准备 `waiting_for_user_action`、`queued`、`running`、`waiting_for_subagents`、`cancelling` 与各终态 Run；准备一个评测 Trial 已进入终态、但其评测 Run 仍为 `waiting_for_user_action` 的数据集。
- **步骤**：
  1. 校验 `RunStatus.isActive()`、`isTerminalOrWaiting()`、活动 Run 查询与流式连接退出判定。
  2. 调用评测未完成 Run 失败清理与孤儿 Run 回收查询。
  3. 对等待态 Run 执行取消与重新读取。
- **预期结果**：
  1. `waiting_for_user_action` 与 `queued`、`running`、`waiting_for_subagents`、`cancelling` 并列属于活跃状态；`isTerminalOrWaiting()` 为 `true`；活跃查询与流式等待判定覆盖该状态；终态不计入活跃。
  2. 评测清理查询将 `waiting_for_user_action` 视为未完成活跃状态，能够置为失败并写入清理时间与错误码；已进入终态的评测 Run 不在清理范围内。
  3. 等待态取消按 UUI-12 生效，不遗留可继续消费的待办投影或可提交窗口。

## 6. 需求追踪矩阵

| 设计文档验收项 | 覆盖用例 |
| --- | --- |
| §5.1 纯工具审批批次 | UUI-07、UUI-20、UUI-21、UUI-24、UUI-36、UUI-45 |
| §5.1 纯用户输入批次 | UUI-08、UUI-27、UUI-35、UUI-39、UUI-47 |
| §5.1 混合批次挂起、提交、恢复 | UUI-09、UUI-10、UUI-13、UUI-21、UUI-26、UUI-27、UUI-36、UUI-41、UUI-45、UUI-46、UUI-48 |
| §5.1 完整性校验与幂等性 | UUI-14、UUI-15、UUI-16、UUI-17、UUI-18、UUI-22、UUI-23、UUI-24、UUI-25、UUI-37 |
| §5.1 子 Run 场景 | UUI-26、UUI-27、UUI-28、UUI-40、UUI-41、UUI-42、UUI-46、UUI-48 |
| §5.2 停靠卡片中的混合批次展示 | UUI-31、UUI-32、UUI-33、UUI-45、UUI-46、UUI-48 |
| §5.2 未完成决策的提交门禁 | UUI-32、UUI-34、UUI-45 |
| §5.2 完成决策后单次批量提交与运行态切换 | UUI-35、UUI-36、UUI-37、UUI-42、UUI-45、UUI-46、UUI-48 |
| §5.2 主任务与子任务统一交互通道 | UUI-40、UUI-41、UUI-42、UUI-44、UUI-46、UUI-48 |
| 停靠改造 1：挂载分页、审批、输入、跳过、折叠与快捷键 | UUI-31、UUI-32、UUI-33、UUI-34、UUI-35、UUI-36、UUI-38、UUI-39、UUI-40、UUI-41、UUI-43、UUI-45 |
| 停靠改造 2：统一交互通道与提交缓存 | UUI-30、UUI-37、UUI-40、UUI-41、UUI-42、UUI-48 |
| 停靠改造 3：页面接入、跳转定位与输入器锁定 | UUI-40、UUI-44、UUI-46、UUI-47 |
| 停靠改造 4：停靠卡片浏览器全链路 | UUI-45、UUI-46、UUI-47、UUI-48 |
| §2.1 状态、事件、数据库迁移收敛 | UUI-01、UUI-02、UUI-04、UUI-06、UUI-29、UUI-49 |
| §2.2 统一待处理项模型 | UUI-03、UUI-05、UUI-31、UUI-33、UUI-40 |
| §3.1 工具轮次统一挂起与恢复 | UUI-06、UUI-07、UUI-08、UUI-09、UUI-10、UUI-11、UUI-13 |
| §3.2 批量接口、原子性、哈希与幂等 | UUI-04、UUI-05、UUI-06、UUI-14 至 UUI-25、UUI-36、UUI-37 |
| §3.3 活跃过滤与子任务投影 | UUI-02、UUI-03、UUI-26、UUI-27、UUI-28、UUI-40、UUI-41、UUI-49 |
