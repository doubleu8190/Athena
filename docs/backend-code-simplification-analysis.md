> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 后端全模块业务逻辑梳理与代码精简分析报告

- **分析对象**：`backend/src/main/java/com/athena/*`（共 26 个顶层模块及应用入口）
- **基线版本**：`HEAD` 提交 `bcb0dcb8` 叠加第一轮已落地精简（原始基线 437 文件 / 63,658 SLOC；当前基线 428 文件 / 62,736 SLOC，纯注释行 2,917 行）
- **分析日期**：2026-12-16
- **约束条件**：
  1. 不引入 Lombok，保持纯 Java 21 编写；
  2. 不使用反射（禁止 `Class.getEnumConstants()`、运行时类名检查或反射代理）；
  3. 保留全部枚举类既有实现（第一轮枚举改动已全部回退）；
  4. 保留全部既有代码注释（仅随死代码整体删除对应方法/文件的注释）；
  5. 保持全部现有业务功能、API 契约、错误码、并发安全与权限边界；
  6. 遵循现有静态检查门禁（`checkstyle.xml` 单文件不超过 600 行、方法不超过 100 行、`ArchitectureGuardrailTest` 零包级循环依赖）。

---

## 一、总体结论与刚性下限分析

### 1.1 三档无损精简空间测算

对当前 62,736 SLOC（428 个主代码文件）逐模块阅读与定量评估结果如下（全部估算均已剔除枚举改动）：

| 方案档位 | 门禁与配置前提 | 可精简 SLOC | 占当前基线比例 | 叠加第一轮（-922 SLOC）相对原始基线（63,658 SLOC）比例 |
| :--- | :--- | ---: | ---: | ---: |
| 方案一 | 保持 `FileLength <= 600` 门禁，不动 `config/properties/*` | 6,571 – 8,273 | 10.5% – 13.2% | 11.8% – 14.4% |
| 方案二 | 保持 `FileLength <= 600` 门禁，将 22 个 `*Properties` 转为构造器绑定 `record` | 7,321 – 9,093 | 11.7% – 14.5% | 12.9% – 15.7% |
| 方案三 | 放宽 `FileLength` 门禁并合并 30 余个强行拆分的 `*Support` / `*Validator` 协作者类，叠加方案二 | 10,021 – 12,463 | 16.0% – 19.9% | 17.2% – 21.0% |

### 1.2 刚性代码下限构成与目标差距

无损精简方案三（10,021–12,463 SLOC，叠加第一轮共 10,943–13,385 SLOC）与初始设定的“精简三分之一（约 21,219 SLOC）”目标存在约 7,800–10,200 SLOC 的差距。该差距由三类刚性代码构成：

1. **MyBatis-Plus 实体类样板（约 4,600 SLOC）**：全库 48 个 `*Entity` 类依赖 `LambdaQueryWrapper` 方法引用，在不使用 Lombok 的约束下需要显式保留 getter/setter。
2. **枚举定义（约 1,890 SLOC）**：全库 54 个 `*Enum` 类按要求保持原样。
3. **高安全与高并发核心逻辑**：包括多副本并发租约与 `execution_epoch` 防脑裂控制、Redis Streams 与 PostgreSQL 水位对齐的 SSE 断线重放、上下文压缩 v2 逐字核验与四级长度守卫、SSRF/云元数据 IP/Zip-Slip/压缩炸弹/MCP 身份防伪造等安全门禁，此类逻辑属于业务正确性与安全性核心，删减会导致功能或安全退化。

---

## 二、第一轮已完成精简与验证记录

在进入全模块深度调研前，工作区已完成第一轮基础精简，累计净减少 **922 SLOC（-1.45%）**，文件数从 **437** 降至 **428**，保留代码注释零删减（总纯注释行从 2,963 降至 2,917，减少的 46 行为已删除的 14 个单类空壳 TypeHandler 及 2 个零调用死方法的自身注释），所有枚举文件已完整回退至 `HEAD`。

### 2.1 第一轮精简明细

| 序号 | 精简项 | 净减 SLOC | 涉及文件与说明 |
| ---: | :--- | ---: | :--- |
| 1 | 泛化 `JsonbTypeHandler` | -131 | 将 `com.athena.config.typehandler.JsonbTypeHandler` 改为具体类并增加 `JsonbTypeHandler(Class<T>)` 构造器；替换 8 个实体上的 `@TableField`，删除 14 个单类子类（`SkillDependencyCheckTypeHandler` 等） |
| 2 | 移除 3 个零调用死方法 | -28 | 删除 `SecretCipher.fromEnvironment()`、`FeishuClient.hasValidCachedToken()`、`VerbatimSpanVerifier.canRepair()` |
| 3 | 移除旧 `AthenaProperties` 兼容构造 | -203 | 清理 `KnowledgeWorkerScheduler`、`KnowledgeSearchService`、`ModelProfileService`、`FeishuClient`、`QdrantClient`、`MemoryQdrantClient`、`RemoteEmbeddingClient`、`DocumentParserService`、`ToolRetryExecutor`、`RunService`、`RunWorkerScheduler`、`ToolRoundCoordinator`、`SessionHistoryRecallService` 共 13 个类中仅服务旧测试的兼容构造器与依赖字段，并同步适配测试 |
| 4 | 跨模块 HTTP 与调度基础设施抽取 | -203 | 新增 `QdrantRestSupport`（含静态 `QdrantRestException` 基类，无反射）去重 `QdrantClient`（-143）与 `MemoryQdrantClient`（-194）；新增 `KnowledgeHttpSupport` 去重 `RemoteEmbeddingClient`（-54）、`RemoteRerankClient`（-47）、`RemoteOcrClient`（-9）；新增 `PollingSchedulerSupport` 去重 `EvalWorkerScheduler`（-61）与 `KnowledgeWorkerScheduler`（-5） |
| 5 | JSON Schema 改用 Text Blocks | -215 | 新增 `JsonSchemas.parseObject(String)`，将 `BuiltinCoreToolProvider`（-190）、`SandboxToolProvider`（-41）、`SubagentToolProvider`（-2）的嵌套 `Map.of`/`LinkedHashMap` Schema 定义改为可读 JSON 文本块 |
| 6 | 通用工具与 Controller 鉴权收口 | -82 | 新增 `CommonUtils`（`isBlank`、`containsControlChar`、`copyNullableList`）替换 13 处重复私有方法；新增 `AuthPrecheckFilter.requireAuth(request, errorCode)` 替换 5 个 Controller 的私有 `requireAuth` 包装 |
| 7 | 修复 `HEAD` 既有 Checkstyle 违规 | -60 | `ToolOutputIngressSupport`（648 -> 596 行）合并两套省略键渲染；`ContextEpisodeEngine`（611 -> 589 行）将 4 级硬上限裁剪循环化 |

### 2.2 第一轮验证结果

- **Checkstyle 检查**：`cd backend && mvn -o checkstyle:check` 0 违规通过。
- **架构与测试门禁**：`ArchitectureGuardrailTest` 与 `TestStrategyGuardrailTest` 2/2 通过（0 个顶层包循环依赖，0 个违规 Mock 框架依赖）。
- **全量集成测试**：连接本地 PostgreSQL 18.6 与 Redis 运行全量 628 个用例，初始 619 通过 + `EvalWorkerSchedulerTest` 单独复跑 5/5 通过（合计 **620 通过、2 跳过、6 项失败**）。6 项失败均为 `HEAD` 基线提交 `2033e9ae` 既有问题（`SessionPurgeServiceTest` 外键约束、`RunContextAssemblerTest` 缺少 `execution_epoch` 列与压缩桩响应触发重试、`MidRunContextCompactorTest` L272），与本轮精简修改无关；压缩、Qdrant、Embedding、Rerank 与工具参数校验套件全部通过。

---

## 三、全后端 26 个模块精简潜力汇总表

| 模块 | 文件数 | 当前 SLOC | 保持 600 行可精简 | 放宽 600 行额外可精简 | 合计可精简 | 核心精简方向 |
| :--- | ---: | ---: | ---: | ---: | ---: | :--- |
| `run` | 69 | 15,379 | 1,500–1,850 | +1,060–1,140 | 2,560–2,990 | 10 个 Bean 双构造改 `@Nullable` 单构造、压缩 v2 跨轮/Run 内去重、Mapper `@ResultMap`、10 组跨类复制收口、合并 15 个 `*Support` |
| `eval` | 51 | 7,785 | 735–1,005 | +320–450 | 1,055–1,455 | `EvalSessionImportService` 改强类型直构、合并请求 DTO/累加器/失败回写、导出改 Text Blocks、合并 3 个 `*Support` |
| `knowledge` | 46 | 7,089 | 655–915 | +280–400 | 935–1,315 | 文档新建/替换 4 路径合一、清理直写 SQL 前无效 setter、`ChunkProjection` 改 `record`、合并 3 处索引构建与 4 组协作者 |
| `tool` | 24 | 4,924 | 560–680 | +120–160 | 680–840 | `ToolRetryPolicy` 改 `record`、5 个 Provider 公共校验模板、`BuiltinToolExecutor` 数值解析与异常收口、下沉超管会话复核 |
| `skill` | 19 | 3,599 | 400–500 | +130–180 | 530–680 | 删除 `SkillService` 9 个纯透传方法、复用 `AccessModels`、合并版本插入与 YAML 解析、合并 2 个协作者 |
| `mcp` | 12 | 2,776 | 340–420 | +160–210 | 500–630 | 复用 `AdminToolResponse` 与 `convertValue`、合并 `discover`/`callTool` 生命周期与事务模板、合并 2 个协作者 |
| `llm` | 19 | 2,756 | 305–385 | +160–220 | 465–605 | 39 字段 `ModelProfileUpdatePatch` 改 `Set<String> presentFields`、消除 19 参数传递链、合并 3 个协作者 |
| `org` | 16 | 2,234 | 150–190 | +130–160 | 280–350 | `FeishuClient` 通用分页器与 GET/POST 重试收口、`no-store` 响应、邮箱归一化、合并 2 个协作者 |
| `config` | 40 | 2,196 | 320–360（含 `properties` 转 `record` 为 1,070–1,180） | — | 320–1,180 | 移除 `AthenaPropertiesConfig`、`RedisStreamConfig` 改用 `RedisURI.create`、22 个 `*Properties` 改构造器绑定 `record` |
| `memory` | 9 | 1,934 | 180–220 | +120–150 | 300–370 | 清理 `isAvailable()` 死分支与透传重载、合并查询条件构造与 Qdrant 删除方法、合并 3 个协作者 |
| `sandbox` | 7 | 1,425 | 125–155 | +45–70 | 170–225 | 消除 `dedupeFilename`/`sanitizeFlatFilename` 逐字复制、合并 3 处超时解析与输入 ID 归一 |
| `auth` | 9 | 1,333 | 130–165 | +55–75 | 185–240 | 合并 `AuthController` Cookie/响应头样板、飞书字段赋值与邮箱归一化、合并 Redis 降级模板 |
| `file` | 8 | 1,306 | 100–130 | +35–45 | 135–175 | 合并上传与产物 2 套存储+事务发布+孤儿清理链路、流式 ZIP 校验去临时文件、删除无效 `set(null)` |
| `subagent` | 7 | 1,186 | 250–275 | +40–50 | 290–325 | `SubagentMapper` 2 个投影改 `record`、`BUILTIN_AVAILABLE_TOOLS` 工厂、文本/数值校验泛化、移除冗余二次鉴权 |
| `access` | 10 | 1,042 | 55–75 | +45–60 | 100–135 | 清理 `ScopedResourceSupport` 4 个零生产调用方法、合并部门与批量授权查询、合并 2 个协作者 |
| `message` | 14 | 926 | 70–90 | — | 70–90 | 移除 `ExecutionMessageWriter` 3 个冗余 `String role` 重载与无效判空、合并 `MessageModels` 遍历 |
| `security` | 12 | 851 | 80–105 | — | 80–105 | `UploadAdmissionFilter` 改规则表消去 5 个私有匹配方法、合并 JSON 错误写出与 `SecretCipher` 初始化 |
| `preference` | 10 | 584 | 105–125 | — | 105–125 | 删除 `PreferenceService` 0 生产调用的遗留上下文拼接链路、复用 `CommonUtils.containsControlChar` |
| `session` | 6 | 560 | 55–70 | — | 55–70 | `SessionUpdateRequest` 改 `record` + `Optional`、合并 3 处 ID 归一化与活跃 Run 计数 SQL |
| `common` | 17 | 559 | 38–48 | — | 38–48 | `PromptBoundarySanitizer` 正则替换简化、`Hashes` 提取 `sha256()`、`ArchivePaths` 复用 `CommonUtils` |
| `project` | 6 | 514 | 85–100 | — | 85–100 | `ProjectUpdateRequest` 改 `record` + `Optional`、合并 3 个文本归一化方法 |
| `systemprompt` | 8 | 482 | 55–70 | — | 55–70 | 合并 `save`/`restore` 重复 CAS 锁验逻辑、复用公共超管会话复核 |
| `maintenance` | 3 | 447 | 135–155 | — | 135–155 | `DatabaseMaintenanceMapper` 17 个同构级联清理方法收口为 3 个白名单驱动方法、调度器复用 `PollingSchedulerSupport` |
| `cli` | 1 | 405 | 75–95 | — | 75–95 | 移除 `runFileMaintenance` 无效 `pendingDeletes` 二次缓冲、统一参数校验异常 |
| `storage` | 1 | 282 | 55–75 | — | 55–75 | 抽取 7 个操作共享的校验+初始化+异常映射执行模板、内联一次性 `ResolvedConfig` |
| `web` + 根包 | 4 | 161 | 13–20 | — | 13–20 | `GlobalExceptionHandler` 流式收敛、`AthenaApplication` 参数拼接简化 |
| **全后端合计** | **428** | **62,736** | **6,571–8,273（含 `properties` 转 `record` 为 7,321–9,093）** | **+2,700–3,370** | **10,021–12,463（16.0%–19.9%）** | — |

> 注：`eval` 模块中 `EvalSessionImportService`、`EvalPiiRedactor`、`EvalReportService`、`EvalReportExportSupport` 与 `EvalRunService.submitHumanReview` 目前在 `src/main` 无 REST Controller 或 CLI 入口调用（合计约 1,380 SLOC），仅被测试或内部支撑类引用；上述汇总已完整保留该部分代码，未计入无损精简口径。

---

## 四、跨模块共性精简杠杆

以下 6 项公共抽象可一次提取并在多个模块同步减重，遵循现有包依赖 DAG（`common` / `security` / `access` 处于下游基础层）：

1. **实时超管会话与角色复核组件（`security` / `auth` 层统一提供，约 -130 SLOC）**
   `tool/service/ToolGovernanceService`、`mcp/service/McpServerToolSyncSupport`、`llm/service/ModelProfileService`、`systemprompt/service/SystemPromptService` 四处各自注入 `AuthSessionMapper` 与 `UserMapper`，重复实现相同的活跃会话有效性校验与 `SUPER_ADMIN` 数据库实时复核。下沉为统一认证复核方法后可消除 4 处冗余注入与校验代码。
2. **统一资源可见性治理骨架（下沉至 `access/service/AccessPolicyService` 与 `ScopedResourceSupport`，跨模块净减约 160–220 SLOC）**
   `skill`、`mcp`、`subagent`、`knowledge` 四模块各自重复编写 `toDomainGrants`、`filterManageable`、`resolveUpdatedVisibility`、`syncResourceGrants`，并在 `create*` 中调用 `resolveAndValidateVisibility` 后再次执行冗余 `canCreateResource` 校验；`SkillModels` 亦复制了 `AccessModels` 已有授权 DTO。在 `access` 模块补齐批量同步与更新解析方法（约 +30 SLOC）后，可在 4 个业务模块同步消除重复治理逻辑。
3. **严格 `JsonNode` PATCH 解析工具（`StrictJsonNodes`，约 -100+ SLOC）**
   `ToolModels.ToolMetadataPatch`、`McpModels.McpServerPatchRequest`、`LlmModelValidator.parseUpdatePatch` 各自手写强类型 `JsonNode` 字段读取与允许键白名单校验，统一为共享解析工具可消除三处样板。
4. **MyBatis 只读投影类转 Java `record`（约 -135 SLOC）**
   `SubagentMapper` 中的 2 个内部只读投影类（`EnabledMcpServerRow`、`McpToolRow`，约 -75 SLOC）与 `KnowledgeChunkMapper.ChunkProjection`（约 -60 SLOC）不参与 MyBatis-Plus `LambdaQueryWrapper` 更新，可直接替换为 `record`。
5. **Spring Boot 3 可选依赖单构造化（`@Nullable`，约 -210–235 SLOC）**
   `run` 模块 10 个核心 Bean 为兼容可选注入（如 Redis 或 SnapshotStore），同时保留生产 `ObjectProvider<T>` 构造器与测试直传构造器，产生大量双构造转发样板。改用单一构造器 + `@Nullable` 参数可直接注入实例或 `null`。
6. **公共纯函数收口至 `CommonUtils` / `SecretCipher`（约 -90+ SLOC）**
   收口 `trimToNull`、事务提交后回调 `runAfterCommit`（`run` 3 处 + `memory` 1 处）、剩余控制字符扫描（`ToolGovernanceService`、`ToolModels`、`SubagentValidator`、`AuthInputNormalizer`、`PreferenceModels`、`KnowledgeService`、`ArchivePaths`）、`SecretCipher.initCipher`（`mcp` + `llm`）、32 字节安全随机 Token 生成（`auth` 2 处）与 `normalizeOptionalEmail`（`org` + `auth`）。

---

## 五、26 个模块逐模块业务逻辑、精简方案与功能不变量

### 5.1 `com.athena.run`（69 文件，15,379 SLOC）

- **业务逻辑**：核心 Agent 执行引擎，包含 7 个子域：
  1. Run 生命周期与幂等审批（`RunService`、`RunApprovalSupport`）：会话级 `FOR UPDATE` 串行化提交、待审批/等待输入状态切换、取消联动；
  2. 分布式队列调度与租约控制（`RunWorkerScheduler`）：虚拟线程配合 `FOR UPDATE SKIP LOCKED` 抢占 `origin='user'` 主 Run，周期性租约续期与 `execution_epoch` 防脑裂；
  3. 多轮 LLM 流式与工具并发执行循环（`RunExecutor`、`ToolRoundCoordinator`）：消息装配、流式输出、工具审批挂起/恢复与并发工具调用；
  4. 子智能体两阶段异步派发与结果回填（`SubagentRunCoordinator`）；
  5. Redis Streams + PostgreSQL 水位对齐 SSE 实时推送与断线重放（`RunStreamService`、`RunStreamReplaySupport`）；
  6. 上下文装配与上下文压缩 v2（`RunContextAssembler`、`RunContextCompressionSupport`、`MidRunContextCompactor`、`worker/compression/*`）：Ledger/Episodes 摘要生成、4 级长度守卫、逐字跨度核验 `VerbatimSpanVerifier` 与大工具输出入库摘要；
  7. 会话历史召回、思考轮次持久化与自动标题生成（`SessionHistoryRecallService`、`RunAttemptSupport`、`SessionTitleService`）。
- **可精简点**：
  - *保持 600 行（1,500–1,850 SLOC）*：10 个 Spring Bean `ObjectProvider<T>` 双构造改 `@Nullable` 单构造（-210~235）；合并 `RunContextCompressionSupport` 与 `MidRunContextCompactor` 重复的 4 级守卫、分块渲染、L0 折叠与反序列化（-190~240）；抽取 `ToolOutputIngressSupport` 与 `VerbatimSpanVerifier` 重复的 JSON 主数组及 Markdown/CSV/TSV 表格检测（-80~100）；移除 `SubagentRunCoordinator` 中零调用的旧单阶段派发 `dispatchSubRunsAndSuspendParent`（-65~85）；`SessionContextEpisodeMapper` 与 `SessionContextLedgerMapper` 使用 `@ResultMap` 复用重复 `@Results`（-60）；`RunMapper` 合并 `markWaiting*` SQL 并改 Text Blocks（-110~150）；收口 10 组跨类复制逻辑（`isRunOrParentCancelled`、`cancelToolCalls`、`runAfterCommit`、`extractCallArguments`、切片分页等，-250~280）；`RunStreamReplaySupport` 合并对账与流解析重复（-65~80）；固定负载 `LinkedHashMap` 改 `record`/`Map.of`（-140~180）；清理冗余重载/转发与 `RunModels` 状态别名（-170~210）；`RunEntity` 提取 `isSubagent()`/`effectiveEpoch()`（-45~60）。
  - *放宽 600 行（+1,060–1,140 SLOC）*：将 15 个 `*Support` / `*Projector` 类合并回 7 个宿主类。
- **功能不变量**：同一会话至多 1 条活跃主 Run；`RunWorkerScheduler` 仅抢占 `origin='user'` 主 Run；`run_events.sequence` 严格单调递增且 Redis Stream 通知在数据库事务 `afterCommit` 后触发；参考上下文严格隔离在 `<reference_context>` 标签内；压缩 LLM 调用在数据库事务外执行，模型输出须经 `VerbatimSpanVerifier` 核验；保持 `eval` 模块依赖的 20 个 `com.athena.run` 类及方法签名（如 `RunService.createEvalRun`、`RunExecutor`）兼容。

### 5.2 `com.athena.eval`（51 文件，7,785 SLOC）

- **业务逻辑**：离线/自动评测平台，包含评测集与不可变版本冻结（`EvalDatasetService`）、JSON/YAML 导出导入（`EvalDatasetExchangeService`）、线上会话脱敏导入（`EvalSessionImportService`、`EvalPiiRedactor`）、评测 Run 编排与预算熔断/基线对比（`EvalRunService`、`EvalRunSummarySupport`）、两阶段隔离执行与规则/LLM 评判（`EvalTrialRunner`、`EvalTrialContextSupport`、`grader/*`）以及成本汇总与 JUnit/Markdown 报告生成（`EvalReportService`、`EvalReportExportSupport`）。
- **可精简点**：
  - *保持 600 行（735–1,005 SLOC）*：`EvalSessionImportService` 去除先手写 `LinkedHashMap` 再 `convertValue` 转强类型模型的往返并复用 `MessageModels.extractText`、`EvalDatasetService.ensureCaseKeyUnique`/`buildDraftEntity`（-140~190）；合并 `EvalModels` 中 11 字段完全一致的 `CaseCreateRequest`/`CaseUpdateRequest`、精简 `GraderEvidence` 8 个全 null 工厂与 `EvalRunModels` 旧构造器（-150~200）；`EvalReportExportSupport` 的 JUnit XML / Markdown 拼接改 Text Blocks（-90~120）；合并 `EvalReportService` 的 `DailyAccumulator`/`DatasetAccumulator`、两处 `loadVersionCaseMap`、`round4`、`EvalTrialContextSupport` 3 处失败回写、`EvalTrialMapper` 同构抢占 SQL 与 `EvalTrialRunner` 重复 19 参数构造器（-350~490）。
  - *放宽 600 行（+320–450 SLOC）*：合并 `EvalRunSummarySupport`、`EvalTrialContextSupport`、`EvalReportExportSupport` 等协作者。
- **功能不变量**：管理端接口仅允许 `SUPER_ADMIN`；发布版本生成不可变 `eval_version_cases` 与 canonical SHA-256，导入导出保持 `schema_version="1.0"` 与按 `case_key` 幂等 upsert；Trial 期间抑制实时 SSE，使用 `SessionOrigin.EVAL` 与独立克隆附件并在结束及补偿阶段回收未终态记录与 Trial 记忆；工具默认 Fail-Closed（`MOCK_EXTERNAL`），沙箱自动审批校验 `computeExpectedSandboxApprovalHash`；阶段一/二双信号量隔离抢占与预算熔断语义不变；全接口 JSON 维持 `SNAKE_CASE`。

### 5.3 `com.athena.knowledge`（46 文件，7,089 SLOC）

- **业务逻辑**：企业知识库全链路：三层可见性目录与项目绑定（`KnowledgeService`）、幂等文档导入/版本替换与 MinIO 孤儿清理（`KnowledgeDocumentService`）、Tika/OCR 多格式解析与确定性分块/中文分词（`DocumentParserService`、`TextChunker`）、带 `execution_epoch` 防脑裂的异步入库/清理/离线重建（`KnowledgeWorkerScheduler`、`KnowledgeJobExecutor`、`KnowledgeReindexService`）及 Qdrant + Rerank 混合检索与二次回库 ACL 复核（`KnowledgeSearchService`）、知识库维护模式过滤（`KnowledgeMaintenanceFilter`）。
- **可精简点**：
  - *保持 600 行（655–915 SLOC）*：合并 `KnowledgeDocumentService` 文本/文件新建与替换 4 条重复主流程、合并加锁可见性校验并删除 `KnowledgeDocumentPersistenceSupport` 重复 `enqueueIngestJob`（-180~240）；清理 `KnowledgeJobExecutor` 直写 SQL 前约 40 行无效 `set*` 赋值、`KnowledgeChunkMapper.ChunkProjection` 改 `record`（-60）、合并 `KnowledgeJobMapper`/`KnowledgeSourceMapper` 重复 SQL（-50~110）；合并 `KnowledgeIndexService`/`KnowledgeReindexService`/`KnowledgeJobExecutor` 3 处索引点构建与向量化逻辑、`RemoteOcrClient` 接入 `KnowledgeHttpSupport`、合并 `EmbeddingException`/`RerankException` 公共基类（-130~180）；合并 `KnowledgeSearchService` 与 `TextChunker` 重复 token 计数/前缀二分、`DocumentParserService` 图片重复解码、10 参数 `ChunkLocator` 构造与 `KnowledgeService`/`KnowledgeController` 重复鉴权（-190~280）。
  - *放宽 600 行（+280–400 SLOC）*：合并 4 组拆分协作者类。
- **功能不变量**：不可读知识库返回 404，混合检索 Qdrant 召回后须二次回库校验实时 ACL 与 `active_version_id`；`Idempotency-Key` 异指纹返回 409，存在 `pending_version_id` 时拒绝替换；文件写入 MinIO 后 DB 回滚须删除孤儿对象；`FOR UPDATE SKIP LOCKED` 遵守全局与单 owner 并发上限、租约续期校验 `execution_epoch`、跨表加锁维持固定顺序；文档解析大小/页数/宏与禁止 HTTP 自动重定向规则不变；`athena.knowledge-maintenance=true` 时仅放行只读、单库检索与认证接口。

### 5.4 `com.athena.tool`（24 文件，4,924 SLOC）

- **业务逻辑**：统一工具执行桥接（`AthenaToolExecutionBridge`）聚合 5 类 `ToolProvider`（核心内置、沙盒、MCP、技能、子智能体），执行 JSON Schema 2020-12 规范化校验（`ToolSchemaNormalizer`、`ToolArgumentsValidator`）、MCP 身份字段防伪造强绑定（`McpIdentityArgumentBinder`）、只读工具预算内重试（`ToolRetryExecutor`、`ToolRetryPolicy`）及工具目录/审批治理（`ToolGovernanceService`、`ToolApprovalFormatter`）。
- **可精简点**：
  - *保持 600 行（560–680 SLOC）*：`BuiltinToolExecutor` 合并 3 个数值解析方法、收口 4 个记忆工具通用执行/异常包装、去除已由前置 Schema 校验覆盖的重复校验与常量别名（-110）；`ToolRetryPolicy` 改 `record`、`ToolRetryExecutor` 内联过度拆分的单次尝试辅助并移除 `AttemptOutcome`（-120）；5 个 `ToolProvider` 提取公共子智能体校验失败模板、合并两处 `truncateHint`、`SkillToolProvider` 静态 Schema 改 `JsonSchemas.parseObject`（-100）；`ToolGovernanceService` 下沉 `verifySessionAndRole`、合并公/管分页加载，`ToolModels` 复用 `CommonUtils` 与 `StrictJsonNodes`，`ToolArgumentsValidator` 直接复用 `ValidationOutcome` 去掉 `ValidationResult`，精简 `McpIdentityArgumentBinder` 重复 Schema 扫描（-230~350）。
  - *放宽 600 行（+120–160 SLOC）*：合并 `SkillToolProjectionSupport` 与 `ToolSchemaNormalizer`。
- **功能不变量**：5 个 `ToolProvider` 注册顺序（10/20/30/40/50）、`MAX_SUBAGENT_DEPTH`、`FORBIDDEN_TOOL_IDS` 与 `allowedToolIds` 校验不变；`ToolRunView.knowledgeBaseIds` 维持 `null`（默认检索）与 `[]`（跳过检索）双态语义；MCP 身份字段在模型 Schema 中裁剪并在执行前按 `OVERRIDE`/`REJECT` 强绑定；仅只读工具自动重试；`ToolSchemaNormalizer` 阻断外部 `$ref` 并保持 `1.0 -> 1` 浮点整数规范化。

### 5.5 `com.athena.skill`（19 文件，3,599 SLOC）

- **业务逻辑**：个人 Markdown 技能与企业 ZIP 技能包全生命周期管理（`SkillService`、`PersonalSkillService`、`SkillPersistenceSupport`）、防压缩炸弹/Zip Slip 校验与 YAML frontmatter 解析（`SkillPackageService`、`MarkdownSkillParser`）及沙盒脚本/资源运行时（`SkillScriptExecutor`）。
- **可精简点**：
  - *保持 600 行（400–500 SLOC）*：`SkillPersistenceSupport` 改为包级 Bean 直接注入 `PersonalSkillService`，删除 `SkillService` 尾部 9 个纯透传方法（-55）；合并 `PersonalSkillService` 3 处加锁+乐观锁校验、合并 `insertMarkdownVersion`/`insertPackageVersion` 与 `require/lockManageableAdminSkill`，用 `TreeMap` 可变参重写 5 个指纹方法（-130）；`SkillModels` 复用 `AccessModels` 授权 DTO 及镜像 `record`、简化 `SkillConfigurationRequestDeserializer`（-120）；合并 `MarkdownSkillParser` 与 `SkillPackageService` 重复的 YAML/BOM/必填文本校验及 `SkillScriptExecutor` 有界流读取（-95~195）。
  - *放宽 600 行（+130–180 SLOC）*：合并 `SkillPersistenceSupport` 与 `PersonalSkillService`。
- **功能不变量**：幂等键按 `(created_by, request_operation, idempotency_key)` 约束且重放须复核权限；乐观锁 `expectedVersion` 校验与 `COMPANY` 技能禁止软删；ZIP 上传 DB 失败时 `deletePackageQuietly` 补偿清理对象存储，防 Zip Slip/压缩炸弹规则不变；`SkillConfigurationRequest` 严格区分 `starter_prompt` 未传与显式 `null`/空串；日志查询复用管理边界防止跨部门访问。

### 5.6 `com.athena.mcp`（12 文件，2,776 SLOC）

- **业务逻辑**：管理员 MCP Server（Streamable HTTP / Stdio）注册、安全校验（SSRF/云元数据 IP/保留 Header/环境变量白名单）、事务外协议发现与事务内 CAS 增量对齐工具快照（`McpService`、`McpServerToolSyncSupport`、`McpConfigValidator`、`McpTransportClient`）。
- **可精简点**：
  - *保持 600 行（340–420 SLOC）*：`McpModels` 复用 `ToolModels.AdminToolResponse`、去除尾部 7 个静态委派方法并简化 87 行 `McpServerConfigDeserializer`（-110）；`McpConfigValidator` 用 Jackson `convertValue` 替代 38 行手写递归 `jsonNodeToJava`、用 2 个预编译 `Pattern` 替代 60 行手写字符循环（-90）；`McpService` 抽 `executeAdminTx` 事务模板并下沉 `verifySessionAndSuperAdmin`/`initCipher`，`McpTransportClient` 抽取 `withInitializedClient` 合并 `discover`/`callTool` 生命周期（-140~220）。
  - *放宽 600 行（+160–210 SLOC）*：合并 `McpConfigValidator` 与 `McpServerToolSyncSupport`。
- **功能不变量**：`transportClient.discover` 必须在数据库事务外执行；`alignServerToolsInTx` 对已存在 `remote_name` 保留原 `id`、`function_name`、`requires_approval` 与业务展示元信息；软删 `unregisterMcp` 原子清空密文三元组、名下工具、可见性授权并允许同名重建；HTTP 强制 HTTPS 与禁用重定向，Stdio 清空宿主环境变量并阻断 `ATHENA_*`。

### 5.7 `com.athena.llm`（19 文件，2,756 SLOC）

- **业务逻辑**：LLM 模型配置版本与压缩策略治理、活跃引用行锁保护与凭据加解密隔离（`ModelProfileService`、`LlmModelValidator`），以及基于 OpenAI Java SDK 的双超时/实时取消流式客户端与 `jtokkit` Token 计数（`OpenAiStreamingClient`、`OpenAiStreamSupport`）。
- **可精简点**：
  - *保持 600 行（305–385 SLOC）*：`LlmModels.ModelProfileUpdatePatch` 用 `Set<String> presentFields` 替代 19 个 `hasXxx` 布尔位、用聚合 `record` 替代 19 位置参数传递链并移除 4 个尾部转发方法（-170~210）；`ModelProfileService` 下沉 `requireSuperAdmin`/`initCipher` 并合并两处活跃引用保护（-75）；`OpenAiStreamingClient` 合并 `checkAbortState`/`checkFinalAbortState`、精简 `ChatCompletionRequest` 4 级重载与 `OpenAiStreamSupport` 3 处超时计算（-60~100）。
  - *放宽 600 行（+160–220 SLOC）*：合并 3 个支持与校验协作者类。
- **功能不变量**：`ModelSnapshot` 与 `/api/v1/models` 绝不返回 `api_key` 或密文，`RuntimeModelProfile.toString()` 脱敏，PATCH 未传或传 `null` 保留原密文；默认模型、压缩策略、子智能体活跃引用保护及既有 404/422 错误码差异保持不变；流式客户端关闭重定向、`maxRetries(0)`、双超时与取消轮询中止机制不变。

### 5.8 `com.athena.org`（16 文件，2,234 SLOC）

- **业务逻辑**：部门树物化路径与用户角色/管辖范围管理（`OrgService`、`OrgQuerySupport`）、飞书 OAuth2 与通讯录拓扑同步及离职联动吊销会话（`FeishuClient`、`FeishuDirectorySyncSupport`）及非生产 Mock 组织预置（`MockOrgSeeder`）。
- **可精简点**：
  - *保持 600 行（150–190 SLOC）*：`FeishuClient` 抽取通用分页器合并部门/成员分页循环（-35）并合并 3 对对称 GET/POST 执行与 token 重试方法（-55）；`OrgController` 收口 `no-store` 响应（-15）；`FeishuDirectorySyncSupport` 复用 `normalizeOptionalEmail` 与 `firstNonNull`（-45~85）。
  - *放宽 600 行（+130–160 SLOC）*：将 `OrgQuerySupport`、`FeishuDirectorySyncSupport` 合并入 `OrgService`。
- **功能不变量**：部门树物化路径更新与离职同步自动吊销用户会话、管理范围权限校验语义不变；`MockOrgSeeder` 仅在非生产配置生效。

### 5.9 `com.athena.config`（40 文件，2,196 SLOC）

- **业务逻辑**：全局配置属性绑定（`AthenaProperties`、22 个 `properties/*`）、生产安全护栏、共享 OkHttp/Jackson/MyBatis-Plus/Qdrant/Redis Stream 基础设施装配。
- **可精简点**：
  - *保持 600 行（320–360 SLOC）*：为子配置类直接标注 `@ConfigurationProperties(prefix = "athena.xxx")` + `@ConfigurationPropertiesScan`，删除全透传的 `AthenaPropertiesConfig`（116 SLOC）并收缩 `AthenaProperties` 嵌套 getter/setter（-240~260）；`RedisStreamConfig` 改用 Lettuce `RedisURI.create` 替代手写 URI 解析（-45~55）；移除未使用的 `JsonbListTypeHandler` 并合并单方法配置类（-35~45）。
  - *构造器绑定 `record` 扩展（+750–820 SLOC）*：生产代码对 22 个 `*Properties` 的 setter 调用数为 0，改为 Spring Boot 3 构造器绑定 `record` 可额外净减 750–820 SLOC（需同步适配 71 个测试文件中的配置构造写法）。
- **功能不变量**：全部 `athena.*` YAML/环境变量前缀绑定语义、默认值与生产安全启动护栏校验不变。

### 5.10 `com.athena.memory`（9 文件，1,934 SLOC）

- **业务逻辑**：个人/项目长期记忆 CRUD、配额/去重、事务后异步单线程 Qdrant 向量与 BM25 索引同步（带 epoch 防乱序）、混合检索 + PostgreSQL 降级自愈、孤儿向量对账及提示词预算组装（`MemoryService`、`MemoryIndexService`、`MemorySearchSupport`、`MemoryQuerySupport`、`MemoryPromptBuilder`、`MemoryQdrantClient`）。
- **可精简点**：
  - *保持 600 行（180–220 SLOC）*：删除恒为 `true` 的 `MemoryIndexService.isAvailable()` 引发的不可达死分支与未用 `getProjectEpoch()`（-20）；收敛 `MemoryService` 5 组仅差 `evalTrialId` 的透传重载（-55）；合并 `MemoryQuerySupport` 3 处重复查询条件构造（-35）；合并 `MemoryQdrantClient` 3 处删除与 9 处过滤条件拼装（-35）；合并 `MemoryPromptBuilder` 常驻/召回格式化循环（-35~75）。
  - *放宽 600 行（+120–150 SLOC）*：将 `MemoryQuerySupport`、`MemorySearchSupport`、`MemoryPromptBuilder` 合并入 `MemoryService`。
- **功能不变量**：异步索引单线程序列化与 `epoch` 防乱序覆盖不变；Qdrant 不可用时降级 PostgreSQL 检索与自愈对账、个人/项目配额与 `eval_trial_id` 隔离回收不变。

### 5.11 `com.athena.sandbox`（7 文件，1,425 SLOC）

- **业务逻辑**：本地子进程（`LocalProcessSandboxClient`）与远程隔离沙盒网关（`RemoteHttpSandboxClient`）切换路由、会话输入文件装载与产物回收落库（`SandboxToolExecutor`、`SandboxWorkspaceService`、`DelegatingSandboxExecutionClient`）。
- **可精简点**：
  - *保持 600 行（125–155 SLOC）*：合并 `LocalProcessSandboxClient` 与 `SandboxWorkspaceService` 中逐字相同的 `dedupeFilename`/`sanitizeFlatFilename`（-28）；合并 3 处重复超时解析（-22）；复用 `SandboxModels.mergeInputFileIds` 与 `CommonUtils`、精简手写 `toMap()` 及冗余 `Objects.requireNonNull`（-75~105）。
  - *放宽 600 行（+45–70 SLOC）*：合并 `DelegatingSandboxExecutionClient` 或 `SandboxToolExecutor`/`SandboxWorkspaceService`。
- **功能不变量**：本地/远程路由切换、输入文件装载与产物回传落库限制、执行超时与产物大小上限不变。

### 5.12 `com.athena.auth`（9 文件，1,333 SLOC）

- **业务逻辑**：本地 Argon2 密码登录、飞书 OAuth2 SSO、Mock 登录、高熵 Session 签发与滑动续期、Redis Lua 限流与一次性 state 防重放、离线超管引导与提权（`AuthController`、`AuthService`、`AuthInputNormalizer`、`AuthSessionPortAdapter`、`LoginRateLimiter`、`OAuthStateStore`）。
- **可精简点**：
  - *保持 600 行（130–165 SLOC）*：`AuthController` 合并 `buildSessionCookie`/`clearSessionCookie` 与 `no-store` 响应头（-40）；`AuthInputNormalizer` 合并邮箱归一化、飞书字段赋值并复用 `CommonUtils.containsControlChar`（-36）；合并两处 32 字节随机 Token 生成、`AuthService`/`AuthSessionPortAdapter` 重复会话查询及 `LoginRateLimiter`/`OAuthStateStore` Redis 降级样板（-55~90）。
  - *放宽 600 行（+55–75 SLOC）*：将 `AuthInputNormalizer` 与 `AuthSessionPortAdapter` 合并入 `AuthService`。
- **功能不变量**：Argon2 校验、Session Cookie 安全属性（`HttpOnly`/`SameSite`/`no-store`）、Lua 限流与 OAuth `state` 一次性消费防重放语义不变。

### 5.13 `com.athena.file`（8 文件，1,306 SLOC）

- **业务逻辑**：会话上传文件与工具产物的幂等存储、配额与孤儿清理、多维安全校验（MIME/魔数/Office ZIP/UTF-8）、流式下载、安全图片预览及按 UTF-8 字符边界分段读文本（`SessionFileService`、`SessionFileValidator`）。
- **可精简点**：
  - *保持 600 行（100–130 SLOC）*：合并上传与产物 2 套存储+事务发布+孤儿清理链路（-60）、删除 `buildBaseEntity` 8 行无效 `set(null)`；`SessionFileValidator` 改流式 ZIP 校验移除落临时文件逻辑并复用 `CommonUtils`/`ArchivePaths`（-32~62）。
  - *放宽 600 行（+35–45 SLOC）*：合并 `SessionFileValidator` 入 `SessionFileService`。
- **功能不变量**：MIME/魔数/Office ZIP/UTF-8 校验门禁、配额统计、幂等去重、DB 回滚孤儿清理与流式字节范围读取不变。

### 5.14 `com.athena.subagent`（7 文件，1,186 SLOC）

- **业务逻辑**：自定义子智能体 CRUD/乐观锁/三层可见性治理及受控可选工具目录（`SubagentService`、`SubagentValidator`、`SubagentMapper`）。
- **可精简点**：
  - *保持 600 行（250–275 SLOC）*：`SubagentMapper` 2 个只读投影类改 `record`（-75）；`SubagentValidator` `BUILTIN_AVAILABLE_TOOLS` 改静态工厂（-60）、合并 3 个文本校验与 2 个数值范围校验并复用 `CommonUtils.containsControlChar`（-53）；`SubagentService` 删除 `createSubagent` 冗余二次鉴权、合并加锁/无锁加载并复用公共可见性治理（-62~87）。
  - *放宽 600 行（+40–50 SLOC）*：合并 `SubagentValidator` 入 `SubagentService`。
- **功能不变量**：三层可见性治理、乐观锁校验、禁用工具列表与模型/MCP 引用约束不变。

### 5.15 `com.athena.access`（10 文件，1,042 SLOC）

- **业务逻辑**：统一三层可见性权限引擎与显式 ACL 授权中心（`AccessPolicyService`、`AccessPolicyEvaluator`、`VisibilityConfigValidator`、`ScopedResourceSupport`）。
- **可精简点**：
  - *保持 600 行（55–75 SLOC）*：清理 `ScopedResourceSupport` 中 4 个零生产调用方法与 `accessTarget` 空壳封装（-45）；合并 `AccessPolicyService` 3 处活跃部门批量查询与单/批量授权读取（-20）；补齐跨模块可见性同步/过滤公共方法（约 +30）以承载 `skill`/`mcp`/`subagent`/`knowledge` 去重。
  - *放宽 600 行（+45–60 SLOC）*：合并 `VisibilityConfigValidator` 与 `AccessPolicyEvaluator` 入 `AccessPolicyService`。
- **功能不变量**：`PRIVATE`/`DEPARTMENT`/`COMPANY` 三层可见性判定与部门/用户显式授权边界不变。

### 5.16–5.26 基础与支撑模块（11 个模块 + 根入口，合计 5,771 SLOC）

以下模块均为独立高内聚基础组件，单文件均在 600 行以下，精简无需放宽行数门禁：

- **`com.athena.message`（14 文件，926 SLOC，可减 70–90 SLOC）**
  - *业务逻辑*：对话与执行消息实体、多态 `MessagePart` 投影与咨询锁原子序号写入（`ExecutionMessageWriter`、`MessageModels`）。
  - *精简点与不变量*：清理 `ExecutionMessageWriter` 中 3 个冗余 `String role` 重载（1 个全仓 0 调用、2 个仅 1 处传字面量 `"assistant"`）与无效判空，合并 `MessageModels` 重复遍历；保持会话内消息 `seq` 咨询锁单调递增与序列化协议不变。
- **`com.athena.security`（12 文件，851 SLOC，可减 80–105 SLOC）**
  - *业务逻辑*：同源校验、鉴权预检、上传限流过滤与 AES-256-GCM/Argon2 加解密（`UploadAdmissionFilter`、`AuthPrecheckFilter`、`SecretCipher`）。
  - *精简点与不变量*：`UploadAdmissionFilter` 改规则表消去 5 个单次调用私有匹配方法，合并 JSON 错误写出、异常链查找、503 异常处理与 `SecretCipher.initCipher`；保持同源防护、上传配额门禁与加密算法兼容不变。
- **`com.athena.preference`（10 文件，584 SLOC，可减 105–125 SLOC）**
  - *业务逻辑*：个人工作偏好接口与底层记忆实体/Mapper（`PreferenceService`、`PreferenceModels`）。
  - *精简点与不变量*：删除 `PreferenceService` 中 0 生产调用的历史遗留偏好上下文拼接链路（`getPreferenceContext`、`buildPreferencePromptContext`、`selectMemoryLines`、`estimateTokens`、`toMemoryResponse`、`PreferenceContext` 及旧 5 参数 `UserMemoryResponse` 构造器，约 -100 SLOC）与重复 `hasForbiddenControlChar`；保持个人工作偏好读写接口不变。
- **`com.athena.session`（6 文件，560 SLOC，可减 55–70 SLOC）**
  - *业务逻辑*：会话目录 CRUD 与活跃 Run 冲突约束（`SessionService`、`SessionModels`）。
  - *精简点与不变量*：`SessionUpdateRequest` 改 `record` + `Optional`（-28），合并 3 处 ID 归一化与活跃 Run 计数 SQL；保持会话状态与活跃 Run 删改阻断契约不变。
- **`com.athena.common`（17 文件，559 SLOC，可减 38–48 SLOC）**
  - *业务逻辑*：跨模块纯工具与端口抽象（`PromptBoundarySanitizer`、`Hashes`、`ArchivePaths`）。
  - *精简点与不变量*：`wrapTag` 委托 `sanitizeTagContent`、正则替换改 `replaceAll`、`Hashes` 提取 `sha256()`、`ArchivePaths` 复用 `CommonUtils`；保持零外部业务依赖与提示词隔离边界不变。
- **`com.athena.project`（6 文件，514 SLOC，可减 85–100 SLOC）**
  - *业务逻辑*：项目管理、指令更新与软删解绑事件发布（`ProjectService`、`ProjectModels`）。
  - *精简点与不变量*：`ProjectUpdateRequest` 改 `record` + `Optional`（-46），合并 3 个文本归一化方法（`normalizeName`/`Description`/`Instructions`）；保持软删解绑与审计语义不变。
- **`com.athena.systemprompt`（8 文件，482 SLOC，可减 55–70 SLOC）**
  - *业务逻辑*：主/压缩系统提示词不可变版本管理与恢复（`SystemPromptService`）。
  - *精简点与不变量*：合并 `save`/`restore` 重复 CAS 锁验逻辑并复用公共超管会话复核；保持不可变版本链与超管权限边界不变。
- **`com.athena.maintenance`（3 文件，447 SLOC，可减 135–155 SLOC）**
  - *业务逻辑*：后台过期数据清理与会话 14 张子表级联硬删（`DatabaseMaintenanceMapper`、`DatabaseMaintenanceScheduler`）。
  - *精简点与不变量*：`DatabaseMaintenanceMapper` 17 个同构级联删除/置空方法收口为 3 个由内部表名白名单枚举驱动的方法（-120~135），调度器复用 `PollingSchedulerSupport`（-15~20）；保持白名单硬编码防 SQL 注入与 14 张子表级联清理顺序不变。
- **`com.athena.cli`（1 文件，405 SLOC，可减 75–95 SLOC）**
  - *业务逻辑*：5 个离线运维子命令入口（`OpsCliRunner`）。
  - *精简点与不变量*：移除 `runFileMaintenance` 中无效的 `pendingDeletes` 二次缓冲（底层逐条执行单键 MinIO 删除），统一参数校验抛 `IllegalArgumentException`，前缀列表复用 `ObjectStorageService.ALLOWED_PREFIXES`；保持 5 个子命令参数与退出码语义不变。
- **`com.athena.storage`（1 文件，282 SLOC，可减 55–75 SLOC）**
  - *业务逻辑*：MinIO 封装与路径前缀安全门禁（`ObjectStorageService`）。
  - *精简点与不变量*：抽取 7 个操作共享的校验/初始化/异常映射模板，内联一次性 `ResolvedConfig`（若将仅测试调用的 `stat` 迁移至测试支撑可再减约 18 SLOC）；保持允许前缀门禁与路径穿越拦截不变。
- **`com.athena.web` + `AthenaApplication`（4 文件，161 SLOC，可减 13–20 SLOC）**
  - *业务逻辑*：全局异常脱敏（`GlobalExceptionHandler`）与 Web/CLI 启动引导切换（`AthenaApplication`）。
  - *精简点与不变量*：简化 `GlobalExceptionHandler` 流式处理与 `AthenaApplication` 参数拼接；保持错误码脱敏与 CLI 模式不启动 Web 容器行为不变。

---

## 六、分批实施路线图与前提说明

1. **第一批：低测试改造成本的高净收益精简（约 3,000–3,800 SLOC）**
   - *内容*：落地第四章 6 项跨模块公共杠杆；`run` 模块 10 个 Bean `@Nullable` 单构造化、压缩 v2 去重、Mapper `@ResultMap` 与跨类复制收口；`maintenance` 17 个级联 Mapper 方法收口；`subagent`/`knowledge` 只读投影转 `record`；`eval` 会话导入强类型直构与导出 Text Blocks；`preference` 零生产调用遗留链路清理。
   - *门禁与测试影响*：保持现有 Checkstyle 600 行与 ArchUnit 门禁不变，仅需极少量构造器调用适配。
2. **第二批：配置与 PATCH DTO 现代 Java 改造（约 1,050–1,200 SLOC）**
   - *内容*：移除 `AthenaPropertiesConfig` 并使用 `@ConfigurationPropertiesScan` 直接绑定 22 个构造器绑定 `record` 配置类；`SessionUpdateRequest` 与 `ProjectUpdateRequest` 改用 `Optional` `record`。
   - *门禁与测试影响*：需同步更新 71 个测试文件中对 `*Properties` setter 的调用。
3. **第三批：合并因 600 行限制拆分的协作者类（约 2,700–3,370 SLOC）**
   - *内容*：合并 `run`（15 个）、`eval`（3 个）、`knowledge`（4 个）、`llm`（3 个）、`memory`（3 个）及其他模块中因单文件长度限制强行拆出的 `*Support` / `*Validator` / `*Projector` 类至宿主类。
   - *门禁与测试影响*：实施前需将 `backend/config/checkstyle/checkstyle.xml` 中的 `FileLength max` 从 600 放宽至 1,000–1,200 行，并同步调整指向内部协作者类的测试。
