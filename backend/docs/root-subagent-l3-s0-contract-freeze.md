# S0：契约冻结与部署边界

日期：2026-11-05
基线：[目标架构](root-subagent-l3-architecture-design.md)、[实施计划](root-subagent-l3-implementation-plan.md)。

## 1. 状态与交付范围

用户已授权实施 S0。本文冻结目标契约与保守部署边界；类型和契约测试的实际完成情况以本文件末尾的验收记录为准。S0 不装配新引擎、不修改现有 Run/模型/HTTP 运行行为，不创建或升级数据库，不关闭服务，不清理记录。

新增 Python 契约应放入独立的 domain/agents、application/agents 包，不导入生产启动装配。现有 RunStatus、EventType、LLMPort 和 PostgreSQL metadata 在 S0 保持原行为，S1/S2 再接入。这里的“冻结”是新协议基线，不表示系统已经按新协议执行。

## 2. 状态与转换

| 对象 | 状态 | 合法转换 |
| --- | --- | --- |
| Run | queued | running、cancelling |
| Run | running | waiting_agents、waiting_approval、waiting_user、finalizing、cancelling |
| Run | waiting_agents / waiting_approval / waiting_user | running、cancelling |
| Run | finalizing | running、completed、cancelling |
| Run | cancelling | cancelled、failed（以终止原因区分） |
| 实例 | idle | busy、closing |
| 实例 | busy | idle、closing；处理下一任务时可保持 busy |
| 实例 | closing | closed |
| 任务 | queued | running、cancelled |
| 任务 | running | waiting_approval、waiting_input、succeeded、failed、cancelling |
| 任务 | waiting_approval / waiting_input | running、cancelling |
| 任务 | cancelling | cancelled、failed（不可恢复错误且工作已收敛） |

终态不可重开。相同状态的重复事件可以幂等返回，但不是一次新的转换；必须核对原操作身份。失败路径在进入终态前完成在途操作核对与回收，不能把租约过期视为停止确认。Root 的 BUSY 实例没有 current_task_id；Subagent 的 BUSY 实例必须绑定一个运行中的任务。

操作入场时 Root 仅可在 Run running 入场。Subagent 必须绑定同 Run 的 BUSY 实例和当前 RUNNING 任务，并通过 operation、agent、task、generation、cancellation_epoch 与租约身份的交叉校验；它可以在 Root 等待子任务、审批、用户输入或 Run finalizing 时继续已接收任务。Run finalizing 不自动取消已接收的子任务，Root 收尾必须等待其收敛；queued、cancelling 和终态 Run 不允许子操作入场。

实例 role 为 root/subagent。Root 是统一运行时身份，不是可通过 spawn 创建的角色类型。子实例绑定 Run；任务结束可继续使用，Run 终结前自动关闭。

## 3. 工具契约

| 工具名 | 参数（禁止额外字段） | 可见角色 | data 回执 |
| --- | --- | --- | --- |
| spawn_agent | agent_type、message | Root | agent_id、task_id、task_status |
| submit_task | agent_id、message | Root | agent_id、task_id、task_status |
| send_message | task_id、message | Root | message_id、delivery_status=accepted |
| wait_tasks | task_ids、mode、timeout_seconds | Root | reason、tasks |
| cancel_task | task_id | Root | task_id、status |
| close_agent | agent_id | Root | agent_id、status、affected_task_ids |
| request_input | message | Root/Subagent | request_id；暂停调用，不伪造用户已补充 |
| finish_task | message | Subagent | task_id、status、结果引用 |

mode 只允许 any/all；task_ids 非空且无重复；字符串去除两端空白后必须非空，不能把数字转换成 ID。message 为自然语言，不增加 objective/input/constraints/kind。Root 与 Subagent 具备可用的 load_skill 和结果读取能力，但不在六个协作工具中重复定义。

成功回执固定 ok=true、data 为对应工具的明确类型、error=null；失败回执固定 ok=false、data=null、error 为 code/message/retryable。不能构造“成功但有错误”或“失败却含成功数据”。wait 返回任务快照，任务结果默认 message + result_ref，不要求业务 JSON。

错误类别冻结为：参数无效、角色禁止、目标不存在、跨 Run/资源范围错误、实例关闭中/已关闭、任务已终结、等待/信息请求已失效、幂等冲突、租约失效、取消已生效、预算耗尽、能力不可用、协议混用、定义不兼容、外部结果未知。具体 code 常量应由类型模块统一导出，不能由各处理器自由拼写。

request_input、finish_task、wait_tasks 独占一轮。执行任何调用前检查整轮；混用时整体拒绝。Subagent 的六工具 Schema 不暴露，服务端仍拒绝其调用。finish_task 对 Root 同样拒绝。

## 4. 可信执行身份与模型事件

模型参数与可信上下文分开。可信上下文至少包含 session_id、run_id、agent_id、role、可空 task_id、operation_id、执行 generation、取消 epoch 和现有 LeaseGrant。Root 的 task_id 为空；Subagent 必须绑定当前 task_id。租约资源和目标身份必须匹配，不能仅验证 token 为正。

operation_id 在调用执行前持久化，由模型 invocation + call_index 唯一定位；恢复复用原身份，内容相同的新调用仍是新操作。原模型 tool_call_id 用于消息协议，不能替代全局 operation_id。

模型事件冻结为 text_delta、tool_call_delta、stream_end。工具增量包含 index、可逐步到达的调用 ID/名称/参数片段，流结束区分 stop、tool_calls、length、filtered、unknown。调用执行要求正常完整结束且参数校验通过。异常通过明确异常/失败结果传播，不能生成成功 stream_end。

模型 invocation 和 attempt 分开编号。已公开的部分文本不得被新生成静默拼接；片段序号只去重同一消息的持久片段，不合并两个尝试。

## 5. 数据记录与约束清单

S1 的新表名以实施计划为基线，本阶段不建立 ORM 表。类型先表达以下事实：

| 记录 | 必须表达的字段/不变量 |
| --- | --- |
| 角色版本 | name、description、instructions、可选 model、required_skills、revision |
| Skill 版本 | name、description、正文、revision、受管资源引用；脚本不自动执行 |
| Run 能力快照 | Agent/Skill/工具版本映射，创建时冻结；不包含凭据或永久授权 |
| Agent 实例 | agent_id、run_id、role、定义版本、status、可空 current_task_id、上下文游标 |
| 子任务 | task_id、run_id、agent_id、message、队列序号、status、generation、期限、结果/错误 |
| 消息 | message_id、agent_id、可空 task_id、顺序、角色、内容、invocation/操作引用 |
| 模型调用 | invocation_id、attempt、归属、结束原因、用量和状态 |
| 操作 | operation_id、归属、参数摘要、调用身份、定义版本、状态、admission 身份、结果 |
| 等待 | wait_id、owner、generation、kind、任务目标/信息请求/审批引用（按 kind 互斥且必需）、期限、通知游标 |
| 通知 | event_id（权威 typed event 引用）、recipient_agent_id、recipient 内顺序、处理游标；通知不复制 event_type、run/task 或 payload |

S1 必须建立：每 Run 唯一 Root、每实例队列序号唯一、每调用位置唯一操作、每实例至多一个当前任务、任务/实例同 Run 的复合外键或等价强约束、每 wait generation 唯一有效恢复、审批唯一关联冻结调用及参数摘要。

待新增表：agent_definition_revisions、skill_revisions、run_capability_snapshots、runtime_agents、runtime_tasks、agent_messages、agent_model_invocations、agent_operations、agent_waits、agent_notifications、助手持久片段。现有 agent_runs、approvals、agent_events、execution_leases、Session 活动归属作受控调整；旧 agent_plans/agent_tasks 不与新表复用身份。

索引必须支持：Run 非终态与 Session 活动归属、实例 queued 任务顺序、待处理通知、等待到期、在途/未知操作、审批到期和待收尾 Run。Base.metadata.create_all 不能替代已有字段/索引升级。

## 6. 事务、锁与恢复

新仓储锁序固定为 Session（需要时）→ Run → Agent（ID 排序）→ Task（ID 排序）→ Operation → Wait → Approval → Lease（复合键排序）；只访问后段对象的事务不得再反向获取前段锁。新领取操作先锁业务对象，再执行事务内租约认领/校验。

独立续租事务只访问 Lease，不回锁业务对象；候选读取不得先持有 Lease 写锁再获取 Run/Task。当前 LeaseCenter 的 DDL 触发器与旧消费者在 S1 接入前审计锁序，不能宣称现有代码已经满足新约定。

外部调用入场与取消使用相同业务锁裁决。取消先提交则禁止入场；入场先提交则属于在途，即使尚未发送请求，也必须核对结束/停止。数据库和网络不能原子提交，不承诺取消后外部系统绝不收到先前已入场的请求。

工具集合遇到补充消息时：已完成结果不变；未入场调用持久化非执行 tool result 并使旧审批失效；已经入场先核对，不伪造未执行。每个原 tool_call_id 均有结果后再交付补充消息并重新调用模型。

wait 注册与状态复查同事务处理；完成事件、信息请求和超时均携带匹配 generation。已处理 attention 由通知游标去重。通知丢失通过状态扫描补偿。任务等待不占执行租约，但仍占实例当前任务位置。

## 7. 事件契约

持久事件外层至少包括 schema_version、event_id/transition_id、session_id、run_id、session_seq、occurred_at、event_type。S0 的 `AgentEventEnvelope` 以 typed union 校验 Run 状态、实例状态、任务状态、操作、等待、信息请求、消息等内容 family 与 event_type 的匹配；wait 内容带 generation 和对应 task/approval/request 身份，不让稳定字段落入无类型字典。此阶段只定义类型，不实现事件总线或仓储。

JSONB 读取必须走严格模型的 `from_json_mapping()`；union 回执使用 `agent_tool_result_from_json_mapping()` 或通用 `validate_json_mapping(adapter, mapping)`。该边界先递归确认对象键和嵌套值属于标准 JSON，再用 `json.dumps(..., allow_nan=False)` 编码并交给 Pydantic JSON 校验，使 JSON enum/time/list 可还原为目标 enum/datetime/tuple，同时保持严格整数/布尔和禁止额外字段。S1 仓储不得直接用 Python strict 模式的 `model_validate()` 解析 JSONB 解码映射，也不为旧记录提供宽松 fallback。

需要表达：Run 启动/暂停/恢复/收尾/终态；实例创建/关闭请求/关闭；任务排队/运行/等待/终态；工具开始/结果/未知；消息接收/消费；信息请求；审批；模型消息增量/结束/中断。沿用既有事件名时必须兼容其真实含义，变更内容以 schema_version 区分，S0 不改变原 EventType。

业务状态与待通知事实同事务。通知只保存权威事件引用与收件人投递状态；S1 消费者按 event_id 读取并校验 AgentEventEnvelope，不把通知反序列化为可与事件冲突的 JSON。至少一次传递、消费者幂等，不能仅靠实时推送保证执行推进。MESSAGE_COMPLETED 不代表 Run 完成，cancel/close 回执不代表停止确认。

wait_tasks 的 waiting_input 快照必须包含 input_request_id 和 input_request_message，其他任务状态不允许携带这两个字段。cancelled 快照可附带已确认的外部副作用摘要/引用或结果未知错误事实；任务仍保持 cancelled，不能将副作用表述为任务成功。

## 8. 配置默认值

以下为新运行时的有界默认基线，不改变当前 Settings；S1/S2 后按阶段接入配置并支持部署覆盖。

| 配置 | 默认 | 有效范围/语义 |
| --- | --- | --- |
| Root 模型调用上限 | 40 | 1–200，等待/恢复本身不计调用次数 |
| 子任务模型调用上限 | 30 | 1–200，按任务重新计数 |
| 每模型轮工具数 | 8 | 1–32，顺序执行 |
| 每 Run 子实例上限 | 8 | 1–32，包含已关闭实例，防反复创建绕过限制 |
| 每 Run 子任务上限 | 32 | 1–256，包含已终结任务 |
| 同时运行子实例数 | 4 | 1–32，且不超过实例上限；等待不占执行槽 |
| message 字符数 | 20000 | 模型工具统一上限；不含完整大结果 |
| wait 默认/最大秒数 | 30 / 300 | 1–300，超时不取消任务 |
| 普通工具默认期限 | 60 秒 | 工具可声明更短期限；部署上限 3600 秒 |
| 审批等待 | 120 秒 | 1–3600 秒，可由部署覆盖；到期返回拒绝/过期事实，不伪造批准 |
| Run 活跃执行预算 | 1800 秒 | 60–86400，累计 Root/子执行耗时，排队/等待不计；计量实现于后续阶段 |
| 子任务活跃执行预算 | 600 秒 | 30–86400，排队/审批/等信息不计 |
| Run 总生存期限 | 86400 秒 | 300–604800，包含等待；到期进入回收，停止未确认则不能伪造终态 |
| 状态补偿扫描间隔 | 1 秒 | 0.1–60 秒，不依赖前端轮询 |
| Agent 执行租约 | 60 秒 | 5–600 秒；续租间隔小于租约的三分之一，默认 15 秒 |

活跃预算与总生存期限各自独立，使用数据库时间判定持久期限；累计并行执行耗时采用各执行区间之和，不能按单条 Root 墙钟遗漏子任务消耗。参数不沿用旧 root_max_turns=4。

## 9. 部署与旧路径边界

### 9.1 S0 立即适用

- 新契约未接入启动装配，既有运行路径继续工作。
- 不迁移、删除或恢复旧检查点，不升级 schema，不停止任何远端 Worker。
- 不读取或输出真实凭据；凭据引用是配置契约，不代表已有秘密存储集成。
- 不开启真实模型或外部业务写测试；纯契约测试不需要网络或数据库。

### 9.2 新运行时的保守默认

- 同会话一个活动 Run，waiting_user 仍占活动位置；新话题提交返回 409，不自动取消或猜测为补充。补充使用 run_id + request_id 的专用入口。
- 目录以数据库发布版本为权威，文件只导入；Run 创建时固定目录映射。
- 静态凭据由部署秘密引用提供，普通业务 JSON 不存明文秘密。
- 新主路径不接旧远端 Worker 协议；旧服务代码在 S0 保留，不自动转换为 Subagent，也不在此阶段退役。
- 旧运行历史保留，旧活跃检查点不自动转换成新协议。是否排空或获准停止、何时切换，由发布 gate 裁决。

### 9.3 发布 gate（未执行）

1. 盘点活动 Run、审批、在途写操作及旧 Worker 消费者；先形成只读报告。
2. 获取旧 Run 排空或停止策略、远端 Worker 处置、数据库升级窗口的明确授权。
3. 备份并在隔离环境验证显式 schema 升级及回退；不依赖 create_all。
4. 冻结新请求入口并排空旧执行者；停止确认前不启动会写同一状态的新消费者。
5. 执行已批准升级，部署单一新主路径，验证新 schema/依赖/目录/秘密引用。
6. 运行 S8 冒烟后恢复入口；历史数据只读保留，不从新进程恢复旧检查点。
7. 失败时按升级验证过的回退步骤处理，禁止简单重启旧消费者消费新协议记录。

旧路径退役清单包括：Root answer/plan 决策与独立规划/答案链、Plan 专属等待恢复、旧 Plan 提交装配、worker_plans 前端投影，以及确认为不再需要的远端消费者。这里只列所有者类别，删除必须在 S8 检查真实引用且经过批准，不能在 S0 删除。

## 10. 暂缓事项与验收记录

自然语言限制到强制权限仍暂缓，不新增权限模式，不声明 message 已实现业务授权隔离。远端 Worker 处置和旧数据切换 gate 未获执行授权，不妨碍独立类型契约的冻结，但阻止相应部署动作。

S0 完成条件：类型与本文一致、六工具及控制工具 Schema 可检查、非法角色/参数/状态/响应被拒绝、版本和可信身份可往返序列化、部署边界清楚、必要契约测试通过、Reviewer PASS。

当前执行记录：用户批准本次以 luna_implementer 替代因任务封装错误无法启动的指定 Implementer。已新增独立 domain/agents 与 application/agents 契约类型及纯契约测试；未接入生产装配，未修改既有 RunStatus、LLMPort、EventType、ORM 或数据库，也没有生产 hook。应用层的 RunCatalogSnapshot 是唯一目录快照 DTO，Custom Agent 版本仅由 application/agents/catalog.py 的定义与修订模型发布，不保留同名 domain 类型。目录分类限制为 agent/skill/tool；租约身份沿用现有 LeaseGrant。前两轮 Reviewer findings 已修复并通过独立复审（PASS）；提交前另行审查发现的 JSONB 读取、默认值关联校验、空白消息片段和非有限数问题也已修复，独立复审 PASS。本轮 focused pytest 45 passed，Root 相关回归 62 passed；py_compile、import/export/type-hints 检查及 git diff --check 通过。未进行真实数据库、模型、MCP 或浏览器集成。类型契约不代表新架构已可运行或部署 gate 已获批准。
