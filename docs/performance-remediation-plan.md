# Athena 性能问题修复方案

- **基线提交**：`5ff0d23b`（`feat/enterprise-recruitment-mcp`）
- **编制日期**：2026-12-18
- **适用范围**：`backend/`、`frontend/`、`infra/`、`mcp_servers/`

---

## 一、审查基线与统计

基于提交 `5ff0d23b` 的全量性能复审，当前待处理问题共 **37** 项，按影响级别分布如下：

| 级别 | 数量 | 主要分布模块 |
| :---: | :---: | :--- |
| **P0** | 1 | `infra/ocr/`（PDF 渲染取消态跨线程 Use-After-Free） |
| **P1** | 17 | 后端与数据层 4 项、AI/LLM 与 MCP 会话池 4 项、前端与客户端 3 项、OCR 与 MCP Server 6 项 |
| **P2** | 19 | 后端与数据层 7 项、AI/LLM 与 MCP 会话池 4 项、前端与客户端 4 项、OCR 与 MCP Server 4 项 |

### 已验证彻底修复项摘要

1. **后端与数据层**：
   - 认证与会话复核热路径（`AuthService.authenticate`、`AuthService.verifyActiveSessionUser`、`SuperAdminSessionVerifier.verifySessionAndRole`、`OrgService.requireActiveSuperAdmin`）合并为单次 `JOIN` 查询。
   - 知识库文档与技能包上传移出数据库事务并配合回滚清理与幂等复查；技能版本分页下推至数据库 `LIMIT/OFFSET`。
   - 评测成本报表（`EvalReportService.getCostReport`）改为 SQL 聚合；规则评分器（`RuleGraderEvaluator.REGEX_CACHE`）启用有界正则缓存。
   - MCP 工具同步（`McpService.alignServerToolsInTx`）与批量治理（`ToolGovernanceService`）改为分批 `UPDATE`。
2. **AI/LLM 与 Memory**：
   - `OpenAiStreamingClient` 移除逐 chunk 同步取消查库；`LocalLlmRateLimiterBackend` 将取消检查移出公平锁。
   - `KnowledgeHttpSupport` 与 `MemoryIndexService` 实现中断穿透 `call.cancel()` 与三态准入信号量配对释放。
   - `SessionHistoryRecallService` 改为页内批量加载 `ExecutionMessageEntity` 与最大扫描页数上限；`MessageTokenCache` 清理已移除消息键；`ToolOutputIngressSupport` 实现单次解析复用。
3. **前端与客户端**：
   - `markdownBlocks.ts` 与 `MarkdownContent.tsx` 实现流式 Markdown 分块记忆化；`DraftChatContext.tsx` 拆分上下文解除 `AppShell` 击键重渲染；`ChatMessageList.tsx` 接入 `@tanstack/react-virtual` 虚拟滚动；`ProjectsPage.tsx` 改为服务端分页。
   - `liveReasoningStore.ts` 将 `liveReasoning` 下沉为外部 store，消除 `SessionWorkbench` 顶层重渲染；`useSessionChatController.ts` 固化空数组常量；输入选择器补齐 `memo`；`knowledge/api.ts` 增加 `total` 提前终止条件。
4. **OCR、Sandbox 与 MCP Server**：
   - `infra/ocr/` 移除全局 `Image.MAX_IMAGE_PIXELS` 改写，并修复推理超时后 `PIL.Image` Use-After-Close。
   - `infra/sandbox/gateway/` 修复 `AttachContainer` 竞态响应体泄漏，并将 `ExecuteRequest` 改为指针传递后显式清零。
   - `infra/compose.yml` 配置 Redis `--maxmemory` 与淘汰策略；`mcp_servers/enterprise_recruitment/` 的 `iv_list_my_interviews` 改用关联表索引与 `LEFT JOIN`。

---

## 二、分阶段修复方案

阶段 1–5 覆盖全部 **1 项 P0 与 17 项 P1**，阶段 6 覆盖 **P2 收尾项**。

### 阶段 1：OCR 资源安全与内存控制（P0 #1 + P1 #12/#13 + P2 #16/#17） — ✅ 已修复（语法已校验，本地环境未安装 `pytest`）

- **涉及文件**：
  - `infra/ocr/src/athena_ocr/pdf_renderer.py`
  - `infra/ocr/src/athena_ocr/service.py`
  - `infra/ocr/src/athena_ocr/engine.py`
  - `infra/ocr/src/athena_ocr/main.py`
  - `infra/ocr/src/athena_ocr/schemas.py`
- **具体改动**：
  1. [x] **消除 `PdfDocument` 跨线程 Use-After-Free（P0 #1，含 P2 #16）**：
     - 在 `PdfPageRenderer` 中引入 `threading.Lock`、`_in_flight: int` 与 `_close_requested: bool`。
     - `open()` 与 `close()` 均通过 `asyncio.to_thread` 执行，避免事件循环线程同步调用底层 C 库。
     - `render_page` 入口持锁校验未关闭并递增 `_in_flight`，`finally` 块递减 `_in_flight` 并在 `_close_requested and _in_flight == 0` 时关闭 `_pdf`；`close()` 在 `_in_flight > 0` 时仅置标志位，由最后退出的渲染线程关闭底层句柄。
     - `service.py` 中对单页 `asyncio.to_thread(renderer.render_page, plan)` 施加 `session.remaining_timeout()` 超时约束，并使用 `asyncio.shield` 与 `done_callback` 确保取消或超时瞬间生成的未消费 `PIL.Image` 确定关闭。
  2. [x] **ASGI 层流式请求体字节限流（P1 #12）**：
     - 在 `main.py` 注册 ASGI 中间件，针对 `/v1/ocr/recognize` 与 `/v1/ocr/recognize/base64` 先检查 `Content-Length`，再包装 `receive` 流式累加已读字节数；超出运行时上限（按 `settings.max_file_bytes` 计算并含 multipart/Base64 封装余量）立即返回 413 JSON，避免 Starlette 提前落盘或全量读入内存。
     - 移除 `schemas.py` 中静态写死的 `4 * DEFAULT_MAX_FILE_BYTES` 限制，统一以运行时 `settings.max_file_bytes` 为准。
  3. [x] **单图片路径移入并发信号量内解码与中间拷贝清理（P1 #13 + P2 #17）**：
     - `service.py` 单图片分支改用 `async with engine.session() as session:`，在持有并发许可后再执行 `asyncio.to_thread(open_validated_image, ...)` 与 `session.recognize_page(image)`。
     - `pdf_renderer.py:open_validated_image` 及时关闭 `exif_transpose` 产生的中间 `Image`；`engine.py:_PaddleOcrBackend.recognize_image` 仅在 `image.mode != "RGB"` 时执行 `.convert("RGB")` 并确保临时对象关闭。
- **验证方式**：已通过 `python3 -m py_compile` 语法检查（当前环境未安装 `pytest`，待在 OCR 服务虚拟环境中运行单测回归）。

---

### 阶段 2：MCP 会话池稳定性与生命周期治理（P1 #5–#8） — ✅ 已修复（待运行 Maven 测试验证）

- **涉及文件**：
  - `backend/src/main/java/com/athena/mcp/client/McpTransportClient.java`
  - `backend/src/main/java/com/athena/tool/runtime/McpToolProvider.java`
  - `backend/src/main/java/com/athena/mcp/service/McpService.java`
  - `backend/src/main/java/com/athena/mcp/client/McpSessionPoolProperties.java`
- **具体改动**：
  1. [x] **禁止非幂等写工具在执行阶段自动重试（P1 #5）**：
     - 为 `callTool` 与 `withPooledClient` 增加显式 `boolean allowOperationRetry` 参数（`McpToolProvider` 依据 `ToolRetryPolicy.isRetryableMcpTool` 传入）。
     - `handleAttemptFailure` 在 `operation.execute` 阶段（`initialized == true` 且非 `SessionUnhealthyException`）命中 `isSessionInvalidFailure` 时，先销毁失效会话，仅在 `allowOperationRetry && withinBudget` 时返回 `retryable = true`；不可重试写工具仅允许在 `initialize` 或 `healthCheck` 阶段重建重试。
  2. [x] **修复停机 `close()` 与 `acquireSession()` 竞态（P1 #6）**：
     - 在 `withPooledClient` 入口、`acquireSession` 入口及 `sessions.compute` 回调内检查 `closed` 标志，已关闭时抛出异常拒绝新建。
     - `close()` 设置 `closed = true` 后先关闭定时驱逐器，再迭代清空并关闭全部 `SessionHandle`。
  3. [x] **增加后台定时空闲/TTL 驱逐（P1 #7）**：
     - 在 `McpTransportClient` 启用池化时启动单线程 daemon `ScheduledExecutorService`（间隔取 `min(idleTimeoutSeconds, healthCheckIntervalSeconds)`，下限 30 秒），周期调用 `evictExpiredSessions()`；`@PreDestroy close()` 中调用 `shutdownNow()` 回收线程。
  4. [x] **停用、软删或改配时主动驱逐旧会话（P1 #8）**：
     - 在 `McpTransportClient` 暴露 `evictServerSessions(String serverId)`。
     - 在 `McpService` 的 `unregisterMcp`、`setMcpEnabled(false)`、`patchMcp`、`updateMcp` 事务提交后（`TransactionSynchronization.afterCommit`）主动调用 `evictServerSessions(serverId)`。
- **验证方式**：待统一执行后端测试（`McpTransportClientTest` 与 `McpService` 相关测试）。

---

### 阶段 3：后端并发控制、飞书同步与技能分页（P1 #1–#4） — ✅ 已修复（待运行 Maven 测试验证）

- **涉及文件**：
  - `backend/src/main/java/com/athena/org/service/OrgService.java`
  - `backend/src/main/java/com/athena/org/mapper/DepartmentMapper.java`
  - `backend/src/main/java/com/athena/org/mapper/UserDepartmentMapper.java`
  - `backend/src/main/java/com/athena/skill/service/SkillService.java`
  - `backend/src/main/java/com/athena/skill/mapper/SkillMapper.java`
  - `backend/src/main/java/com/athena/skill/controller/SkillController.java`
  - 新增迁移：`backend/src/main/resources/db/migration/V13__add_skill_admin_order_index.sql`
- **具体改动**：
  1. [x] **飞书同步互斥控制与线程池保护（P1 #1/#2）**：
     - 在 `OrgService.syncDirectory` 入口先尝试获取进程内互斥（`AtomicBoolean`）并在数据库事务内获取 PostgreSQL 事务级 advisory lock（`SELECT pg_try_advisory_xact_lock(...)`），防止多实例或同实例并发全量同步触发外键/唯一键冲突与死锁；并发冲突时直接返回 `409 feishu_sync_in_progress`。
     - 调整 `feishuFetchExecutor` 有界队列容量（`core=max=4`，队列容量 `64`），并在同步互斥下确保单次仅有一个同步任务占用拉取池。
  2. [x] **`user_departments` 差集更新替代全删全插（P1 #3）**：
     - 在 `applyFeishuDirectory` 事务内批量查出目标用户现有 `user_departments` 关系，按 `(userId, departmentId)` 计算待删除集合与待新增集合，仅对实际发生变更的关联行执行分批删除与插入，消除未变更关系的死元组与 WAL 膨胀。
  3. [x] **`SkillService.listAdmin` 下推数据库分页与索引（P1 #4）**：
     - `SkillMapper.selectManageableAdmin` 增加 `countManageableAdmin` 与 `LIMIT/OFFSET` 分页查询；`SkillController` 保留默认分页参数保持接口向后兼容。
     - 在 `V13` 补充部分索引 `ix_skills_admin_visibility_slug_id ON skills (visibility_scope, slug ASC, id ASC) WHERE deleted_at IS NULL`。
- **验证方式**：待统一执行后端测试（`OrgServiceTest` 与 `SkillServiceTest`）。

---

### 阶段 4：前端分包去环、流式 Markdown 修复与 Eval Tab 门控（P1 #9–#11） — ✅ 已修复（待运行构建与测试验证）

- **涉及文件**：
  - `frontend/vite.config.ts`
  - `frontend/src/shared/lib/markdownBlocks.ts`
  - `frontend/src/features/evals/hooks.ts`
  - `frontend/src/features/evals/AdminEvalsPage.tsx`
- **具体改动**：
  1. [x] **消除 `react-vendor <-> vendor` 循环 chunk 依赖（P1 #9 + P2 #15）**：
     - 在 `vite.config.ts` 中将 `cookie`、`set-cookie-parser`、`loose-envify`、`js-tokens` 归入 `react-vendor`；在 `packageNameFromModuleId` 入口先剥离 `?query` 后缀并移除冗余的 `@types/*` 列表项。
  2. [x] **修复 `markdownBlocks.ts` 退化（P1 #10 + P2 #15）**：
     - 脚注语法检测改为按行跳过围栏代码块与行内反引号片段，避免技术回答中的 `[^a-z]` 等正则写法触发整篇退化；改用线性扫描消除单行 $O(L^2)$ 匹配。
     - 流式场景下，末尾活跃块尚未闭合引用定义行时不提前将其提取进 `definitionPrefix`，避免每帧重写全部已闭合块。
  3. [x] **补全 `AdminEvalsPage` 非当前 Tab 查询门控（P1 #11）**：
     - 为 `useEvalTrials` 与 `useEvalTrialDetail` 补充 `activeTab === "runs"` 门控，为 `useEvalCases` 补充 `activeTab === "datasets"` 门控。
- **验证方式**：待在 `frontend/` 执行 `npm run build`（验证无 Rollup 循环 chunk 警告且分包体积合理）与 `npm test`。

---

### 阶段 5：`enterprise_recruitment` MCP 查询与连接安全（P1 #14–#17 + P2 #18） — ✅ 已修复（Python 语法已校验，本地环境未安装 `pytest`）

- **涉及文件**：
  - `mcp_servers/enterprise_recruitment/db.py`
  - `mcp_servers/enterprise_recruitment/services/analytics_service.py`
  - `mcp_servers/enterprise_recruitment/clock.py`
  - `mcp_servers/enterprise_recruitment/services/interview_service.py`
- **具体改动**：
  1. [x] **`ana_get_interviewer_sla_report` 改用 `interview_interviewers`（P1 #14）**：
     - 将两段 SQL 中的 `JOIN json_each(iv.interviewer_ids_json)` 替换为 `JOIN interview_interviewers ii ON ii.interview_id = iv.interview_id JOIN employees e ON e.employee_id = ii.interviewer_id`。
  2. [x] **`run_due_jobs` 消除 `julianday()` 索引失效与临时表清理（P1 #15 + P2 #18）**：
     - 统一使用 `format_iso` 产出的标准 `+08:00` ISO-8601 字符串，将 `julianday(col) <= julianday(?)` 改为直接列比较 `col <= ?`，恢复复合索引的时间列范围定位；将 `clock.py` 中的 `json_each` 改用 `interview_interviewers`；使用 `try...finally` 保证 6 张 `TEMP TABLE` 在异常路径确定执行 `DROP TABLE IF EXISTS`。
  3. [x] **面试冲突检查与槽位释放索引化（P1 #16）**：
     - 在 `db.py` 增加 `idx_interviewer_slots_booked_interview ON interviewer_slots(booked_interview_id)`。
     - `_check_schedule_conflicts` 改为基于候选人（`a.candidate_id`）、面试官（`EXISTS ... interview_interviewers`）、会议室（`i.room_id`，仅 `ONSITE`）条件联合过滤后再做时间重叠判断，消除无条件全表扫描 `interviews`。
  4. [x] **`reset_to_baseline` 与连接缓存加固（P1 #17 + P2 #18）**：
     - 在 `db.py` 维护进程级线程连接登记表（`weakref.WeakSet`，受 `_STATE_LOCK` 保护），`reset_to_baseline` 与 `atexit` 均通过 `_close_all_registered_connections` 关闭所有线程持有的目标路径连接后再执行文件替换；将 `PRAGMA busy_timeout = 10000;` 调整至 `PRAGMA journal_mode = WAL` 之前并与 `timeout=10.0` 保持一致。
- **验证方式**：已通过 `python3 -m py_compile` 语法检查（当前环境未安装 `pytest`，待在 MCP Server 虚拟环境中运行单测与 `EXPLAIN QUERY PLAN` 回归）。

---

### 阶段 6：P2 收尾项 — ✅ 已修复（2 项已评估核查，其余已完成代码改动）

| 状态 | 模块 | 文件路径 | 具体改动 |
| :---: | :--- | :--- | :--- |
| [x] | **后端** | `backend/src/main/java/com/athena/eval/service/EvalReportService.java` | 由按日聚合结果 `dailyRows` 汇总 `totals`，减少 1 次全窗口扫描，并移除未使用的 `EvalCostTotalsRow` 引用 |
| [x] | **后端** | `backend/src/main/java/com/athena/mcp/mapper/McpToolMapper.java` | 为 `selectActiveByIdsForUpdate`、`updateDiscoveredFieldsBatch`、`updateApprovalByIds`、`updateMainAgentBindingByIds` 补齐空集合 `default` 防御 |
| [x] | **后端** | `backend/src/main/java/com/athena/run/service/AutoTitleService.java` | 增加 `ConcurrentHashMap.newKeySet()` 按 `sessionId` 的在途去重集合 |
| [x] | **后端** | `backend/src/main/java/com/athena/run/worker/BoundedToolOutputMemory.java` | 补齐 `putAll`/`compute`/`computeIfAbsent`/`computeIfPresent`/`merge`/`replace`/`entrySet`/`values` 同步覆盖 |
| [x] | **后端** | `backend/src/main/java/com/athena/skill/service/SkillService.java` | 细化 `DataIntegrityViolationException` 映射（`mapSkillIntegrityException`），区分唯一索引冲突与外键/CHECK 失败 |
| [x] | **后端** | `backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java` | 将 `deleteExpiredAuthSessions` 的 `OR + LIMIT` 拆分为按过期时间与按吊销时间两条独立分批删除语句 |
| [x] | **后端** | `backend/src/main/resources/db/migration/V13__add_skill_admin_order_index.sql` | 同步为 `ix_knowledge_bases_updated_id` 补充 `WHERE deleted_at IS NULL` 部分索引条件 |
| [x] | **后端** | `backend/src/main/java/com/athena/mcp/client/McpTransportClient.java` | 已评估：`mcp-core` 的 `HttpClientStreamableHttpTransport.Builder` 在内部创建 `HttpClient`，不提供外部共享实例注入入口；维持逐传输创建并在 `closeJdkHttpClient` 中显式 `shutdownNow` 释放 |
| [x] | **前端** | `frontend/src/features/chat/runStream.ts` | 当 `events` 达到 `MAX_RUN_STREAM_EVENTS` 截断上限时，忽略 `sequence` 小于窗口最小值的旧事件，防止状态回退 |
| [x] | **前端** | `frontend/src/features/chat/useRunStream.ts` | `reconcile` 过滤已保存轮次时同步从 `pendingReasoning` 中删除对应轮次 |
| [x] | **前端** | `frontend/src/features/chat/DraftChatContext.tsx` | 为 `sessionHandoffsRef` 增加容量上限（`MAX_DRAFT_ENTRIES = 32`）与按写入顺序淘汰策略 |
| [x] | **基础设施** | `infra/compose.yml` | 已核查：业务 Redis 写入均通过带 TTL 的 `opsForValue().set(..., stateTtl)` 或含 `PEXPIRE` 的 Lua 脚本，适配 `volatile-lru` 策略 |

---

## 三、待确认决策点

1. **执行范围**：执行全部 **阶段 1–6**，或先仅执行 **阶段 1–5（P0 + P1）**。
2. **飞书同步接口契约（阶段 3）**：保持 `syncFromFeishu` 为同步返回（通过互斥锁 + 并发拉取 + 差集更新解决冲突、503 与长事务），或改造为异步触发与状态轮询接口。
