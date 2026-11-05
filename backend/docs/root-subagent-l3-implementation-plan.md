# Root / Subagent L3 架构实施计划

日期：2026-11-05
设计基线：[Root / Subagent L3 目标架构设计](root-subagent-l3-architecture-design.md)
状态：S0 契约冻结与部署边界已验收完成；S1–S8 尚未实施。

## 1. 目标、范围与决策边界

交付具备直接工具调用能力的 Root，以及可组合 Custom Agent、Skill、MCP 的 Subagent。模型通过原生工具调用协议表达动作，任务通过自然语言 message 传递，执行通过持久化状态机推进。

已确认且实施时不得退回旧提议的约束：

1. Root 与 Subagent 共用执行循环；不保留目标主路径上的固定“决策 → 规划 → 整批等待”链路。
2. Root 可以委派后继续工作；同一子实例可以追加多个任务，实例内串行、实例间并行。
3. 子实例绑定 Run，Run 内复用上下文；Run 终结前关闭实例，跨 Run 只引用历史结果。
4. Subagent 继承 Root 可用内置工具、MCP、Skill 目录，使用独立上下文；不继承已有审批，不暴露也不允许执行六个协作接口。
5. 六个协作工具只保留控制参数与自然语言 message，不增加业务输入 Schema、objective、constraints、资源数组或消息分类。
6. Custom Agent 使用名称、描述、角色指令、可选模型、必需 Skill；首版不引入角色工具白名单。
7. 普通工具按顺序执行；wait_tasks、request_input、finish_task 独占一轮调用，执行前整体校验。
8. Root 文字实时展示；Subagent 通过 finish_task(message) 提交结果，通过 request_input(message) 请求信息。
9. 数据库是事实来源；等待、审批、取消、重试均按稳定身份和执行栅栏恢复。
10. MCP 首版支持 stdio、Streamable HTTP、静态凭据和 Tools，不包括 OAuth、Resources、Prompts。

用户明确暂缓“自然语言任务限制转为强制权限”的设计。本文保留普通授权和审批校验，不新增只读/允许写入模式，也不以“只查询”等 message 内容作为已实现的权限隔离保证。

本文后续的数据布局、模块路径、接口补充和阶段划分属于实施建议，不应被表述为已经落地。涉及部署切换、旧 Run 处置、远端 Worker 去留的选择见第 12 节，不因本文自动获得删除数据或停用服务的授权。

## 2. 当前代码核对与改造入口

以下结论来自本次工作区静态阅读，不代表已通过真实端到端验证。路径相对仓库根目录。

| 能力 | 当前拥有者与已核对行为 | 实施方向 |
| --- | --- | --- |
| Root 路由 | `backend/src/application/orchestration/langgraph/graphs/root.py` 注册 decide_root_action、generate_plan、materialize_execution_plan、wait_for_plan_completion | 将目标主路径替换为统一执行循环，保留请求准备和首次预检索能力 |
| Root 模型 | `application/orchestration/agents/root_agent.py`、`root_decision.py` 使用 answer/plan 结构化契约 | 移除主路径对二选一契约和单独答案生成的依赖 |
| 模型流 | `domain/integrations/llm_stream.py` 仅定义文字与结束事件；`infrastructure/integrations/llm/llm_provider.py` 的文本流明确拒绝工具调用 | 增加工具调用增量及完成语义，使用原生工具绑定和消息协议 |
| Worker 执行 | `application/orchestration/agents/worker_agent.py`、`worker_workflow.py`、`worker_tools.py` 服务单任务执行、工具和审批 | 提取可复用机制，不能把一次 Worker 执行直接等同可复用子实例 |
| Orchestrator | `root_orchestration.py`、`worker_plan_submission.py` 与仓储以 Plan/能力契约为提交单位 | 新增 Run 内实例、任务队列和六个协作操作，不强制将其包装成一轮 Plan |
| Run 生命周期 | `domain/runs/entities.py` 有 queued/running/stopping 等状态；`application/runs/execution_service.py` 的等待回执绑定 RootPlanWait | 扩展暂停类型、finalizing/cancelling 与通用恢复身份 |
| Run 存储 | `models/runtime_models.py` 的 agent_runs 有 Plan 等待字段和会话活动索引；`repositories/run_repository.py` 按 active_run_id 调度 | 修改生命周期事务与索引，等待不得被当作会话空闲或 Run 完成 |
| 执行租约 | `domain/leases/`、`repositories/lease_center.py`、`workers/lease_guard.py` | 复用租约机制，增加子实例/任务执行的资源身份，统一锁顺序 |
| 工具治理 | `application/tools/service.py`、`domain/tools/entities.py`、`infrastructure/tools/native.py` | 统一 Root/Subagent 入口、调用记录与输出处理，适配 MCP |
| 主动补查 | `application/runs/context/service.py` 及 memory/episode/file/knowledge/graph provider 由预检索服务调用，不是已注册的原生模型工具 | 新增受治理的检索工具适配，将已有检索服务显式暴露给 Root/Subagent |
| 工具账本 | `models/tool_operation_models.py` 的 Worker 账本强制关联 plan/task/execution | 通用操作账本支持无子任务的 Root 调用，保留未知结果与幂等边界 |
| MCP | `adapters/mcp.py` 只持久化注册配置；`MCPServerConfig` 和 HTTP 请求偏向 command/args | 增加真实连接、远程 transport 配置、发现与执行，不能把“已注册”当作“已连接” |
| 流式消息 | `application/events/assistant_hub.py` 在内存保存前缀；Run 完成路径使用派生单条助手消息身份 | 增加持久化消息分段和多模型轮次身份，Hub 仅作为缓存 |
| 查询与 UI | `controllers/orchestration_controller.py`、`dto/orchestration.py`、`Chat.tsx`、`RunChainView.tsx` 基于 worker_plans | 改为实例/任务/调用/等待的规范快照，流结束不触发 Run 完成 |
| 数据库初始化 | `infrastructure/persistence/postgres/engine.py` 使用 Base.metadata.create_all | 新表初始化可复用；已有字段和索引变更必须有显式升级方案，create_all 不负责升级 |

`backend/pyproject.toml` 已声明 MCP 和模型相关依赖；这不证明安装版本的原生工具流、远程连接和取消语义已验证，需在对应阶段用实际依赖完成适配测试。

## 3. 目标模块与代码所有权

遵守现有 domain/application/infrastructure/interfaces 分层，不为每种业务建立单独运行时。下列新路径均为拟新增目录。

| 模块 | 建议位置 | 职责 |
| --- | --- | --- |
| 通用 Agent 类型与端口 | `backend/src/domain/agents/`（新增） | 角色版本、实例、任务、消息、调用、等待、结果与转换约束 |
| Agent 执行用例 | `backend/src/application/agents/`（新增） | 公共执行循环、上下文、控制工具、协作工具、结果提交 |
| Run 入口 | 现有 `application/runs/`、`application/orchestration/langgraph/` | 准备请求、进入公共循环、持久化暂停和收尾；不重复实现第二套循环 |
| 调度 | 现有 `application/orchestration/`、`workers/` | 实例/任务领取、消息、等待唤醒、取消回收；复用基础设施而非 Plan 业务限制 |
| Agent/Skill 目录 | 新 `application/agents/catalog.py`、`skills.py` 与对应仓储 | 版本发布、摘要发现、必需 Skill、Run 快照 |
| 通用工具执行 | 现有 `application/tools/` 与 `infrastructure/tools/` | 授权、审批、调用账本、结果与原生/MCP 路由 |
| 模型适配 | 现有 `domain/integrations/llm_stream.py`、`llm_ports.py` 与模型 provider | 供应商事件归一化、工具绑定、流结束原因与取消 |
| MCP 运行时 | `backend/src/infrastructure/integrations/mcp/`（新增） | stdio/HTTP transport、认证、发现、连接恢复与关闭 |
| 持久化 | 现有 PostgreSQL models/repositories | 状态转换、事务、唯一约束、租约栅栏和通知 |
| HTTP / SSE / UI | 现有 controllers/dto、事件服务与 frontend | 配置管理、信息补充、规范快照、任务和流式状态 |

首版建议由平台后台调度器调用统一引擎，不新增一套远端 Subagent 通信协议。现有远端 Worker 能力若需保留，应作为执行适配层单独映射，不得让六个协作工具继续暴露旧业务 Schema；部署处置在 S0 确认。

## 4. 数据模型与事务设计

### 4.1 建议数据布局

优先复用现有 Run、Session、事件、审批、租约和结果存储，不建立重复的状态权威来源。通用 Agent 表使用独立名称，避免与旧 agent_tasks/agent_plans 及其外键混用。

| 逻辑记录 / 建议表 | 最小内容与约束 |
| --- | --- |
| `agent_runs`（调整） | 通用状态、取消原因/epoch、目录快照引用、当前 Root 身份；保留排队入口，替换 Plan 专属恢复字段的主路径 |
| `agent_definition_revisions`、`skill_revisions`（新增） | 不可变版本内容、内容摘要、发布状态；Skill 资源清单与受管存储引用 |
| `run_capability_snapshots`（新增） | Run 创建时的 Agent/Skill/工具定义版本映射；不包含永久授权或凭据 |
| `runtime_agents`（新增） | agent_id、run_id、role、definition_revision、context_cursor、当前 task_id、实例状态；每个 Run 唯一 Root 记录，子实例绑定同一 Run |
| `runtime_tasks`（新增） | task_id、agent_id、run_id、队列序号、message、状态、generation、结果/错误引用、期限；只记录子任务，Root 不伪造子任务 |
| `agent_messages`（新增） | 实例、可空任务、角色、消息类型、模型尝试/调用引用、顺序、内容/结果引用；保存模型对话及补充消息 |
| `agent_model_invocations`（新增） | invocation_id、agent_id、可空 task_id、attempt、状态、结束原因、用量；隔离断流前后的模型尝试 |
| `agent_operations`（新增） | operation_id、模型 invocation/call_index、种类、工具标识与定义版本、参数摘要、原参数、状态、执行身份、结果引用；协作回执也保存于此 |
| `agent_waits`（新增） | wait_id、owner、generation、类型、目标 task_ids、any/all、期限、已处理通知游标、恢复状态 |
| `agent_notifications`（新增） | 收件实例、事件身份、任务/请求身份、顺序和处理游标；处理任务结果、补充信息和关闭通知 |
| 既有 approvals / agent_events / lease 与结果存储（调整复用） | 审批不强制依赖 Plan；事件与业务状态同事务；结果按 run/owner 检查访问范围 |
| 持久化助手片段（新增存储结构） | message_id、invocation_id、chunk_seq、正文、状态与 session_seq；已提交片段才能推送 |

`runtime_agents` 中 Root 记录仅是统一引擎的执行身份，不新增用户可创建的第二个 Root。实际表名和可合并的记录在 S0 数据设计评审确定；不以泛型 JSON 替代可查询状态、归属和唯一约束。持久化 JSON 使用明确类型与序列化边界，外部 MCP 工具参数按其 Schema 校验。

必须有的数据库约束：同一模型调用位置唯一操作；同一 operation 重放请求摘要必须一致；同实例队列序号唯一；任务与实例必须同 Run；每实例至多一个当前任务；每个 wait generation 至多一次有效恢复。旧尝试不得更新当前 generation 的业务状态。

### 4.2 必须原子完成的操作

| 操作 | 同一事务中的事实 |
| --- | --- |
| Run 创建 | 用户消息、Run、能力快照、Root 身份和启动事件 |
| spawn_agent | 验证 Run/调用身份、子实例、初始任务、operation 回执、通知 |
| submit_task | 锁定 Run/实例、检查未关闭、分配队列序号、任务与回执 |
| 任务领取 | 锁实例、确认无当前任务、领取最早 queued 任务、登记执行 generation 与租约 |
| 外部调用入场 | 按与取消相同的 Run/Agent/Task/Operation 锁顺序，核对当前租约、generation、取消 epoch、审批和操作未入场，持久化唯一 admission 身份及在途状态 |
| send_message | 锁定任务并确认非终态、写补充消息、通知；终结先发生则拒绝，禁止写到下一任务 |
| 任务完成 | 栅栏校验、终态、结果引用、释放当前任务位置、Root 通知、后续调度标记 |
| wait 注册 | 保存条件及 generation、核对目标终态/信息请求、登记暂停或立即返回；处理注册竞争 |
| 取消/关闭 | 持久化控制意图、阻止新动作、取消 queued 任务、通知和回执；停止确认另行提交 |
| Run 终结 | 核对调用和审批已收敛、任务全部终态且子实例关闭，保存回复与终态，释放会话活动归属 |

外部模型、MCP、文件和业务操作不放进数据库事务。调用前认领并保存意图，调用后凭有效 generation 保存结果。外部结果未知单独保留，不能用数据库唯一键声称外部 exactly-once。

调用入场与取消必须共享锁或等价的条件更新，作为可实现的原子裁决点。取消先提交时拒绝入场；入场先提交时，该操作已属于在途工作，即使网络发送尚未发生，取消也必须追踪其结束/停止确认，不能把它当作未开始并提前结束 Run。发送前尽可能检查停止信号，但数据库提交与外部网络发送无法原子化，因此不承诺取消之后外部系统绝不收到已入场请求。

入场后执行者失联时，不因租约过期就由新执行者再次发送。保留 admission/operation 身份，先核对原执行者停止及外部事实；具备外部幂等保证时使用同一业务操作键恢复，否则保留待核实/未知结果。旧执行者恢复后仍只能属于原在途操作，不能通过失效身份入场新操作；其迟到事实可进入审计/核对流程，但不能直接覆盖当前状态。未确认原执行者停止时不能宣称资源回收完成。

锁顺序在实施前固定为 Session（需要时）→ Run → Agent → Task → Operation/Wait/Approval；批量对象按稳定 ID 排序。租约获取/续约涉及行锁时纳入同一顺序评审，禁止旧代码与新代码反向加锁。任务等待期间无执行租约，不占模型并发槽；实例仍 busy，下一任务不越过它执行。

## 5. 公共模型与工具执行协议

### 5.1 模型适配

扩展 LLMPort，输入为规范消息、当前工具定义及模型配置，输出为供应商无关事件：文字增量、工具调用增量、正常结束及结束原因。工具增量保留模型调用 ID、index、名称与参数片段；不同调用交错时分别组装。仅完整且正常结束的调用集合可以执行；length、filtered、未知断流不能当作有效完成。

适配器显式绑定工具，不通过 Prompt 输出 JSON 模拟原生工具调用。配置模型不支持工具流时返回能力不支持，不退回文字猜测。现有轻量查询改写和其他独立结构化用例保留原端口，不能为了 Root 改造破坏它们。

先整体校验独占控制规则和所有调用结构，再保存调用集合，逐个执行普通调用。控制混用时整组拒绝。顺序执行遇到审批或取消时保存索引，恢复继续原调用而非再次调用模型生成参数。

如果执行边界收到补充消息，需要先收敛原模型调用集合再重入模型：已完成项保留真实结果；尚未开始的剩余项统一标记为未执行/被新消息取代，为每个原 tool_call_id 保存对应的非执行 tool result，并失效其未执行审批。该规则对任意补充消息保守适用，不要求后端理解自然语言是否属于更正。已经开始的调用先取得完成、停止确认或结果核对事实；结果未知必须如实写入，不能伪造为未执行。为原集合每个调用补齐协议结果后，再追加补充消息并调用模型生成下一步；不能保留悬空调用，也不能继续执行被取代的旧参数。原调用的迟到批准只能被拒绝，不能使它重新执行。

部分文本已对外公开后禁止静默重新生成拼接；无精确续传时保留中断消息，以新消息/尝试显式续答或失败。SDK 内部自动重试不得绕过该规则。

### 5.2 能力暴露矩阵

| 工具类别 | Root | Subagent |
| --- | --- | --- |
| 授权内置/MCP 工具、load_skill、结果读取 | 可用 | 继承可用目录，执行前再检查 |
| 六个协作工具 | 可用 | 不暴露，服务端角色校验拒绝 |
| request_input(message) | 暂停 Run 等用户 | 暂停当前任务并通知 Root |
| finish_task(message) | 不暴露且拒绝执行 | 结束当前任务，不关闭实例 |

### 5.3 六个接口的参数与最小校验

所有参数模型禁止多余字段；message 必须非空。Root 的可信身份由运行时传入，不接受模型提交 run_id、权限、租约或幂等键。

| 接口 | 参数 | 返回 data 的核心字段 |
| --- | --- | --- |
| spawn_agent | agent_type, message | agent_id, task_id, task_status |
| submit_task | agent_id, message | agent_id, task_id, task_status |
| send_message | task_id, message | message_id, delivery_status=accepted |
| wait_tasks | 非空且去重的 task_ids, mode=any/all, timeout_seconds | reason=condition_met/attention_required/timeout, tasks |
| cancel_task | task_id | task_id, status |
| close_agent | agent_id | agent_id, status, affected_task_ids |

所有响应复用 `{ok, data, error}`，error 含 code/message/retryable。跨 Run 操作返回范围错误；已终结任务不能补充消息；关闭实例不接受提交；任务业务“不符合条件”不是协议错误。模型再次发起相同文字的新调用不是原操作重放。

接口边界、超时上限和错误码通过类型定义与契约测试固定，不依赖 Prompt。wait 超时不取消任务；任务信息请求可以打断 all 等待，已处理请求不重复唤醒。

## 6. 上下文、目录和 Skill 的落地

实施建议以数据库发布的不可变目录版本为运行权威来源；YAML/文件只作为导入格式，避免文件监听与管理 API 同时维护两个事实来源。Skill 文件保存到受管资源存储，发布时计算清单/摘要并验证引用。

Run 创建事务冻结可见版本映射。Root 发现摘要、子实例加载角色和必需 Skill、load_skill 读取完整内容，都使用该映射；新发布版本不影响已开始 Run。撤权与禁用另行实时检查。

必需 Skill 加载失败时不启动业务执行，返回可操作错误；不可通过忽略 Skill 假装成功启动。依赖 MCP 未就绪时展示不可用状态，不执行 Skill 中的脚本来绕过工具入口。

子上下文依次包含公共规则、角色指令、必需 Skill、可用能力摘要、任务 message、授权资料。默认不复制 Root 对话、预检索全文、已加载 Skill 内容或其他子实例记录。补充消息在下一模型调用前消费；工具前发现未读补充时，按第 5.1 节先补齐原调用集合的结果并使未执行项/审批失效，再回到模型核对，不能自行解析更正级别。

同一子实例执行新任务时保留历史上下文和 Skill，但重新检查当前权限与实时事实。大结果保存全文和有界预览，统一读取工具按引用获取片段。兄弟实例之间必须显式分享并授权。

上下文压缩以不可变消息记录为来源，保存摘要与覆盖游标；限制、未知结果、当前任务和未完成操作必须保留。账本与审批状态不得从摘要重建。

## 7. HTTP、事件和前端配套

以下为拟新增/调整协议，实施时与 DTO 同步，不是现有端点声明：

| 协议 | 改动 |
| --- | --- |
| 现有提交/停止 Run | 维持幂等和目标 Run 核对；停止遍历 Root 操作及全部子实例 |
| `POST /api/runs/{run_id}/input`（新增） | 接收 request_id 与 message，携带 Idempotency-Key；仅恢复该 Run 有效用户信息请求，不创建第二个 Run |
| `GET /api/runs/{run_id}/orchestration`（调整） | 规范返回 Run、agents、tasks、pending_input、approvals 与必要结果引用；目标主路径不返回伪造 worker_plans |
| Agent / Skill 管理接口（新增） | 列表、详情、校验并发布新版本、启用/禁用；先提供最小管理表单，不实现市场和分发系统 |
| MCP 管理接口（调整） | transport 区分 stdio/HTTP、静态凭据引用、连接状态、错误与工具发现，不回传明文凭据 |
| SSE（调整） | 保存并重放消息片段、任务/实例状态、信息请求、审批、Run 终态；沿用可补读事件序号 |

六个协作工具是内部模型工具，不要求一比一增加公共 HTTP 写接口。管理动作、用户输入和工具调用分别执行身份及范围检查。

Root 一轮 Run 可以有多条助手消息，消息身份必须包含模型 invocation/attempt，不能继续将所有输出合并到 `assistant:{run_id}`。MESSAGE_COMPLETED 仅表示一条消息结束，不等于 Run 完成。Hub 可缓存，但重启恢复必须来自持久化消息/片段。

前端改动入口：`frontend/src/api/client.ts`、`types/index.ts`、`types/events.ts`、`store/chatStore.ts`、`components/Chat.tsx`、`components/pages/RunChainView.tsx`、`ToolsView.tsx`、`McpView.tsx`。增加 Agent/Skill 管理视图和任务记录展开，不默认展示隐藏推理或内部凭据。

用户信息请求展示明确的回复入口和 request_id 关联；新话题不能猜测为补充。waiting_user 不解除原 Run 的实例归属；会话新请求调度策略在 S0 确认。已确认的取消、失败、未知结果和停止未确认必须在 UI 区分。

事件驱动更新配合规范快照补读；现有轮询只是补偿，不承担执行推进。前端不得把文字流关闭、wait 超时或 close 回执当作终态。

## 8. 实施阶段与交付门槛

各阶段按 Root → Implementer → Reviewer → Root 验收执行，Reviewer 审查实际 Diff；发现有效问题回 Implementer 修复再复审，最多三轮。本文不替代用户对代码实施的确认。

```mermaid
flowchart LR
    S0[ S0 契约与切换边界 ] --> S1[ S1 数据与事务 ]
    S1 --> S2[ S2 原生模型流 ]
    S2 --> S3[ S3 Root工具循环 ]
    S3 --> S4[ S4 子实例协作 ]
    S4 --> S5[ S5 Agent与Skill ]
    S5 --> S6[ S6 MCP运行时 ]
    S6 --> S7[ S7 UI与恢复整合 ]
    S7 --> S8[ S8 端到端与切换 ]
```

### S0：冻结契约与部署边界

- 对照设计文档建立状态转换、事件、错误、模型工具 Schema 和数据记录的明确类型；确认运行时控制消息和业务自然语言分离。
- 输出数据库变更清单、锁顺序、旧路径退役清单与发布切换步骤，不执行数据库或服务变更。
- 确认旧 Run/检查点处置、远端 Worker 是否保留、同会话等待期间新请求策略、目录存储、凭据存储与配置默认值。
- 明确最终只有一条目标执行主路径；阶段内部适配不演变成长期兼容框架。

验收：设计决策逐条映射到可实现契约；未确定的部署事项有明确阻断范围；无需猜测任务参数或自然语言权限。

### S1：持久化与状态转换底座

- 增加通用 Agent/Task/Operation/Wait/消息等类型、模型和仓储；扩展 Run 状态及其查询索引。
- 实现第 4 节事务、幂等回执、实例任务串行、generation 栅栏、外部调用入场/取消原子裁决、事务事件和持久化通知。
- 将通用暂停回执替换 Plan 专属 root_wait 身份，区分 queued、waiting、finalizing、cancelling；更新 Run claim/complete/fail/stop 条件。
- 提供批准的数据结构升级与全新 schema 初始化验证，禁止依赖 create_all 更新已有数据库。

验收：真实 PostgreSQL 并发测试证明同实例不双领任务，关闭与提交、完成与取消、消息与终态竞态正确；调用入场与取消只有一个先序结果，失联在途操作不会因重新领取而重复发送；跨 Run 拒绝；重复 operation 不重复创建。业务模型尚不接真实副作用。

### S2：原生工具流适配与持久化消息

- 扩展 LLMPort/LLMStreamEvent，适配文本、交错工具参数、完整结束与取消，显式绑定工具。
- 增加模型 invocation/attempt、消息和流式片段保存，提交后推送，SSE 按游标补读。
- 禁用绕过应用策略的流式内部重试；正常 stop、tool calls、length、filtered、异常断流分别测试。
- 保持查询改写等非 Root 结构化调用原有语义。

验收：脚本化模型流证明半截参数从不执行，控制混用整轮拒绝，断流不静默拼接；进程重启可重放已展示片段。实际模型适配冒烟在获准环境验证，不能以 fake 结果代替。

### S3：Root 直接工具执行闭环

- 建立公共 Agent 执行循环，由 Root 请求准备/首次预检索进入；新增统一入口下的检索工具适配，复用 ContextAcquisitionService 及现有 provider，覆盖事实记忆、当前作用域任务回顾、授权附件、就绪知识库与可用图检索。查询的会话/项目/资源范围由可信上下文核对，返回资料摘要、来源引用及 empty/failed/timeout 等真实状态，不能把预检索为空解释为资料不存在。后续 Subagent 继承这些工具，但不继承 Root 的完整检索结果。
- 接入统一内置工具目录、调用账本、授权、审批和结果引用；Root 调用无需 plan_id/task_id。
- 接入 request_input、Root 状态恢复、finalizing 和预算/取消检查；不要增加固定最终答案模型调用。
- 在新路径验证后替换旧 answer/plan 决策、规划和独立答案生成的启动装配；无调用者代码的删除在 S8 清理确认。

验收：Root 直接读取并总结、预检索不足后主动补查、审批写入、拒绝审批、澄清后恢复均完成；使用真实应用装配验证检索授权与引用，没有伪造子任务。多工具集合在首项完成或等待审批时收到补充消息，重启后每个原调用均有真实或非执行结果，旧审批不再执行旧参数；任意中断点恢复不重复执行已确认调用。

### S4：Run 内 Subagent 与六个协作工具

- 以通用角色启动子实例，复用 S3 引擎；实现六工具、finish_task/request_input、实例队列与独立上下文。
- 接入后台调度、Root 收件箱、any/all/attention/timeout 等待，以及注册后复查和周期补偿。
- 双重禁止子实例协作工具；任务结果与操作事实分离，业务否定结论可正常成功。
- 实现 cancel/close、Run 自动关闭子实例及停止确认；取消期间不释放仍运行操作的资格。

验收：两个子实例并行、Root 继续工作、同实例排队/追加、信息补充、迟到消息拒绝、结果重复读取、禁止递归和跨 Run 引用；故障注入覆盖通知丢失、旧租约和等待注册竞争。

### S5：Custom Agent、Skill 与上下文

- 实现精简角色目录、通用回退、可选模型继承/覆盖、不可变版本与 Run 创建时快照。
- 实现 Skill 发布、摘要、load_skill、必需加载、参考资料/脚本受管读取及依赖检查。
- 实现大结果引用、跨实例资源校验、上下文压缩与审计引用；角色工具能力按已确认继承规则计算。

验收：仅增加配置和 Skill 即可创建专业角色；运行中更新不改变当前 Run 版本，禁用及时生效；必需 Skill 缺失不执行；Skill 无法扩权或直接运行脚本；新任务不会沿用旧审批。

### S6：MCP 真实运行时

- 替换仅保存配置的运行时缺口；stdio/Streamable HTTP 连接、静态认证、健康状态、tools/list 发现与工具调用接入统一入口。
- 使用带 transport 判别的配置类型扩展当前 command 配置；工具稳定命名、参数 Schema、版本比对、治理保存与脱敏。
- 隔离单连接失败；连接重建与业务调用重试分别处理；取消和关闭回收 transport 资源。

验收：本地测试 MCP 与 HTTP 测试服务完成发现、调用、审批、断线、超时和关闭；更新不兼容 Schema 后旧调用被拒绝；共享连接不被单个 Run 清理误关；凭据不出现在 API、事件或日志。写操作响应丢失不自动重做。

### S7：HTTP、UI 与恢复整合

- 接入第 7 节规范快照、信息补充、目录管理和 MCP 管理；更新前端类型、投影、消息身份和终态判断。
- 展示 Root 流、子任务、信息请求、审批、产物及错误，实例关闭回执与确认分别展示。
- 按数据库事实完成重连、重复 SSE 去重、快照补读，移除目标路径对 worker_plans 的展示依赖。
- 补齐预算、超时扫描、失联租约恢复、消息压缩与 Run finalizing 的后台恢复，不把服务内存当作恢复来源。

验收：浏览器重连不重跑；用户补充准确恢复原 Run；控制操作与终态一致；后端重启后等待和取消继续收敛。类型检查、构建和真实浏览器场景通过。

### S8：完整验收、退役与发布准备

- 执行第 10 节矩阵，输出区分 fake、真实 PostgreSQL、真实模型、真实 MCP 和浏览器覆盖的报告。
- 检索并移除新主路径不再调用的旧 Plan 决策/提交/恢复及前端投影代码；远端 Worker/旧数据仅按 S0 批准范围处置。
- 单一启动装配启用完整闭环，不以维护双套主流程实现默认回退。
- 准备备份、升级验证、停止旧执行者、依赖检查和发布检查；实际升级、停服务、清理数据或部署需用户相应授权。

验收：全部首版能力有可重复结果；没有未处理阻断问题；没有旧消费者继续写新状态；回退步骤不包含未经授权的 destructive 操作。最终由 Root 验收，不绕过独立审查。

## 9. 恢复、取消和故障注入检查点

| 注入位置 | 预期恢复 |
| --- | --- |
| spawn 事务提交后、响应前 | 原 operation 返回同一 agent/task |
| 调用意图已保存、外部调用前 | 认领原调用，不能新建替代身份 |
| 调用入场提交后、网络发送前发生取消 | 视为原在途操作，追踪停止/完成，不提前终结；取消若先于入场则禁止发送 |
| 外部操作已发生、结果提交前 | 业务幂等/查询核对；无法核对保留 unknown |
| 已提交结果、通知发布前 | 事务事件补发，结果只推进一次 |
| 检查任务状态后、登记 wait 前 | 注册/复查不漏完成，周期核对可恢复 |
| 暂停后、审批/用户输入到达时 | 校验 request/wait generation，恢复原调用或原任务；补充消息取代未执行调用时先保存每项非执行结果并失效旧审批 |
| 取消已提交、完成结果迟到 | 保留外部事实，禁止后续动作，不覆盖当前终态 |
| 旧执行者失联后重新出现 | generation/lease 拒绝新入场及状态覆盖，原已入场操作不盲目重发，保留审计并核对停止 |
| 部分文字已展示后模型断流 | 旧消息标中断，新尝试独立展示或失败，不静默拼接 |
| Run 已收尾但进程退出 | 读取持久状态继续关闭，确认后再终结 |

状态扫描器处理孤立执行、过期审批、等待超时和 finalizing/cancelling，不靠前端轮询驱动。结果 unknown 与远端未确认停止不等价：前者是业务结果不确定，后者禁止伪造已释放的执行资源。

## 10. 验证矩阵与执行方法

| 层次 | 必须覆盖 | 通过标准 |
| --- | --- | --- |
| 类型/单元 | 工具 Schema、状态转换、原生流组装、独占控制、角色限制、Skill 版本/压缩、多工具集合收敛 | 覆盖合法与非法边界；无悬空 tool_call_id，不能仅镜像实现断言 |
| PostgreSQL 集成 | 唯一约束、抢占、事务通知、wait 竞争、cancel/close、跨 Run 隔离、旧租约 | 至少两个独立执行者制造竞争；实际数据库确认唯一结果 |
| MCP 集成 | stdio 和 HTTP、发现、静态认证、重连、取消、Schema 变更、未知写结果 | 使用受控真实协议服务；不依赖外部业务账户 |
| 模型适配 | 模型原生工具流、文本与调用交错、结束原因、部分输出错误 | fake 与真实模型分别报告；真实模型不可用时明确未验证 |
| 应用集成 | Root 直接工具、专业子实例、并行/追加、补充、审批、Run 回收、重启 | 走真实 create_app 装配与数据库，不能仅用默认测试内存依赖 |
| 浏览器 | 流式、任务展开、输入关联、审批、取消、重连、管理配置 | 核对可见状态和后端事实，完成 typecheck 与 build |

现有测试可复用/调整的入口包括 `test_configured_llm_provider.py`、`test_run_execution.py`、`test_event_stream.py`、`test_run_cancellation.py`、`test_execution_lease_center.py`、`test_run_finalization_recovery.py`、`test_cross_run_approval_isolation.py`。新增协作和目录用例按新类型命名，不继续用 Plan fixture 掩盖目标模型。

后续阶段的示例执行命令（当前仅记录，未执行）：

```sh
# 仓库根目录；优先阶段相关用例，最后执行完整后端回归。
.venv/bin/python -m pytest -q backend/tests/unit
.venv/bin/python -m pytest -q -m integration backend/tests/integration
```

集成测试需要显式的 ATHENA_TEST_DATABASE_URL，使用隔离 schema 并确保清理；环境变量不在文档中写凭据。`backend/tests/conftest.py` 默认覆盖应用依赖为内存替身，因此真实应用验收必须显式装配 PostgreSQL 依赖，不能把默认 create_app 测试称为生产闭环。

```sh
# frontend 目录
npm run typecheck
npm run build
```

真实模型测试需要可用且获准使用的模型配置，费用与外部业务操作不由本次文档请求授权。任何跳过的 PostgreSQL/模型/MCP/浏览器验证在报告中分别列出，不把“其余通过”表述为完整验收。

## 11. 阶段完成证据与审查要求

每阶段交付：目标与实际 Diff、数据库/API/事件影响、对应测试命令与结果、故障注入证据、未覆盖环境、Reviewer PASS 或 CHANGES_REQUIRED。每个 Finding 包含位置、触发、影响、修复建议。

完成一次阶段不代表新架构全部可用。S3 仅证明 Root 直接工具闭环，S4 仅证明协作基础，S6 才包含真实 MCP，S8 才能形成全量验收结论。阶段间不绕过有效审查问题。

文档、测试、UI 中统一区分：接口接收成功、任务执行成功、外部业务已受理、业务完成、Run 完成。禁止将 cancel/close 回执当作停止确认，将文本流结束当作 Run 结束。

## 12. 就绪程度、待确认项与下一动作

目标职责、六个协作工具、生命周期、能力继承、Skill、MCP 范围与恢复原则已明确。用户已明确授权实施 S0 契约冻结与部署边界；S0 不包含生产接线、数据库升级或部署。

实施前需要确认的边界：

| 事项 | 原因 / 建议处理 |
| --- | --- |
| 旧 Run、检查点和 schema 升级 | 目标设计不等于旧数据可直接转换；确认排空/停止、只保留历史或迁移策略，再编写显式升级步骤，不自动清理用户数据 |
| 远端 Worker 去留 | 已有独立注册/HTTP 执行体系；首版目标无需新增远端协议，但停用、适配或保留范围需确认 |
| 同会话 waiting_user 时的新目标 | 保留原 Run 还是先取消，不能猜测关联；保留现有会话串行约束作为实施建议，补充走 request_id 专用入口 |
| 目录及凭据存储 | 目录数据库发布/文件导入为建议；静态凭据使用部署侧秘密引用，确认运行环境，不在普通 JSON 或模型上下文保存明文 |
| 默认预算和等待配置 | 复用配置体系，在 S0 给出有界默认值及部署覆盖；需验证不沿用 Root 旧决策次数限制导致循环过早终止 |

这些事项不阻塞本次文档交付，但在对应阶段实际实施或切换前必须落实。不得通过默默选择 destructive 策略解决。

用户暂缓的自然语言限制到强制权限映射继续保持待定，不作为再次询问或阻塞文档的理由，也不在验收中宣称已实现该保证。

S0 已通过独立 Reviewer 复审并由 Root 验收。下一阶段为 S1 数据与事务底座；S1–S8 尚未实施，不因 S0 授权而自动获准实施。任何改变已确认架构的选择需重新确认；普通实现细节在既定范围内由实施与审查解决。
