# Athena 性能审查问题清单

- **审查日期**：2026-12-17
- **审查范围**：`backend/`（Java / Spring Boot）、`frontend/`（React / Vite）、`infra/`（OCR / Sandbox）及当前工作区未提交改动
- **审查依据**：通用性能检查项（复杂度与热点路径、资源释放、内存控制）及领域扩展检查项（后端与数据层、前端与客户端、AI/LLM 与 Agent）
- **问题统计**：共 **22** 项（**P0**：9 项，**P1**：12 项，**P2**：1 项）；2026-12-18 复审补充 1 项（**P0**）

## 1. 问题总览（按优先级排序）

| 序号 | 级别 | 维度 | 代码位置 | 问题摘要 | 状态 |
| :---: | :---: | :--- | :--- | :--- | :---: |
| 1 | **P0** | 连接池与批量操作 | `backend/src/main/resources/application.yml:11` | HikariCP 默认连接池仅 `5`，高并发下易连接池饥饿 | 已完成 |
| 2 | **P0** | 连接池与批量操作 | `backend/src/main/java/com/athena/knowledge/worker/KnowledgeJobExecutor.java:289-304` | 持有 4 表行锁的事务内逐条写入分块与向量（2N 次往返） | 已完成 |
| 3 | **P0** | 数据库查询效率 | `backend/src/main/java/com/athena/access/service/AccessPolicyService.java:642-658` | 部门子树鉴权忽略已有前缀索引，全表扫描所有活跃部门 | 已完成 |
| 4 | **P0** | 内存控制 | `backend/src/main/java/com/athena/memory/service/MemoryIndexService.java:51, 100, 112` | `memoryEpochs` 无界 Map 只增不删，存在内存泄漏风险 | 已完成 |
| 5 | **P0** | 内存控制 | `infra/ocr/src/athena_ocr/auth.py:33-46` | OCR 限流器 `_buckets` 未清理过期空桶，存在无界增长风险 | 已完成 |
| 6 | **P0** | 资源释放与复用 | `backend/src/main/java/com/athena/mcp/client/McpTransportClient.java:258-278, 326-346` | MCP 每次工具调用重建客户端/冷启子进程并重复握手 | 待修复 |
| 7 | **P0** | 资源释放与上限 | `backend/src/main/java/com/athena/run/service/RunStreamService.java:173, 336-352`<br>`backend/src/main/java/com/athena/config/RedisStreamConfig.java:53-55` | SSE 长连接无超时且独占非共享物理 Redis 连接，缺乏连接上限 | 待修复 |
| 8 | **P0** | 数据库查询效率 | `backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:756-771` | 技能版本加载降级分支存在循环内 N+1 查询 | 已完成 |
| 9 | **P0** | 连接池与批量操作 | `backend/src/main/java/com/athena/mcp/service/McpService.java:568-607`<br>`backend/src/main/java/com/athena/access/service/AccessPolicyService.java:277`<br>`backend/src/main/java/com/athena/org/service/OrgService.java:664-850` | 多处批量同步/授权场景采用循环逐条写库 | 已完成 |
| 10 | **P1** | 前端渲染性能 | `frontend/src/features/chat/SessionChatPage.tsx:207-237` | `progressSlot` 依赖原始 `transientText`，流式每帧触发进度手风琴重渲染 | 已完成 |
| 11 | **P1** | 前端渲染性能 | `frontend/src/features/chat/SessionChatPage.tsx:293-305` | `topAlertSlot` 误依赖未使用的 `streamEvents`，每次流事件冗余重建 | 已完成 |
| 12 | **P1** | AI/LLM 并发控制 | `backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java` | 缺乏按模型/Provider 维度的全局并发配额与速率限制 | 已完成 |
| 13 | **P1** | AI/LLM 延迟控制 | `backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java:53-60, 297-315` | Watchdog 共享线程池仅 2 线程且执行可能查库的阻塞取消检查 | 已完成 |
| 14 | **P1** | AI/LLM Token 成本 | `backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java:359-424`<br>`backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:318-327` | 未透传 Prompt Caching 参数与统计；动态用户信息打断跨用户静态前缀 | 已完成 |
| 15 | **P1** | 异步化与背压 | `backend/src/main/java/com/athena/memory/service/MemoryIndexService.java:71-73` | 记忆索引读写线程池使用无界队列，下游阻塞时实体快照无界堆积 | 已完成 |
| 16 | **P1** | 缓存策略 | `backend/src/main/java/com/athena/access/service/AccessPolicyService.java:79-111` | 高频权限快照 `getUserSnapshot` 无缓存与失效机制 | 已完成 |
| 17 | **P1** | 数据库查询效率 | `backend/src/main/java/com/athena/org/service/OrgService.java:420-455` | 部门人数统计全量拉表聚合；单用户部门查询全量加载全公司活跃部门 | 待修复 |
| 18 | **P1** | 复杂度与热点路径 | `backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:354, 678-693` | 上下文压缩循环内每轮重复查库加载项目指令与用户偏好 | 待修复 |
| 19 | **P1** | 复杂度与热点路径 | `backend/src/main/java/com/athena/common/PromptBoundarySanitizer.java:122-136` | 上下文清洗热点方法每次调用动态执行 `Pattern.compile` | 待修复 |
| 20 | **P1** | 异步化与并发 | `backend/src/main/java/com/athena/org/service/OrgService.java:337-343` | 飞书组织同步串行遍历拉取各部门员工 | 待修复 |
| 21 | **P1** | 前端渲染性能 | `frontend/src/features/chat/ChatMessageList.tsx` 等长列表组件 | 长会话历史与管理后台大列表缺少虚拟滚动 | 待修复 |
| 22 | **P2** | 前端包体积优化 | `frontend/vite.config.ts` | Vite 构建未配置 `manualChunks` 拆分重依赖 | 待修复 |

## 2. 详细问题与整改清单

### P0（高危：连接耗尽、内存泄漏、全表扫描与长事务锁表）

- [x] **1. [连接池] HikariCP 默认连接池容量过小**
  - **位置**：`backend/src/main/resources/application.yml:11`
  - **现象**：`spring.datasource.hikari.maximum-pool-size` 默认值仅 `5`，而应用已开启虚拟线程（`spring.threads.virtual.enabled: true`），叠加 `run.worker-concurrency: 4` × `tool-concurrency: 4`、`knowledge.worker-concurrency: 2`、`eval.max-concurrency: 4` 以及每秒取消/队列轮询，并发稍高即会耗尽连接池并触发排队超时。
  - **整改建议**：将默认值调整至 `20–30`（按 PostgreSQL `max_connections` 与实例数评估），并显式配置 `connection-timeout` 与 `leak-detection-threshold`。

- [x] **2. [批量操作] 知识库入库在持锁长事务内逐条写入分块与向量**
  - **位置**：`backend/src/main/java/com/athena/knowledge/worker/KnowledgeJobExecutor.java:289-304`
  - **现象**：`persistChunksAndStageVectors` 在已锁定知识库、文档、任务、版本 4 表行锁的事务中，循环逐条执行 `chunkMapper.insertChunk` 和 `stages.save`（2N 次 DB 往返）并在循环内序列化向量 JSON。大文档（数百至数千分块）会显著拉长持锁时间并阻塞同知识库并发操作。
  - **整改建议**：将向量 JSON 序列化移出事务，事务内改用多值 `INSERT` 或 JDBC Batch 分批提交（每批 100–200 条）。

- [x] **3. [查询效率] 部门子树鉴权忽略已有前缀索引、触发全表扫描**
  - **位置**：`backend/src/main/java/com/athena/access/service/AccessPolicyService.java:642-658`
  - **现象**：`V1__initial_schema.sql:20` 已为 `departments.path` 建立 `ix_departments_path_pattern (path varchar_pattern_ops)` 索引，但 `expandSubtreeManagedDepartments` 仍全表拉取所有 `ACTIVE` 部门到内存中执行 `path.startsWith` 过滤。
  - **整改建议**：改为 SQL `OR` 条件下的 `likeRight(DepartmentEntity::getPath, prefix)` 查询，直接命中 `varchar_pattern_ops` 索引。

- [x] **4. [内存控制] `memoryEpochs` 内存 Map 只增不删存在泄漏风险**
  - **位置**：`backend/src/main/java/com/athena/memory/service/MemoryIndexService.java:51, 100, 112`
  - **现象**：`memoryEpochs`（`ConcurrentHashMap<String, AtomicLong>`）在每次索引或删除记忆时 `computeIfAbsent` 写入，但从未在任务完成或删除后移除条目，长期运行存在持续内存泄漏风险。
  - **整改建议**：在写线程确认消费完对应 epoch 后执行条件删除 `memoryEpochs.remove(id, counter)`，或改用有界 LRU/Caffeine 缓存。

- [x] **5. [内存控制] OCR 限流器 `_buckets` 未清理过期空桶**
  - **位置**：`infra/ocr/src/athena_ocr/auth.py:33-46`
  - **现象**：`SlidingWindowRateLimiter._buckets` 在滑动窗口过期后仅从 `deque` 中弹出元素，未从 `dict` 删除空键，多来源 IP 场景下字典会无界增长。
  - **整改建议**：窗口清空后删除对应空桶键，或在桶数超过阈值时触发惰性清理。

- [ ] **6. [资源释放与复用] MCP 每次工具调用重建客户端与冷启子进程**
  - **位置**：`backend/src/main/java/com/athena/mcp/client/McpTransportClient.java:258-278, 326-346`
  - **现象**：每次 `callTool` 都通过 `withInitializedClient` 现建 `McpAsyncClient`、执行 `initialize()` 握手并在 `finally` 关闭。Stdio 模式下每次调用都会冷启子进程；Streamable HTTP 模式下每次都会新建 `java.net.http.HttpClient`（含内部 Selector 线程）并重新 TCP/TLS 握手。
  - **整改建议**：按 `serverId + configHash` 维护带空闲超时回收与健康检查的客户端会话池。

- [ ] **7. [资源释放与上限] SSE 长连接无超时且独占非共享物理 Redis 连接**
  - **位置**：`backend/src/main/java/com/athena/run/service/RunStreamService.java:173, 336-352`、`backend/src/main/java/com/athena/config/RedisStreamConfig.java:53-55`
  - **现象**：`SseEmitter(0L)` 无超时限制，且每个活跃 SSE 订阅在虚拟线程中独占一条 `shareNativeConnection=false` 的物理 Redis 连接执行 `XREAD BLOCK`，缺乏并发上限与背压，高并发订阅时可能耗尽 Redis `maxclients`。
  - **整改建议**：设置全局 SSE 并发上限与最大存活时间，或改为按 `runId` 聚合的本地多路复用 Fan-out 订阅器。

- [x] **8. [查询效率] 技能版本加载存在 N+1 查询**
  - **位置**：`backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:756-771`
  - **现象**：当 `run.getSkillSnapshot()` 为空时，`collectSkillSnapshotItems` 循环调用 `skillService.getVersionEntity(s.getCurrentVersionId())` 逐条查库。
  - **整改建议**：先收集全部 `versionIds`，改为单次 `IN` 查询批量加载。

- [x] **9. [批量操作] 多处批量同步/授权采用循环逐条写库**
  - **位置**：`backend/src/main/java/com/athena/mcp/service/McpService.java:568-607`、`backend/src/main/java/com/athena/access/service/AccessPolicyService.java:277`、`backend/src/main/java/com/athena/org/service/OrgService.java:664-850`
  - **现象**：MCP 工具同步、资源授权替换、飞书部门/员工全量同步均在事务循环内逐条执行 `insert`、`updateById` 或 `deleteById`。
  - **整改建议**：统一改造为批处理写入/批量删除接口。

### P1（中高影响：延迟劣化、Token 成本、吞吐瓶颈与前端无效重渲染）

- [x] **10. [前端渲染] 流式 Token 帧导致进度手风琴高频无效重渲染**
  - **位置**：`frontend/src/features/chat/SessionChatPage.tsx:207-237`
  - **现象**：`progressSlot` 的 `useMemo` 依赖了原始字符串 `transientText`，而子组件仅消费布尔值 `hasAnswerText={Boolean(transientText)}`。流式输出期间每个 `text_delta` 动画帧都会生成新的 `progressSlot`，触发 40KB 的 `ExecutionProgressAccordion` 整棵子树无效重渲染。
  - **整改建议**：提前提取 `const hasAnswerText = Boolean(transientText)`，并将 `useMemo` 依赖由 `transientText` 改为 `hasAnswerText`。

- [x] **11. [前端渲染] `topAlertSlot` 误依赖未使用的 `streamEvents`**
  - **位置**：`frontend/src/features/chat/SessionChatPage.tsx:293-305`
  - **现象**：`topAlertSlot` 的 `useMemo` 依赖数组中包含了内部未引用的 `streamEvents`，每次流事件到达均触发冗余重算。
  - **整改建议**：从依赖数组中移除 `streamEvents`。

- [x] **12. [AI/LLM 并发] 缺乏全局 LLM 并发配额与速率限制**
  - **位置**：`backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java`
  - **现象**：主 Agent 推理、子智能体、上下文压缩（`ContextEpisodeEngine`）、自动标题（`AutoTitleService`）与批量评测（`eval.max-concurrency: 4`）共用无配额限制的 LLM 客户端，高峰期易触发上游 429 限流并劣化首字延迟（TTFT）。
  - **整改建议**：按模型/Provider 维度引入全局并发信号量与 RPM/TPM 速率限制，并对非实时任务设置独立低优先级配额。

- [x] **13. [AI/LLM 延迟] LLM Watchdog 共享线程池仅 2 线程且执行阻塞检查**
  - **位置**：`backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java:53-60, 297-315`
  - **现象**：全局 `WATCHDOG_EXECUTOR` 仅有 2 个线程，却承担所有流式请求的取消轮询（`cancellationCheck` 可能触发 DB 查询）与总超时检测。DB 响应变慢或连接池紧张时，2 线程阻塞会连带影响所有其他流式请求的超时与取消控制。
  - **整改建议**：将取消检测改为 Redis/内存事件通知，或将阻塞 DB 查询与 Watchdog 调度解耦。

- [x] **14. [AI/LLM 成本] Prompt Caching 未透传且动态信息打断静态前缀**
  - **位置**：`backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java:359-424`、`backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:318-327`
  - **现象**：请求体未透传 `prompt_cache_key`（OpenAI）或 `cache_control`（Anthropic 兼容端点），`UsageInfo` 未解析 `prompt_tokens_details.cached_tokens`；同时 `buildSystemPrompt` 将动态的登录用户信息和技能目录拼接在静态常量规则之前，打断跨用户静态前缀缓存复用。
  - **整改建议**：将所有全局静态规则前置，动态用户/技能信息后置或迁入 `reference_context`；客户端透传缓存参数并采集缓存命中指标。

- [x] **15. [异步化与背压] 记忆索引读写线程池使用无界队列**
  - **位置**：`backend/src/main/java/com/athena/memory/service/MemoryIndexService.java:71-73`
  - **现象**：`searchExecutor`（`newFixedThreadPool(2)`）和 `writeExecutor`（`newSingleThreadExecutor()`）底层均使用容量为 `Integer.MAX_VALUE` 的 `LinkedBlockingQueue`，下游 Embedding/Qdrant 变慢时 `UserMemoryEntity` 快照会无界堆积。
  - **整改建议**：替换为有界 `ThreadPoolExecutor`，并配置明确的拒绝策略与后台对账兜底。

- [x] **16. [缓存策略] 高频权限快照 `getUserSnapshot` 无缓存**
  - **位置**：`backend/src/main/java/com/athena/access/service/AccessPolicyService.java:79-111`
  - **现象**：每次资源读写与列表过滤鉴权均实时执行 3–5 次数据库查询。
  - **整改建议**：在 Redis 或本地 Caffeine 中为 `UserAccessSnapshot` 增加短 TTL 缓存（如 30–60 秒 + 随机抖动防雪崩），并在组织/角色/授权变更时主动失效。

- [ ] **17. [查询效率] 组织部门人数统计与单用户部门关系查询全量拉表**
  - **位置**：`backend/src/main/java/com/athena/org/service/OrgService.java:420-455`
  - **现象**：`loadDepartmentActiveUserCounts` 全量拉取 `users` 与 `user_departments` 在内存聚合；`loadOrgRelations`（每次 `/me` 及 Run 构建提示词调用）即使查单用户也会全表加载全公司所有活跃部门。
  - **整改建议**：人数统计下推为 `GROUP BY` 聚合 SQL；`loadOrgRelations` 改为先查询目标用户的 `department_id` 集合再按 `IN (...)` 批量查询部门。

- [ ] **18. [热点路径] 上下文压缩循环内重复查库加载项目指令与偏好**
  - **位置**：`backend/src/main/java/com/athena/run/worker/RunContextAssembler.java:354, 678-693`
  - **现象**：`compressToTargetLevel` 的 `while` 压缩循环每轮调用 `renderRef` 都会重复查询 `projects` 表和用户偏好表。
  - **整改建议**：在循环外预加载项目指令与用户偏好并作为参数传入。

- [ ] **19. [热点路径] 边界清洗方法每次调用动态编译正则**
  - **位置**：`backend/src/main/java/com/athena/common/PromptBoundarySanitizer.java:122-136`
  - **现象**：`escapeBoundaryTags` 每次调用都动态拼接全部标签并执行 `Pattern.compile(...)`。
  - **整改建议**：将 `RESERVED_BOUNDARY_TAGS` 预编译为 `static final Pattern`，对自定义标签增加有界缓存。

- [ ] **20. [异步并发] 飞书组织同步串行拉取各部门员工**
  - **位置**：`backend/src/main/java/com/athena/org/service/OrgService.java:337-343`
  - **现象**：遍历全部部门串行调用 `feishuClient.listDepartmentUsers(departmentId)`，部门数量多时总同步耗时线性上升。
  - **整改建议**：在受控并发度（如 `Semaphore(4~8)`）下使用虚拟线程并行拉取。

- [ ] **21. [前端渲染] 长会话与管理后台大列表缺少虚拟滚动**
  - **位置**：`frontend/src/features/chat/ChatMessageList.tsx`、`frontend/src/app/shell/SidebarSessionList.tsx`、`frontend/src/features/admin/AdminToolsPage.tsx`、`frontend/src/features/evals/AdminEvalsPage.tsx`
  - **现象**：全仓已做分页加载，但未引入虚拟滚动，长对话多次加载或大列表下 DOM 节点持续累积。
  - **整改建议**：为长对话消息流与大数据量管理列表引入 `@tanstack/react-virtual`。

### P2（构建与体验优化）

- [ ] **22. [前端包体积] Vite 构建未配置重依赖分包**
  - **位置**：`frontend/vite.config.ts`
  - **现象**：已做路由级代码分割，但未配置 `build.rollupOptions.output.manualChunks`，重型第三方库随业务包一起更新导致缓存命中率下降。
  - **整改建议**：将 `react-markdown` / `remark-gfm`、`@radix-ui/*`、`lucide-react` 拆分至独立 vendor chunk。

## 3. 已核查且符合规范的项目（无需整改）

- **当前未提交改动（`V7__add_mcp_tool_main_agent_binding.sql`）**：已为 `mcp_tools(server_id, bound_to_main_agent)` 建立联合索引 `ix_mcp_tools_server_bound_main_agent`，新增主智能体工具查询可正常命中索引。
- **工具轮次并行执行**：`ToolRoundCoordinator.java:511-548` 已通过虚拟线程 + `Semaphore(toolConcurrency)` 实现无依赖多工具并行执行。
- **前端路由懒加载与流式隔离**：`AppRoutes.tsx` 已对所有非首屏路由使用 `React.lazy`；核心聊天组件已包裹 `React.memo`，流式文本更新已通过 `requestAnimationFrame` 合批。
- **前端静态资源**：`frontend/public` 仅有 4.2KB `favicon.ico`，无未压缩大图上线风险。

## 4. 复审补充（2026-12-18）

- [x] **23. [异步化与背压] 记忆检索线程池仅 2 线程且超时未取消在途 Embedding 任务**
  - **位置**：`backend/src/main/java/com/athena/memory/service/MemoryIndexService.java`、`backend/src/main/java/com/athena/knowledge/client/RemoteEmbeddingClient.java`
  - **现象**：`searchExecutor` 固定 2 线程并承担同步阻塞的 HTTP Embedding 请求；`embedQueryWithDeadline` 超时后未取消在途任务，慢下游会使全部工作线程持续被占用并引发后续检索超时降级。
  - **结果**：检索执行器改为受信号量限流的虚拟线程执行器（默认 16 个并发许可，另设 64 个排队许可保留有界准入），超时调用 `Future.cancel(true)` 中断在途任务；检索剩余预算透传到 `RemoteEmbeddingClient` 的 OkHttp `callTimeout`，使阻塞 HTTP 请求在预算耗尽时被取消。
