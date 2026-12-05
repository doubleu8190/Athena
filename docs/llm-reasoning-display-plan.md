# LLM 思考过程展示与留存实施方案

## 已确认的行为

- 主助手的每一轮模型调用都纳入范围。只要模型在 `reasoning_content` 或 `reasoning` 中返回了思考文本，用户就能实时看到，并在该轮保存后按顺序回看。调用工具、等待审批或等待用户输入前已经保存的轮次继续保留。
- 同一 Run 使用一个「思考过程」折叠区。开始收到思考时自动展开，收到正文时自动折叠。用户手动切换后，本次展示保留其选择。历史视图默认折叠。没有思考文本时隐藏入口。
- 刷新或重新打开会话后仍可查看已保存轮次。成功时入口位于对应助手回复正文上方，失败或取消时入口位于对应 Run 的状态旁。后来发送新消息或重试，旧 Run 的已保存记录仍可查阅。
- 某轮生成中被打断时，服务端保留先前已经提交的轮次。正在生成的片段可能只在当次连接可见。首期按主助手 Run 展示，并以模型返回的结构化思考字段为数据来源。

## 当前实现

| 位置 | 当前行为 |
| --- | --- |
| [OpenAiStreamingClient](../backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L521) | 增量分别解析正文和思考，整轮结束后返回 `StreamResult.reasoningContent`。 |
| [RunExecutor](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L182) | 主 Run 通过 Redis Pub/Sub 发布临时 `reasoning_delta`。调用前已有受租约约束的 `llm_request_count` 递增。调用结束后只处理正文、工具调用和用量。 |
| [RunStreamService](../backend/src/main/java/com/athena/run/service/RunStreamService.java#L252) | SSE 在线转发思考增量。断线重连通过数据库回放持久事件，无法回放临时增量。 |
| [useRunStream](../frontend/src/features/chat/useRunStream.ts#L74) | 支持正文增量与快照，尚未接收思考增量。 |
| [聊天页](../frontend/src/features/chat/SessionChatPage.tsx#L347)和[会话控制器](../frontend/src/features/chat/useSessionChatController.ts#L269) | 已有当前 Run 的失败和取消卡片。页面默认查询最新 Run。旧失败或取消的 Run 可能没有助手消息，单靠消息行无法提供回看入口。 |

## 实施建议

### 1. 每轮保存，归属到 Run

- 增加 Flyway 迁移，创建 `run_reasoning_rounds`。字段为 `run_id`、`round_no`、`text`、`created_at`，以 `(run_id, round_no)` 为主键，外键关联 `runs` 并随 Run 物理删除。每轮最多一条，正文和推理记录分别存放。轮次号沿用模型调用开始时递增后的 `llm_request_count`，从 1 开始。没有思考文本或调用中断时允许出现轮次号间隔。
- 在 [RunExecutor](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L241) 的模型流正常返回后，先提交该轮非空思考，再进入最终答案、工具调用、挂起或轮次上限等分支。所有这些路径共用同一个保存点。思考文本在同一轮原样保存，沿用模型客户端现有单轮文本限制。建议用文本渲染，保留换行。
- 保存使用短事务。锁定对应 Run 行并核对主 Run、`worker_id`、`execution_epoch` 和允许写入的当前状态，再按主键幂等插入。首期以 `running` 为写入条件。取消先提交时拒绝本轮写入，轮次记录先提交时保留该轮。失去租约的 Worker 同样退出当前执行路径。遇到实际存储错误走既有 Run 失败处理，已经提交的轮次可继续读取。
- 同一事务内复用 [RunEventPublisher](../backend/src/main/java/com/athena/run/service/RunEventPublisher.java#L69) 写入轻量事件 `run_reasoning_round_saved`，载荷只有轮次号。事务提交后广播。幂等重复写入时也只保留一个对应事件。这样在线客户端可以立即补齐断线漏掉的片段，重连后也可以通过持久事件对账。

### 2. 提供授权读取和历史入口

- 在 [RunController](../backend/src/main/java/com/athena/run/controller/RunController.java#L37) 下增加 `GET /api/v1/sessions/{session_id}/runs/{run_id}/reasoning`。复用 Run 和会话所有者校验，检查会话仍可访问，通过主 Run 限定读取范围。按轮次号升序分页，用 `after_round` 表示上一页最后一轮。列表项返回 `round_no` 和 `text`，响应给出下一页游标。使用较小页大小和响应大小预算，单条超过分页预算时仍可作为一页返回，避免丢失整轮内容。思考正文只通过该接口按需读取，SSE 快照和事件只携带必要的轮次标识。
- 在现有消息历史及对应快照投影加入轻量的 `has_reasoning`，供历史助手回复决定是否显示入口。Run 列表和详情也提供该标识，供失败、取消和当前执行中的 Run 使用。每页通过数据库关联或一次批量查询计算存在性，展开后才查询历史思考正文。更新前端 API 类型和 SSE 解析。
- 复用当前失败和取消状态卡作为最新 Run 的入口。对已经被新 Run 替代的失败或取消记录，建议在聊天页提供一个可分页的「执行历史」入口，复用已有 [Run 列表接口](../backend/src/main/java/com/athena/run/controller/RunController.java#L61)。历史项保留原 Run 的状态，直接展开其记录，查看历史时保留当前聊天正在跟踪的 Run。重试使用新 Run ID，两次执行分别查询。
- 历史数据沿用会话访问与删除语义。部署顺序为先迁移数据库，再发布后端和前端。旧 Run 和从未收到结构化思考内容的 Run 返回空记录或 `has_reasoning=false`。旧正文直接按原样展示，历史模型上下文和摘要继续只读取现有消息内容。

### 3. 接入实时和历史展示

- 在 [useRunStream](../frontend/src/features/chat/useRunStream.ts#L74) 接收 `reasoning_delta`，在载荷中新增 `round_no`。沿用 SSE 帧已有的 Run 和执行代次校验。思考与正文分别累计，复用现有批量刷新的方式。缓存按 Run、执行代次和轮次归属，旧执行代次的临时内容在切换时清理。
- 打开会话、重连、收到轮次保存事件或进入等待和终态时，按当前 Run 对账已保存轮次。查询结果以轮次号替换对应临时文本。若保存事件与最后几个增量交错，已保存版本优先，并忽略该轮迟到的临时增量。断线期间已结束的轮次恢复全文，尚未结束的轮次可以先显示重连后收到的片段，待它提交后恢复全文。
- 在 [ChatMessageRow](../frontend/src/features/chat/ChatMessageRow.tsx#L178) 及状态卡旁复用同一折叠组件。收到第一段思考即可展示，即使正文还为空。历史成功回复按自己的 `run_id` 加载，失败和取消视图按对应状态卡的 `run_id` 加载。快照切换到历史消息时复用已加载的数据，保证同一 Run 只显示一处。读取失败时在折叠区内显示重试入口。

## 实施顺序与验收

1. **存储和读取。** 新增迁移、轮次落库及读取契约。验证有工具调用的多轮 Run 保存顺序正确，等待审批后刷新可读取此前轮次，恢复后轮次继续递增。验证最后一轮、达到调用上限的轮次，以及取消与保存竞争的两种顺序。旧 Worker 重写、重复提交和跨会话读取分别验证。
2. **实时渲染与对账。** 验证只有思考增量时就出现折叠区，正文出现后按默认规则折叠，手动切换会被尊重。在跨轮次、断线重连和收到迟到增量时，已保存文本完整且每轮只出现一次。生成中没有返回思考文本时保持隐藏。
3. **历史与终态。** 验证成功、失败、取消三种结果在刷新及重开后都能查看已保存轮次。再发一条消息或重试失败任务后，仍可从历史找到旧 Run。验证老消息、分页、不返回思考字段的模型以及 API 读取失败的表现。子 Agent 执行保持现有投影。

优先扩展现有的 `RunExecutorTest`、`RunControllerTest`、`RunStreamServiceTest`、`runStream.test.tsx` 和 `sessionWorkbenchM25.test.tsx`。迁移外键、事务锁和取消竞争使用 PostgreSQL 验证。

核心行为、保存时机和历史入口已有明确落点，可以按上述顺序开始实施。表名、接口路径、分页预算和「执行历史」的入口位置是实施建议，随实现评审一起确认。本文依据工作区源码编写，尚未验证实际运行环境中的写入和恢复。
