# Athena 系统全链路性能诊断与分阶段实施方案

## 一、背景、目标与约束

### 1.1 目标负载与部署形态
- **部署形态**：多实例水平扩展，需保证多节点间的状态与缓存一致性，不引入破坏水平扩展的本地独占状态。
- **预期负载**：中大型团队并发场景，支持 50–500+ 并发活跃会话。

### 1.2 改动边界与一致性策略
- **允许改动层级**：
  - 后端与前端代码重构、并发模型与缓存优化（不拆分 Web API 与 Worker 进程，不引入沙盒容器预热池）。
  - 数据库索引补充、SQL 改写与 Flyway 迁移。
  - 现有中间件机制升级（利用已有 Redis 实现事件通知、流式多路复用与短缓存，调整 Nginx 上游连接池与连接池参数）。
- **一致性策略**：
  - 鉴权与权限/配置缓存采用**写操作主动失效 + 短 TTL 兜底**（30–60 秒）。
  - LLM 流式输出允许 **20–50ms 微批合并**。
  - 模型凭据缓存严禁将明文 `apiKey` 写入外部存储（Redis 仅缓存密文实体与元数据，进程内通过 `SecretCipher.open` 解封）。
- **降级兜底原则**：现有系统在无 Redis 时支持安全降级，所有新增 Redis 缓存与 Pub/Sub 通道均保留在 Redis 不可用时回退 PostgreSQL 或定时轮询的兜底路径。

### 1.3 近期代码演进基线与前置核查项
1. **已落地的性能优化与基础能力**：
   - **挂起上下文 Redis 快照（`RunContextSnapshotStore`）**：Run 进入 `waiting_*` 状态前已将内存消息快照写入 Redis（`athena:run:ctx:{runId}`，带 Lua epoch 守卫与 2MB 上限），恢复时由 [RunContextAssembler.java](../backend/src/main/java/com/athena/run/worker/RunContextAssembler.java#L211-L249) 仅增量加载挂起后新增的 `execution_messages`。
   - **同轮工具与子智能体受限并发**：`ToolRoundCoordinator` 与 `SubagentRunCoordinator` 已支持非审批轮次并发执行（`athena.workers.run.tool-concurrency: 4`）。
   - **高频更新表 `fillfactor`**：[V1__initial_schema.sql](../backend/src/main/resources/db/migration/V1__initial_schema.sql) 中 `runs` 与 `run_tool_calls` 已配置 `WITH (fillfactor = 80)`。
   - **HTTP 客户端连接池与优雅停机排空**：[application.yml](../backend/src/main/resources/application.yml) 已配置 `athena.http-client` 连接池；[RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java) 已支持 `execution_deadline_at` 强制截止与 `shutdown-drain-seconds: 30.0` 停机排空。
2. **多实例数据库连接容量约束**：设单实例 HikariCP 最大连接数为 $C$，实例数为 $N$，需满足 $C \times N + \text{管理预留} < \text{PostgreSQL max\_connections}$（例如 4 实例 × 20 连接 + 20 预留 = 100）。
3. **Flyway 迁移版本核查**：[db/migration](../backend/src/main/resources/db/migration) 目录当前已收敛为单一基线文件 [V1__initial_schema.sql](../backend/src/main/resources/db/migration/V1__initial_schema.sql)，且全库字段已完成命名规范化（如 `auth_sessions.revoked_at`、`knowledge_jobs.status` 枚举为 `'queued' | 'processing' | 'retry' | 'done' | 'failed'`），新增索引迁移统一使用 **`V2__performance_indexes.sql`**。

---

## 二、全链路核心瓶颈诊断汇总

| 优先级 | 链路 | 问题 | 关键代码位置 | 50–500 并发下的主要影响 |
| --- | --- | --- | --- | --- |
| P0 | 数据库与连接池 | HikariCP 默认连接数过小（5）；每请求鉴权（含 `authenticate`、`verifyActiveSessionUser`、`requireSuperAdmin`）双查 DB；在途 Run 每秒查库检测取消 | [application.yml](../backend/src/main/resources/application.yml#L11-L12)、[AuthService.java](../backend/src/main/java/com/athena/auth/service/AuthService.java#L114-L169)、[RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L364-L370) | 连接池快速耗尽并触发请求排队超时；取消轮询（1 次/秒/Run）与逐 Run 心跳（1 次/5 秒/Run）对 PostgreSQL 形成持续读写放大 |
| P0 | SSE 与 Redis | 每条 SSE 连接独占一条物理阻塞 Redis 连接（`XREAD BLOCK`），且 LLM 逐块同步执行 `APPEND_DELTA_SCRIPT` Lua 脚本 | [RedisStreamConfig.java](../backend/src/main/java/com/athena/config/RedisStreamConfig.java#L104-L107)、[RunStreamService.java](../backend/src/main/java/com/athena/run/service/RunStreamService.java#L217-L234)、[RunEventPublisher.java](../backend/src/main/java/com/athena/run/service/RunEventPublisher.java#L54-L91) | 500 并发 SSE 占用 500 条物理 Redis 连接；500 并发流产生约 15,000–25,000 次/秒 Lua 执行，推高 Redis CPU 与延迟 |
| P0 | 前端流式渲染 | `progressSlot` 依赖完整 `transientText` 且流式每帧全量解析 Markdown AST | [SessionChatPage.tsx](../frontend/src/features/chat/SessionChatPage.tsx#L253-L293)、[ChatMessageRow.tsx](../frontend/src/features/chat/ChatMessageRow.tsx#L193-L224)、[MarkdownContent.tsx](../frontend/src/shared/ui/MarkdownContent.tsx#L199-L217) | 60fps 下每帧触发顶层组件与进度条重渲染，长回答 Markdown 解析复杂度为 $O(N^2)$，导致主线程掉帧 |
| P1 | 队列与 TTFT | Run 与知识库任务依赖 1 秒固定轮询；每活跃 Run 独立虚拟线程逐条续租；冷启动上下文装配全串行且 3 次重复查 `projects` | [RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java#L131-L140)、[RunContextAssembler.java](../backend/src/main/java/com/athena/run/worker/RunContextAssembler.java#L308-L570)、[KnowledgeWorkerScheduler.java](../backend/src/main/java/com/athena/knowledge/worker/KnowledgeWorkerScheduler.java#L147-L157) | 仅排队阶段平均增加 500ms（最坏 1000ms）首字延迟；冷启动 TTFT 叠加多次串行 DB RTT 与空转轮询浪费 |
| P1 | 数据库查询与索引 | 清理任务缺 `session_id` / `revoked_at` 索引；队列与回收索引未部分索引化；`createRun` 技能快照、`listRuns`、`SubagentProjectionService` 存在 N+1；知识库存在内存分页与大文本加载 | [V1__initial_schema.sql](../backend/src/main/resources/db/migration/V1__initial_schema.sql)、[DatabaseMaintenanceMapper.java](../backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java)、[RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java#L866-L936)、[SubagentProjectionService.java](../backend/src/main/java/com/athena/run/service/SubagentProjectionService.java#L62-L163)、[KnowledgeService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeService.java#L131-L173)、[KnowledgeDocumentService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeDocumentService.java#L568-L586) | 历史数据增长后清理与回收扫描成本飙升；`createRun` 持 `sessions` 行锁时间拉长；列表与 SSE 快照耗时线性恶化 |
| P1 | Nginx 代理层 | 通用 `/api/` 未启用上游 `keepalive` 且缺少 `Connection ""`，SSE 路由未显式关闭 `gzip` | [nginx.conf.template](../frontend/docker/nginx.conf.template#L66-L115) | 高并发下 Nginx 与后端频繁建连/断连，消耗大量临时端口与内核 TCP 资源 |
| P2 | 知识库检索与前端静态优化 | 知识库单次检索重复调用 2 次 `filterReadableBaseIds`；单文档多批次 Embedding 串行；长会话无离屏裁剪；Vite 未配置 vendor 拆包 | [KnowledgeSearchService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeSearchService.java#L131-L195)、[RemoteEmbeddingClient.java](../backend/src/main/java/com/athena/knowledge/client/RemoteEmbeddingClient.java#L117-L123)、[ChatMessageList.tsx](../frontend/src/features/chat/ChatMessageList.tsx#L514-L570)、[vite.config.ts](../frontend/vite.config.ts#L5-L25) | 检索链路多一次冗余权限查询；大文档入库慢；超长会话 DOM 内存持续累积；发版后第三方依赖缓存失效 |

---

## 三、分阶段实施方案

### 阶段一（P0）：消除并发上限瓶颈与流式主链路热点

#### P0-1：数据库连接池调优与鉴权 SQL 合并 + Redis 缓存
- **目标**：消除每请求双查数据库与连接池排队阻塞，降低 PostgreSQL 读 QPS。
- **涉及文件**：
  - [application.yml](../backend/src/main/resources/application.yml)
  - [AuthService.java](../backend/src/main/java/com/athena/auth/service/AuthService.java)
  - [AuthSessionMapper.java](../backend/src/main/java/com/athena/auth/mapper/AuthSessionMapper.java)
  - [OrgService.java](../backend/src/main/java/com/athena/org/service/OrgService.java)（用户禁用、删除、角色变更写路径）
  - [ModelProfileService.java](../backend/src/main/java/com/athena/llm/service/ModelProfileService.java)（`requireSuperAdmin` 复用合并查询）
- **核心设计**：
  1. **连接池参数调优**：在 [application.yml](../backend/src/main/resources/application.yml#L11-L12) 将 `ATHENA_DATABASE_POOL_SIZE` 默认值由 `5` 调整为 `20`，显式配置 `connection-timeout: 10000`、`minimum-idle: 5`。
  2. **合并鉴权 SQL**：在 [AuthSessionMapper.java](../backend/src/main/java/com/athena/auth/mapper/AuthSessionMapper.java) 新增 `selectActiveSessionWithUserByTokenHash(tokenHash, now)` 与 `selectActiveSessionWithUserById(sessionId, userId, now)`，通过单次 `INNER JOIN users` 返回会话与活跃用户信息，统一替代 `AuthService.authenticate`、`AuthService.verifyActiveSessionUser` 及 `ModelProfileService.requireSuperAdmin` 的两次串行查询。
  3. **引入鉴权缓存与写失效**：
     - Redis Key：`athena:auth:session:{tokenHash}`，Value 存储序列化的 `AuthContext`、`expiresAt` 与 `userVersion`，TTL 设为 `45s`（不超过剩余会话有效期）。
     - 读路径：`AuthService.authenticate` 先读取 Redis 缓存并比对 `athena:auth:user_ver:{userId}`，命中且未临近滑动续期阈值时直接返回；未命中时执行合并 SQL 查库并回填缓存。
     - 写失效路径：登出（单会话撤销）、改密踢出其他会话、批量撤销用户会话、用户禁用/软删除、角色变更事务提交后，主动 `DEL` 对应 `tokenHash` 缓存或递增 `athena:auth:user_ver:{userId}`。
- **降级兜底**：Redis 异常或未配置时自动跳过缓存读取，直接执行合并后的单次 `JOIN` SQL 查库。

#### P0-2：Run 取消检测事件化
- **目标**：消除在途 Run 每秒一次的 `isRunOrParentCancelled` 数据库轮询。
- **涉及文件**：
  - [RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java)
  - [RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java)
  - [SubagentRunCoordinator.java](../backend/src/main/java/com/athena/run/worker/SubagentRunCoordinator.java)
  - 新增 `RunCancelSignalBus.java`（位于 `backend/src/main/java/com/athena/run/service/`）
- **核心设计**：
  1. **取消写路径通知**：`RunService.cancelRun` 及 `SubagentRunCoordinator.cascadeCancelChildren` / `stopChildrenAfterParentFailure` 将父/子 Run 更新为 `cancelling` 或 `cancelled` 事务提交后，写入 Redis Key `athena:run:cancel:{runId}`（TTL 10 分钟）并向 Pub/Sub 频道 `athena:run:cancel:channel` 发布受影响的 `runId`。
  2. **多实例信号总线**：`RunCancelSignalBus` 使用单条共享 Redis Pub/Sub 连接订阅 `athena:run:cancel:channel`，维护当前实例活跃 `runId -> AtomicBoolean` 及中断回调映射；收到取消消息后立即置位并按需中断执行虚拟线程。
  3. **消费路径改造**：[RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L470-L481) 的 `isRunOrParentCancelled` 优先读取本地内存标志（O(1) 无 IO，同时监听自身与 `parentRunId`），仅在超过长兜底间隔（10 秒）或 Redis 不可用时回查数据库。
- **降级兜底**：Redis 不可用或信号总线断连时，自动退化为按兜底间隔回查 PostgreSQL。

#### P0-3：SSE 流式增量微批合并与 Redis 连接多路复用
- **目标**：将每实例 SSE 阻塞 Redis 连接数从 $O(\text{活跃连接数})$ 降至 $O(1)$，并将流式增量写入 Redis 的 Lua 调用频次降低 5–10 倍。
- **涉及文件**：
  - [RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java)
  - [RunEventPublisher.java](../backend/src/main/java/com/athena/run/service/RunEventPublisher.java)
  - [RunStreamService.java](../backend/src/main/java/com/athena/run/service/RunStreamService.java)
  - [RedisStreamConfig.java](../backend/src/main/java/com/athena/config/RedisStreamConfig.java)
  - 新增 `RunDeltaCoalescer.java` 与 `RunStreamMultiplexer.java`（位于 `backend/src/main/java/com/athena/run/service/`）
- **核心设计**：
  1. **流式增量微批合并（`RunDeltaCoalescer`）**：
     - 在 `RunExecutor` 消费 `onContentDelta` / `onReasoningDelta`（[RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L329-L361)）时，按事件类型（`text_delta` / `reasoning_delta`）缓冲文本。
     - 满足以下任一条件时立即 flush：距离首块入缓冲达到 `35ms`、缓冲区达到 `2048B`、事件类型切换（思考转正文）、LLM 轮次结束或异常退出。
     - 保持 `APPEND_DELTA_SCRIPT` 语义不变，保证 `delta_sequence` 严格递增与容量上限校验。
  2. **SSE 连接多路复用（`RunStreamMultiplexer`）**：
     - 写端通知：`RunEventPublisher` 在 `APPEND_DELTA_SCRIPT` 与 `APPEND_RUN_EVENT_SCRIPT` 的 `XADD` 成功后，在同一 Lua 脚本内向 Pub/Sub 频道 `athena:run:stream:notify` 发布 `runId`（不增加额外 RTT）。
     - 读端复用：每个应用实例使用一条共享 Pub/Sub 连接订阅 `athena:run:stream:notify`，在内存维护 `ConcurrentHashMap<String, CopyOnWriteArrayList<SseSubscription>>`。
     - 唤醒拉取：收到 `runId` 通知后，唤醒对应的 `SseSubscription` 通过共享 `StringRedisTemplate` 执行非阻塞 `XREAD COUNT 100` 拉取自 `lastRedisId` 之后的增量并推送至 `SseEmitter`；保留 2 秒兜底轻量拉取与 10 秒心跳/对账。
     - 移除每条 SSE 连接独占 `blockingConnectionProvider.getConnection()` 的阻塞占用。
- **降级兜底**：Redis 不可用时沿用现有定期轮询数据库 `run_events` 与快照恢复逻辑。

#### P0-4：前端流式渲染隔离与 Markdown 分块记忆化
- **目标**：消除流式输出期间 60fps 整页重渲染与长回答 $O(N^2)$ Markdown 解析卡顿。
- **涉及文件**：
  - [SessionChatPage.tsx](../frontend/src/features/chat/SessionChatPage.tsx)
  - [ExecutionProgressAccordion.tsx](../frontend/src/features/chat/ExecutionProgressAccordion.tsx)
  - [ChatMessageRow.tsx](../frontend/src/features/chat/ChatMessageRow.tsx)
  - [MarkdownContent.tsx](../frontend/src/shared/ui/MarkdownContent.tsx)
- **核心设计**：
  1. **修复 `progressSlot` 依赖穿透**：在 [SessionChatPage.tsx](../frontend/src/features/chat/SessionChatPage.tsx#L253-L293) 提取布尔值 `const hasAnswerText = Boolean(transientText)`，将 `progressSlot` 的 `useMemo` 依赖由 `transientText` 改为 `hasAnswerText`；使用 `React.memo` 包装 `ExecutionProgressAccordion`。
  2. **流式状态订阅下沉**：将 `transientText`、`liveReasoning` 与流式消息行从 `SessionWorkbench` 顶层解耦至独立流式子组件，避免每帧触发侧边栏、输入框与历史消息列表重渲染。
  3. **流式 Markdown 分块记忆化**：在 [MarkdownContent.tsx](../frontend/src/shared/ui/MarkdownContent.tsx) 新增流式分块模式（`streaming?: boolean`，由 `TransientMessageRow` 开启），按双换行符切分块并跟踪围栏代码块（```` ``` ````）闭合状态；已闭合前置块通过 `memo` 冻结不再重解析，仅末尾活跃块随新 token 执行 `ReactMarkdown` 解析。
- **降级兜底**：流式分块仅在 `streaming=true` 期间启用，流式结束落库后按常规完整文本渲染。

---

### 阶段二（P1）：降低首字延迟、治理数据库索引与 N+1、优化 Nginx

#### P1-1：任务队列 Redis 事件唤醒与 Worker 级批量心跳续约
- **目标**：将 Run 与知识库任务的排队延迟从平均 500ms 降至 10ms 内，并减少 Worker 定时轮询与心跳写库次数。
- **涉及文件**：
  - [RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java)
  - [RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java)
  - [RunMapper.java](../backend/src/main/java/com/athena/run/mapper/RunMapper.java)
  - [SubagentRunCoordinator.java](../backend/src/main/java/com/athena/run/worker/SubagentRunCoordinator.java)
  - [KnowledgeWorkerScheduler.java](../backend/src/main/java/com/athena/knowledge/worker/KnowledgeWorkerScheduler.java)
  - [KnowledgeService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeService.java)
  - [KnowledgeDocumentService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeDocumentService.java)
- **核心设计**：
  1. **入队即时唤醒**：Run（创建、重试、审批恢复、输入恢复、子智能体唤醒父 Run）与知识库任务入队事务提交后，向 Redis Pub/Sub 频道 `athena:queue:run:wake` / `athena:queue:knowledge:wake` 发送唤醒信号；Worker 订阅该频道并在并发信号量有余量时立即触发一次去重合并的 `pollAndDispatch`，定时兜底轮询周期放宽至 `5s`。
  2. **Worker 级批量心跳续约**：将 [RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java#L297-L386) 中每个活跃 Run 启动独立 `athena-run-hb-` 虚拟线程定时续约的模式，改为 Worker 维护活跃租约注册表，由单个调度任务每 5 秒执行一次批量 SQL（严格保留 `execution_deadline_at` 校验）：
     ```sql
     UPDATE runs r SET lease_expires_at = #{leaseExpiresAt}, updated_at = #{now}
     FROM (VALUES ...) AS v(id, epoch)
     WHERE r.id = v.id
       AND r.worker_id = #{workerId}
       AND r.execution_epoch = v.epoch
       AND r.status IN ('running', 'cancelling')
       AND (r.execution_deadline_at IS NULL OR r.execution_deadline_at > #{now})
     RETURNING r.id
     ```
     对未出现在返回集中的 `runId` 精确中断对应执行虚拟线程，并与现有 `drainMonitor` 优雅停机排空协同。
- **降级兜底**：Redis 不可用时，Worker 仍按 5 秒周期定时执行 `pollAndDispatch` 抢占队列。

#### P1-2：冷启动上下文装配并行化与元数据安全短缓存
- **目标**：在已有 `RunContextSnapshotStore` 加速恢复态的基础上，进一步缩短首次冷启动（或快照未命中）从 Run 抢占至首次发出 LLM 请求的预处理耗时。
- **涉及文件**：
  - [RunContextAssembler.java](../backend/src/main/java/com/athena/run/worker/RunContextAssembler.java)
  - [ModelProfileService.java](../backend/src/main/java/com/athena/llm/service/ModelProfileService.java)
- **核心设计**：
  1. **消除重复查询**：在 `buildInitialMessages` 入口解析一次 `ProjectEntity` 并向下透传至 `buildSystemPrompt`（L326）、`buildContextMessagesWithCompression`（L552）与 `buildReferenceContextMessageText`（L357），消除单次冷启动 3 次重复查库。
  2. **冷启动并行加载独立数据源**：在 `RunContextSnapshotStore` 未命中时，利用虚拟线程 `CompletableFuture` 并行拉取主系统提示词、用户信息与部门成员关系、项目详情、技能目录、个人工作偏好、历史消息与摘要、长期记忆召回，汇总后线性组装提示词序列。
  3. **只读版本元数据安全缓存**：
     - `SystemPromptVersion`（按不可变 `versionId` 查询）接入 Redis 短缓存（TTL 60s）。
     - `LlmModelProfileVersionEntity` **仅缓存密文实体与元数据（严禁将明文 `apiKey` 或 `RuntimeModelProfile` 写入 Redis）**（TTL 60s，更新/停用/删除时主动失效），命中后在应用进程内通过 `SecretCipher.open` 解封。
- **降级兜底**：缓存未命中或 Redis 不可用时直接回源数据库。

#### P1-3：Flyway `V2__performance_indexes.sql` 与全链路 N+1 / 内存分页治理
- **目标**：消除后台清理与超时回收的全表扫描、队列索引膨胀及高频接口 N+1 查询。
- **涉及文件**：
  - 新增 `backend/src/main/resources/db/migration/V2__performance_indexes.sql`
  - [RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java)
  - [SubagentProjectionService.java](../backend/src/main/java/com/athena/run/service/SubagentProjectionService.java)
  - [SkillService.java](../backend/src/main/java/com/athena/skill/service/SkillService.java)
  - [RunInputRequestMapper.java](../backend/src/main/java/com/athena/run/mapper/RunInputRequestMapper.java)
  - [RunToolCallMapper.java](../backend/src/main/java/com/athena/run/mapper/RunToolCallMapper.java)
  - [KnowledgeService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeService.java)
  - [KnowledgeDocumentService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeDocumentService.java)
- **核心设计**：
  1. **Flyway 迁移 `V2__performance_indexes.sql`**：
     - 新增清理索引：`ix_run_events_session_id`、`ix_run_tool_calls_session_id`、`ix_run_input_requests_session_id`、`ix_skill_executions_session_id`、`ix_auth_sessions_revoked_at`（`WHERE revoked_at IS NOT NULL`）。
     - 重建与补充队列/回收部分索引：
       - 重建 `ix_runs_origin_status_queued` 为部分索引 `WHERE status = 'queued'`；
       - 重建 `ix_runs_lease` 为部分索引 `WHERE status IN ('running', 'cancelling')`；
       - 新增 `ix_runs_running_deadline ON runs (execution_deadline_at) WHERE status = 'running' AND origin = 'user' AND execution_deadline_at IS NOT NULL`（覆盖 `failDeadlineExceededRuns`）；
       - 新增 `ix_runs_waiting_subagents ON runs (updated_at ASC) WHERE status = 'waiting_for_subagents' AND origin = 'user'`（覆盖 `listReadyWaitingParentRunIds`）；
       - 重建 `ix_knowledge_jobs_ready` 为 `WHERE status IN ('queued', 'retry')`、`ix_knowledge_jobs_lease` 为 `WHERE status = 'processing'`。
     - 如目标 PostgreSQL 支持 `pg_trgm`，为 `sessions(title)` 补充 GIN trigram 索引以覆盖 `ILIKE '%...%'`。
  2. **治理 `RunService` 与 `SubagentProjectionService` 多层 N+1**：
     - `RunService.buildSkillSnapshot`（[RunService.java](../backend/src/main/java/com/athena/run/service/RunService.java#L866-L901)）：将循环逐条调用 `skillService.getVersionEntity` 改为按 `currentVersionId` 集合一次性 `IN` 批量查询，缩短 `sessions` 行锁持有时间。
     - `RunService.listRuns` + `SubagentProjectionService`：按分页内 `runIds` 批量查询待处理输入请求（跳过终态 Run）、子 Run 列表、子 Run 待审批/待输入及关联消息文本，在内存中按 `runId` 分组组装，将 $O(1 + 3N + M)$ 次查询收敛为固定 $\le 5$ 次批量查询（同时优化 `RunStreamService.buildSnapshotPayload`）。
  3. **治理知识库全表扫描与大字段加载**：
     - `KnowledgeService.listBases` 将可见性权限过滤与 `LIMIT/OFFSET` 下推至 SQL 查询。
     - `KnowledgeDocumentService.loadLatestVersions` 改为 `SELECT DISTINCT ON (document_id)` 并排除 `source_text` 大文本列。

#### P1-4：Nginx 上游连接池与 SSE 代理配置优化
- **目标**：消除 Nginx 与后端间的高频 TCP 短连接开销并防止 SSE 误压缩。
- **涉及文件**：
  - [nginx.conf.template](../frontend/docker/nginx.conf.template)
- **核心设计**：
  - 在 `server` 块外定义 `upstream athena_backend { server ${ATHENA_BACKEND_UPSTREAM}; keepalive 64; keepalive_requests 1000; keepalive_timeout 60s; }`。
  - 将各 `proxy_pass` 指向 `http://athena_backend`。
  - 在 `location /api/` 补齐 `proxy_set_header Connection "";`。
  - 在 `location ~* ^/api/.*/stream/?$` 显式增加 `gzip off;`。

---

### 阶段三（P2）：知识库链路吞吐与前端静态/长列表优化

#### P2-1：知识库权限范围缓存与入库并发优化
- **涉及文件**：
  - [KnowledgeSearchService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeSearchService.java)
  - [KnowledgeService.java](../backend/src/main/java/com/athena/knowledge/service/KnowledgeService.java)
  - [RemoteEmbeddingClient.java](../backend/src/main/java/com/athena/knowledge/client/RemoteEmbeddingClient.java)
  - [application.yml](../backend/src/main/resources/application.yml)
- **核心设计**：
  - 为 `filterReadableBaseIds` 接入短 TTL Redis 缓存（TTL 30s），在知识库可见性/删除变更、项目绑定变更、成员部门变更时通过版本号或 Key 删除主动失效，消除单次检索 Qdrant 前后两次重复权限查库的开销。
  - 在确认外部 Embedding 服务支持并发的前提下，将 [RemoteEmbeddingClient.java](../backend/src/main/java/com/athena/knowledge/client/RemoteEmbeddingClient.java#L117-L123) 中单文档多批次串行 Embedding 请求改为受限并发（2–4 路），并按需调高 `knowledge.worker-concurrency`。

#### P2-2：前端长会话渲染与构建分包优化
- **涉及文件**：
  - [ChatMessageList.tsx](../frontend/src/features/chat/ChatMessageList.tsx)
  - [vite.config.ts](../frontend/vite.config.ts)
- **核心设计**：
  - 为历史消息容器增加 CSS `content-visibility: auto; contain-intrinsic-size: auto 120px;`，降低长会话离屏消息的布局与重绘成本。
  - 在 [vite.config.ts](../frontend/vite.config.ts) 配置 `build.rollupOptions.output.manualChunks`，将 `react-vendor`（`react`、`react-dom`、`react-router-dom`）、`query-vendor`（`@tanstack/react-query`）、`radix-vendor`（`@radix-ui/*`）、`markdown-vendor`（`react-markdown`、`remark-gfm`）独立拆包。

---

## 四、实施节奏与验收标准

| 阶段 | 包含任务 | 验收方式与测试策略（采用集成测试与端到端测试，不使用 Mock） |
| --- | --- | --- |
| 阶段一（P0） | P0-1 连接池与鉴权缓存、P0-2 取消事件化、P0-3 SSE 多路复用与微批合并、P0-4 前端流式渲染与分块 Markdown | 1. 后端集成测试全量通过（`mvn -f backend/pom.xml test`）：覆盖登录缓存命中与写失效、跨实例取消实时性、50+ 并发 SSE 订阅与断线续传一致性、Redis 不可用降级。<br>2. 前端检查全量通过（`npm run lint && npm run typecheck && npm test && npm run build`）及 Playwright E2E 验证：覆盖流式分块 Markdown 一致性与长流式输出无卡顿。 |
| 阶段二（P1） | P1-1 队列唤醒与批量心跳、P1-2 冷启动并行装配与密文短缓存、P1-3 `V2` 索引迁移与 N+1 治理、P1-4 Nginx Keepalive | 1. 使用真实 PostgreSQL 执行 `EXPLAIN (ANALYZE, BUFFERS)` 核验清理 SQL、队列抢占 SQL、超时回收 SQL、知识库分页 SQL 全部命中目标索引。<br>2. 后端全量集成测试通过，验证队列唤醒延迟、批量心跳与优雅停机排空协同、冷启动 `RunContextAssembler` 输出一致性。<br>3. `nginx -t` 校验模板渲染配置语法通过，端到端联调确认常规 API 复用长连接且 SSE 无缓冲无压缩。 |
| 阶段三（P2） | P2-1 知识库权限缓存与并发 Embedding、P2-2 前端离屏裁剪与 Vendor 拆包 | 1. 知识库真实服务集成测试通过（权限变更失效与并发入库一致性）。<br>2. 前端构建产物分包结构与长会话滚动性能核验通过。 |
