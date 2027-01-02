> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 后端代码精简详细实施方案

- **基准设计文档**：[backend-code-simplification-analysis.md](file:///Users/xqy/Documents/code/athena/docs/backend-code-simplification-analysis.md)
- **代码基线**：提交 `4a96707b`（428 个主代码文件 / 62,736 SLOC，纯注释行 2,917 行；在原始基线 437 文件 / 63,658 SLOC 基础上已完成第一轮 -922 SLOC 精简）
- **目标范围**：`backend/src/main/java/com/athena/*` 全量 26 个顶层模块及应用入口 [AthenaApplication.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/AthenaApplication.java)
- **目标档位**：
  - 方案一（保持 `FileLength <= 600` 门禁，不动 `config/properties/*`）：预计净减 6,571–8,273 SLOC；
  - 方案二（保持 `FileLength <= 600` 门禁，22 个 `*Properties` 转构造器绑定 `record`）：预计净减 7,321–9,093 SLOC；
  - 方案三（放宽 `FileLength` 门禁并合并强行拆分的协作者类，叠加方案二）：预计净减 10,021–12,463 SLOC。

---

## 1. 实施总览、基线约束与门禁标准

### 1.1 硬性约束

1. **语言与依赖**：保持纯 Java 21 编写，不引入 Lombok。
2. **禁止反射**：禁止使用 `Class.getEnumConstants()`、运行时类名反射检查、反射代理或反射字段注入。
3. **枚举不变**：保留全库 54 个 `*Enum` 类既有实现。
4. **注释完整**：保留全部既有代码注释，仅在整体删除零调用死方法或冗余文件时一并移除其自身注释。
5. **契约与安全不变**：保持全部 REST API 契约（含 Jackson `SNAKE_CASE` 命名与 PATCH 三态语义）、错误码、并发控制（行锁、`execution_epoch`、事务边界与 `afterCommit` 时机）、权限边界及安全校验规则（SSRF、云元数据 IP、Zip Slip、压缩炸弹、MCP 身份防伪造绑定）。
6. **静态门禁**：
   - Checkstyle（[checkstyle.xml](file:///Users/xqy/Documents/code/athena/backend/config/checkstyle/checkstyle.xml)）：阶段一与阶段二维持 `FileLength <= 600`，全阶段维持 `MethodLength <= 100`、`CyclomaticComplexity <= 15`、`NestedIfDepth <= 3`、`NestedForDepth <= 2`、`NestedTryDepth <= 2`、`UnusedImports`、`RedundantImport`。
   - 架构门禁（[ArchitectureGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java)）：零新增顶层包循环依赖边。
   - 测试策略门禁（[TestStrategyGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/TestStrategyGuardrailTest.java)）：禁用 Mock 框架，全部测试使用真实 PostgreSQL、Redis 与本地测试服务执行集成测试。

### 1.2 既有测试基线

当前基线全量 628 个测试用例如下（连接本地 PostgreSQL 18.6 与 Redis 运行）：620 通过、2 跳过、6 项既有失败（来源于 `HEAD` 之前的基线提交 `2033e9ae`：`SessionPurgeServiceTest` 外键约束、`RunContextAssemblerTest` 缺少 `execution_epoch` 列及压缩桩响应触发重试、`MidRunContextCompactorTest` L272）。各阶段回归以“除上述 6 项既有失败外零新增失败”作为通过标准。

### 1.3 三阶段路线总览

| 阶段 | 核心内容 | 预计净减 SLOC | 门禁要求 | 测试改造范围 | 前置条件 |
| :--- | :--- | ---: | :--- | :--- | :--- |
| 阶段一 | 6 项跨模块公共杠杆落地；26 个模块保持 600 行门禁下的无损精简（含首批高收益核心项 3,000–3,800 SLOC） | 6,571–8,273 | `FileLength <= 600`，零新增包环路 | 仅少量构造器或内部投影签名适配 | 无 |
| 阶段二 | 22 个 `*Properties` 转构造器绑定 `record` 并移除 `AthenaPropertiesConfig`；`SessionUpdateRequest` / `ProjectUpdateRequest` 改 `Optional` `record` | 1,050–1,200（`properties` 占 750–820） | `FileLength <= 600`，零新增包环路 | 同步更新 71 个测试文件中的 `*Properties` setter 调用 | 阶段一验收合并 |
| 阶段三 | 放宽 `FileLength` 门禁至 1,200 行，合并因单文件行数限制拆分的 `*Support` / `*Validator` / `*Projector` 类至宿主类 | 2,700–3,370 | `FileLength <= 1,200`，其余 Checkstyle 与架构门禁不变 | 调整直接引用内部协作者类的测试 | 阶段二验收合并，修改 [checkstyle.xml](file:///Users/xqy/Documents/code/athena/backend/config/checkstyle/checkstyle.xml) |

---

## 2. 阶段一：跨模块公共杠杆与保持 600 行门禁的无损精简

阶段一严格按照顶层包依赖 DAG 自底向上推进：先落地基础层公共工具与横切组件（`common`、`security`、`auth`、`access`），再实施各业务模块内部精简，最后清理冗余转发与过渡重载。

### 任务 1.1：跨模块 6 项公共杠杆落地

#### 1.1.1 公共纯函数收口（预计 -90+ SLOC）

| 变更项 | 目标位置 | 变更内容 | 调用方替换范围 |
| :--- | :--- | :--- | :--- |
| 空白字符串裁剪 | [CommonUtils.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/common/CommonUtils.java) | 新增 `trimToNull(String)` | 替换各模块私有 `trimToNull` |
| 事务提交后回调 | [CommonUtils.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/common/CommonUtils.java) | 新增 `runAfterCommit(Runnable)`（封装 `TransactionSynchronizationManager` 活跃事务判断与降级直跑） | `run` 模块 3 处 + `memory` 模块 1 处 |
| 控制字符扫描 | [CommonUtils.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/common/CommonUtils.java) | 复用既有 `containsControlChar` | `ToolGovernanceService`、`ToolModels`、`SubagentValidator`、`AuthInputNormalizer`、`PreferenceModels`、`KnowledgeService`、`ArchivePaths` |
| 加密器初始化 | [SecretCipher.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/security/crypto/SecretCipher.java) | 抽取公共 `initCipher(...)`（校验环境变量密钥与失败映射） | `mcp` 与 `llm` 两处重复初始化 |
| 安全随机 Token 与邮箱归一化 | `auth` / `org` 公共辅助 | 抽取 32 字节安全随机 Token 生成与 `normalizeOptionalEmail(String)` | `auth` 2 处 Token 生成；`org` 与 `auth` 邮箱归一化 |

#### 1.1.2 严格 `JsonNode` PATCH 解析工具（预计 -100+ SLOC）

- **目标位置**：在 `com.athena.common` 新增 `StrictJsonNodes` 工具类。
- **变更内容**：提供允许键白名单校验、禁止未知键报错、必填/可选标量强类型读取与字符串列表读取方法（不借助反射）。
- **替换范围**：替换 [ToolModels.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/model/ToolModels.java) 中的 `ToolMetadataPatch`、[McpModels.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/mcp/model/McpModels.java) 中的 `McpServerPatchRequest` 及 [LlmModelValidator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/model/LlmModelValidator.java) 中的 `parseUpdatePatch` 手写解析样板。

#### 1.1.3 实时超管会话与角色复核组件（预计 -130 SLOC）

- **目标位置**：在 `com.athena.auth.service` 新增 `SuperAdminSessionVerifier`（置于 `auth` 模块以复用 `AuthSessionMapper` 与 `UserMapper`，避免引入 `security -> auth` 循环依赖）。
- **变更内容**：封装“活跃会话有效性校验 + 数据库实时查询用户存在性、启用状态与 `SUPER_ADMIN` 角色复核”单入口方法。
- **替换范围**：消除 `ToolGovernanceService`、`McpServerToolSyncSupport`、`ModelProfileService`、`SystemPromptService` 四处各自注入 `AuthSessionMapper` 与 `UserMapper` 的重复校验代码。

#### 1.1.4 统一资源可见性治理骨架（跨模块净减 160–220 SLOC）

- **目标位置**：[ScopedResourceSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/access/service/ScopedResourceSupport.java)、[AccessPolicyService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/access/service/AccessPolicyService.java)。
- **变更内容**：
  1. 清理 `ScopedResourceSupport` 中 4 个零生产调用方法及 `accessTarget` 空壳封装（-45 SLOC）。
  2. 合并 `AccessPolicyService` 3 处活跃部门批量查询与单/批量授权读取（-20 SLOC）。
  3. 补齐公共方法：`toDomainGrants`、`filterManageable`、`resolveUpdatedVisibility`、`syncResourceGrants`（约 +30 SLOC）。
- **替换范围**：`skill`、`mcp`、`subagent`、`knowledge` 4 个模块移除各自重复的可见性转换、过滤、授权同步方法，并移除 `create*` 中调用 `resolveAndValidateVisibility` 后的冗余 `canCreateResource` 校验；`SkillModels` 复用 [AccessModels.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/access/model/AccessModels.java) 的授权 DTO。

#### 1.1.5 其余跨模块基础改造（纳入第一批高收益范围）

- **Spring Boot 3 可选依赖单构造化（`@Nullable`，-210 至 -235 SLOC）**：`run` 模块 10 个核心 Bean 移除 `ObjectProvider<T>` 生产构造器与测试直传构造器双构造样板，统一改为单一构造器 + `@Nullable` 参数。
- **MyBatis 只读投影转 Java `record`（-135 SLOC）**：`SubagentMapper` 内部 `EnabledMcpServerRow`、`McpToolRow`（-75 SLOC）及 `KnowledgeChunkMapper.ChunkProjection`（-60 SLOC）转为 `record`。

---

### 任务 1.2：`com.athena.run` 模块精简（-1,500 至 -1,850 SLOC）

- **范围**：`backend/src/main/java/com/athena/run/*`（69 文件，当前 15,379 SLOC）。
- **变更内容**：
  1. **10 个 Bean 双构造改 `@Nullable` 单构造**（-210 至 -235 SLOC）：`RunStreamEpochRegistry`、`RunStreamService`、`RunEventPublisher`、`RunContextSnapshotStore`、`RunService`、`SessionHistoryRecallService`、`ToolRoundCoordinator`、`SubagentRunCoordinator`、`RunWorkerScheduler`、`RunContextAssembler`。
  2. **上下文压缩 v2 跨轮与 Run 内去重**（-190 至 -240 SLOC）：抽取公共压缩工具/基类，合并 `RunContextCompressionSupport` 与 `MidRunContextCompactor` 中重复的 4 级长度守卫、分块渲染、L0 折叠与 JSON 反序列化逻辑。
  3. **结构化表格与主数组检测抽取**（-80 至 -100 SLOC）：抽取 [ToolOutputIngressSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ToolOutputIngressSupport.java) 与 `VerbatimSpanVerifier` 重复的 JSON 主数组及 Markdown/CSV/TSV 表格检测逻辑。
  4. **死代码清理**（-65 至 -85 SLOC）：移除 `SubagentRunCoordinator` 中零调用的旧单阶段派发方法 `dispatchSubRunsAndSuspendParent`。
  5. **Mapper 精简**（-170 至 -210 SLOC）：`SessionContextEpisodeMapper` 与 `SessionContextLedgerMapper` 使用 `@ResultMap` 复用重复 `@Results`（-60 SLOC）；`RunMapper` 合并 `markWaiting*` SQL 并改用 Java Text Blocks（-110 至 -150 SLOC）。
  6. **10 组跨类复制逻辑收口**（-250 至 -280 SLOC）：收口 `isRunOrParentCancelled`、`cancelToolCalls`、`runAfterCommit`、`extractCallArguments`、切片分页等重复实现。
  7. **SSE 重放与模型样板收敛**（-420 至 -530 SLOC）：`RunStreamReplaySupport` 合并对账与流解析重复（-65 至 -80）；固定负载 `LinkedHashMap` 改用 `record` 或 `Map.of`（-140 至 -180）；清理冗余重载/转发与 `RunModels` 状态别名（-170 至 -210）；`RunEntity` 提取 `isSubagent()` / `effectiveEpoch()`（-45 至 -60）。
- **功能不变量与接口兼容**：
  - 同一会话至多 1 条活跃主 Run；`RunWorkerScheduler` 仅抢占 `origin='user'` 主 Run。
  - `run_events.sequence` 严格单调递增，Redis Stream 通知在事务 `afterCommit` 后触发。
  - 参考上下文严格隔离在 `<reference_context>` 标签内；压缩 LLM 调用在事务外执行且输出须经 `VerbatimSpanVerifier` 核验。
  - 保持 `eval` 模块依赖的 20 个 `com.athena.run` 类及签名（如 `RunService.createEvalRun`、`RunExecutor`）兼容。

---

### 任务 1.3：`com.athena.eval` 模块精简（-735 至 -1,005 SLOC）

- **范围**：`backend/src/main/java/com/athena/eval/*`（51 文件，当前 7,785 SLOC）。完整保留 `EvalSessionImportService`、`EvalPiiRedactor`、`EvalReportService`、`EvalReportExportSupport` 与 `EvalRunService.submitHumanReview`（约 1,380 SLOC，当前仅被测试或内部支撑类引用）。
- **变更内容**：
  1. **会话导入强类型直构**（-140 至 -190 SLOC）：`EvalSessionImportService` 去除先构造 `LinkedHashMap` 再 `convertValue` 转强类型模型的往返，并复用 `MessageModels.extractText`、`EvalDatasetService.ensureCaseKeyUnique` 与 `buildDraftEntity`。
  2. **请求 DTO 与证据工厂合并**（-150 至 -200 SLOC）：`EvalModels` 合并 11 字段完全一致的 `CaseCreateRequest` / `CaseUpdateRequest`，精简 `GraderEvidence` 8 个全 null 工厂与 `EvalRunModels` 旧构造器。
  3. **报告导出改用 Text Blocks**（-90 至 -120 SLOC）：`EvalReportExportSupport` 的 JUnit XML 与 Markdown 字符串拼接改为 Java Text Blocks。
  4. **统计累加、失败回写与抢占 SQL 合并**（-350 至 -490 SLOC）：合并 `EvalReportService` 的 `DailyAccumulator` / `DatasetAccumulator`、两处 `loadVersionCaseMap` 与 `round4`；合并 `EvalTrialContextSupport` 3 处失败回写；合并 `EvalTrialMapper` 同构抢占 SQL；消除 `EvalTrialRunner` 重复 19 参数构造器。
- **功能不变量**：管理端接口仅允许 `SUPER_ADMIN`；发布版本生成不可变 `eval_version_cases` 与 canonical SHA-256，导入导出保持 `schema_version="1.0"` 与按 `case_key` 幂等 upsert；Trial 抑制实时 SSE、使用 `SessionOrigin.EVAL`、独立克隆附件并在结束及补偿阶段回收未终态记录与 Trial 记忆；工具默认 Fail-Closed（`MOCK_EXTERNAL`），沙箱自动审批校验 `computeExpectedSandboxApprovalHash`；阶段一/二双信号量隔离抢占与预算熔断语义不变；全接口 JSON 维持 `SNAKE_CASE`。

---

### 任务 1.4：`com.athena.knowledge` 模块精简（-655 至 -915 SLOC）

- **范围**：`backend/src/main/java/com/athena/knowledge/*`（46 文件，当前 7,089 SLOC）。
- **变更内容**：
  1. **文档导入与替换四路径合一**（-180 至 -240 SLOC）：合并 `KnowledgeDocumentService` 文本/文件新建与替换 4 条重复主流程，合并加锁可见性校验，删除 `KnowledgeDocumentPersistenceSupport` 重复 `enqueueIngestJob`。
  2. **清理无效赋值与投影改 `record`**（-110 至 -170 SLOC）：清理 `KnowledgeJobExecutor` 直写 SQL 前约 40 行无效 `set*` 赋值；`KnowledgeChunkMapper.ChunkProjection` 改 `record`（-60 SLOC）；合并 `KnowledgeJobMapper` / `KnowledgeSourceMapper` 重复 SQL（-50 至 -110 SLOC）。
  3. **索引构建与 HTTP 客户端收口**（-130 至 -180 SLOC）：合并 `KnowledgeIndexService` / `KnowledgeReindexService` / `KnowledgeJobExecutor` 3 处索引点构建与向量化逻辑；`RemoteOcrClient` 接入 `KnowledgeHttpSupport`；为 `EmbeddingException` / `RerankException` 抽取公共基类。
  4. **分词、解析与鉴权去重**（-190 至 -280 SLOC）：合并 `KnowledgeSearchService` 与 `TextChunker` 重复 token 计数/前缀二分；合并 `DocumentParserService` 图片重复解码；精简 10 参数 `ChunkLocator` 构造；收口 `KnowledgeService` / `KnowledgeController` 重复鉴权（接入任务 1.1.4）。
- **功能不变量**：不可读知识库返回 404，混合检索 Qdrant 召回后须二次回库校验实时 ACL 与 `active_version_id`；`Idempotency-Key` 异指纹返回 409，存在 `pending_version_id` 时拒绝替换；文件写入 MinIO 后 DB 回滚须删除孤儿对象；`FOR UPDATE SKIP LOCKED` 遵守全局与单 owner 并发上限、租约续期校验 `execution_epoch`、跨表加锁维持固定顺序；文档解析大小/页数/宏与禁止 HTTP 自动重定向规则不变；`athena.knowledge-maintenance=true` 时仅放行只读、单库检索与认证接口。

---

### 任务 1.5：治理与工具链模块精简（`tool`、`skill`、`mcp`、`llm`、`subagent`，合计约 -1,855 至 -2,260 SLOC）

| 模块 | 目标精简 SLOC | 核心变更内容 | 功能不变量 |
| :--- | ---: | :--- | :--- |
| `tool` | 560–680 | `BuiltinToolExecutor` 合并 3 个数值解析、收口 4 个记忆工具通用执行/异常包装并移除前置 Schema 已覆盖校验（-110）；`ToolRetryPolicy` 改 `record`、`ToolRetryExecutor` 内联单次尝试辅助并移除 `AttemptOutcome`（-120）；5 个 `ToolProvider` 提取子智能体校验失败模板、合并两处 `truncateHint`、`SkillToolProvider` 静态 Schema 改 `JsonSchemas.parseObject`（-100）；`ToolGovernanceService` 接入 `SuperAdminSessionVerifier` 并合并公/管分页加载，`ToolModels` 接入 `StrictJsonNodes` 与 `CommonUtils`，`ToolArgumentsValidator` 复用 `ValidationOutcome` 去掉 `ValidationResult`，精简 `McpIdentityArgumentBinder` 重复 Schema 扫描（-230~350） | 5 个 `ToolProvider` 注册顺序（10/20/30/40/50）、`MAX_SUBAGENT_DEPTH`、`FORBIDDEN_TOOL_IDS` 与 `allowedToolIds` 不变；`knowledgeBaseIds` 维持 `null`/`[]` 双态；MCP 身份字段 Schema 裁剪与 `OVERRIDE`/`REJECT` 强绑定；仅只读工具自动重试；阻断外部 `$ref` 与 `1.0 -> 1` 浮点整数规范化 |
| `skill` | 400–500 | `SkillPersistenceSupport` 改包级 Bean 注入 `PersonalSkillService`，删除 `SkillService` 尾部 9 个纯透传方法（-55）；合并 `PersonalSkillService` 3 处加锁+乐观锁校验、合并 `insertMarkdownVersion`/`insertPackageVersion` 与 `require/lockManageableAdminSkill`，用 `TreeMap` 可变参重写 5 个指纹方法（-130）；`SkillModels` 复用 `AccessModels` 授权 DTO 及镜像 `record`、简化 `SkillConfigurationRequestDeserializer`（-120）；合并 `MarkdownSkillParser` 与 `SkillPackageService` 重复 YAML/BOM/必填文本校验及 `SkillScriptExecutor` 有界流读取（-95~195） | 幂等键按 `(created_by, request_operation, idempotency_key)` 约束且重放须复核权限；乐观锁校验与 `COMPANY` 技能禁软删；ZIP 上传失败 `deletePackageQuietly` 清理对象存储；防 Zip Slip/压缩炸弹规则不变；`starter_prompt` 区分未传与显式 `null`/空串 |
| `mcp` | 340–420 | `McpModels` 复用 `ToolModels.AdminToolResponse`、去除尾部 7 个静态委派方法并简化 `McpServerConfigDeserializer`（-110）；`McpConfigValidator` 用 Jackson `convertValue` 替代递归 `jsonNodeToJava`、用 2 个预编译 `Pattern` 替代手写字符循环（-90）；`McpService` 抽 `executeAdminTx` 事务模板并接入 `SuperAdminSessionVerifier`/`SecretCipher.initCipher`，`McpTransportClient` 抽 `withInitializedClient` 合并 `discover`/`callTool` 生命周期（-140~220） | `discover` 必须在事务外执行；`alignServerToolsInTx` 对已存在 `remote_name` 保留 `id`/`function_name`/`requires_approval`；软删原子清空密文、工具、授权并允许同名重建；HTTP 强制 HTTPS 禁重定向，Stdio 清空宿主环境变量并阻断 `ATHENA_*` |
| `llm` | 305–385 | `LlmModels.ModelProfileUpdatePatch` 用 `Set<String> presentFields` 替代 19 个 `hasXxx` 布尔位、用聚合 `record` 替代 19 位置参数传递链并移除 4 个尾部转发方法（-170~210）；`ModelProfileService` 接入 `SuperAdminSessionVerifier`/`SecretCipher.initCipher` 并合并两处活跃引用保护（-75）；`OpenAiStreamingClient` 合并 `checkAbortState`/`checkFinalAbortState`、精简 `ChatCompletionRequest` 4 级重载与 `OpenAiStreamSupport` 3 处超时计算（-60~100） | `ModelSnapshot` 与 `/api/v1/models` 绝不返回 `api_key`/密文，`RuntimeModelProfile.toString()` 脱敏，PATCH 未传或传 `null` 保留原密文；默认模型/压缩策略/子智能体引用保护与 404/422 错误码差异不变；流式客户端禁重定向、`maxRetries(0)`、双超时与取消轮询不变 |
| `subagent` | 250–275 | `SubagentMapper` 2 个只读投影转 `record`（-75）；`SubagentValidator` `BUILTIN_AVAILABLE_TOOLS` 改静态工厂（-60）、合并 3 个文本校验与 2 个数值范围校验并复用 `CommonUtils`（-53）；`SubagentService` 删除 `createSubagent` 冗余二次鉴权、合并加锁/无锁加载并接入公共可见性治理（-62~87） | 三层可见性治理、乐观锁校验、禁用工具列表与模型/MCP 引用约束不变 |

---

### 任务 1.6：组织、认证、记忆、沙盒与文件模块精简（`org`、`auth`、`memory`、`sandbox`、`file`，合计约 -685 至 -860 SLOC）

| 模块 | 目标精简 SLOC | 核心变更内容 | 功能不变量 |
| :--- | ---: | :--- | :--- |
| `org` | 150–190 | `FeishuClient` 抽取通用分页器合并部门/成员分页循环（-35）、合并 3 对对称 GET/POST 执行与 token 重试方法（-55）；`OrgController` 收口 `no-store` 响应（-15）；`FeishuDirectorySyncSupport` 复用 `normalizeOptionalEmail` 与 `firstNonNull`（-45~85） | 部门树物化路径更新、离职同步自动吊销会话与管理范围校验不变；`MockOrgSeeder` 仅非生产生效 |
| `auth` | 130–165 | `AuthController` 合并 `buildSessionCookie`/`clearSessionCookie` 与 `no-store` 响应头（-40）；`AuthInputNormalizer` 合并邮箱归一化、飞书字段赋值并复用 `CommonUtils.containsControlChar`（-36）；合并两处 32 字节随机 Token 生成、`AuthService`/`AuthSessionPortAdapter` 重复会话查询及 `LoginRateLimiter`/`OAuthStateStore` Redis 降级样板（-55~90） | Argon2 校验、Session Cookie 安全属性（`HttpOnly`/`SameSite`/`no-store`）、Lua 限流与 OAuth `state` 一次性消费防重放不变 |
| `memory` | 180–220 | 删除恒为 `true` 的 `MemoryIndexService.isAvailable()` 引发的不可达死分支与未用 `getProjectEpoch()`（-20）；收敛 `MemoryService` 5 组仅差 `evalTrialId` 的透传重载（-55）；合并 `MemoryQuerySupport` 3 处查询条件构造（-35）；合并 `MemoryQdrantClient` 3 处删除与 9 处过滤条件拼装（-35）；合并 `MemoryPromptBuilder` 常驻/召回格式化循环（-35~75） | 异步索引单线程序列化与 `epoch` 防乱序覆盖不变；Qdrant 降级 PostgreSQL 检索与自愈对账、配额与 `eval_trial_id` 隔离回收不变 |
| `sandbox` | 125–155 | 合并 `LocalProcessSandboxClient` 与 `SandboxWorkspaceService` 逐字相同的 `dedupeFilename`/`sanitizeFlatFilename`（-28）；合并 3 处超时解析（-22）；复用 `SandboxModels.mergeInputFileIds` 与 `CommonUtils`、精简手写 `toMap()` 及冗余 `Objects.requireNonNull`（-75~105） | 本地/远程路由切换、输入文件装载与产物回传落库限制、执行超时与产物大小上限不变 |
| `file` | 100–130 | 合并上传与产物 2 套存储+事务发布+孤儿清理链路（-60）、删除 `buildBaseEntity` 8 行无效 `set(null)`；`SessionFileValidator` 改流式 ZIP 校验移除落临时文件逻辑并复用 `CommonUtils`/`ArchivePaths`（-32~62） | MIME/魔数/Office ZIP/UTF-8 校验门禁、配额统计、幂等去重、DB 回滚孤儿清理与流式字节范围读取不变 |

---

### 任务 1.7：基础与支撑模块精简（合计约 -1,020 至 -1,220 SLOC）

| 模块 | 目标精简 SLOC | 核心变更内容 | 功能不变量 |
| :--- | ---: | :--- | :--- |
| `config`（非 `properties`） | 320–360 | `RedisStreamConfig` 改用 Lettuce `RedisURI.create` 替代手写 URI 解析（-45~55）；移除未使用的 `JsonbListTypeHandler` 并合并单方法配置类（-35~45）；其余 `AthenaPropertiesConfig` 移除随阶段二 `record` 化同步落地（或在阶段一先以 `@ConfigurationPropertiesScan` + 类标注替代透传） | 全部 `athena.*` YAML/环境变量绑定与生产护栏不变 |
| `maintenance` | 135–155 | `DatabaseMaintenanceMapper` 17 个同构级联删除/置空方法收口为 3 个由内部硬编码表名白名单枚举驱动的方法（-120~135）；调度器复用 `PollingSchedulerSupport`（-15~20） | 白名单硬编码枚举防 SQL 注入，14 张子表级联清理顺序不变 |
| `preference` | 105–125 | 删除 `PreferenceService` 0 生产调用的遗留上下文拼接链路（`getPreferenceContext`、`buildPreferencePromptContext`、`selectMemoryLines`、`estimateTokens`、`toMemoryResponse`、`PreferenceContext` 及旧 5 参数 `UserMemoryResponse` 构造器，约 -100）；复用 `CommonUtils.containsControlChar` | 个人工作偏好读写接口契约不变 |
| `message` | 70–90 | 清理 `ExecutionMessageWriter` 中 3 个冗余 `String role` 重载（1 个 0 调用、2 个仅 1 处传 `"assistant"`）与无效判空；合并 `MessageModels` 重复遍历 | 会话内消息 `seq` 咨询锁单调递增与序列化协议不变 |
| `security` | 80–105 | `UploadAdmissionFilter` 改规则表消去 5 个单次调用私有匹配方法；合并 JSON 错误写出、异常链查找、503 异常处理与 `SecretCipher.initCipher` | 同源防护、上传配额门禁与 AES-256-GCM/Argon2 算法兼容不变 |
| `cli` | 75–95 | 移除 `runFileMaintenance` 无效 `pendingDeletes` 二次缓冲（底层逐条执行单键 MinIO 删除）；统一参数校验抛 `IllegalArgumentException`；前缀列表复用 `ObjectStorageService.ALLOWED_PREFIXES` | 5 个运维子命令参数与退出码语义不变 |
| `storage` | 55–75 | 抽取 7 个操作共享的校验+初始化+异常映射执行模板；内联一次性 `ResolvedConfig` | 允许前缀门禁与路径穿越拦截不变 |
| `systemprompt` | 55–70 | 合并 `save`/`restore` 重复 CAS 锁验逻辑并接入 `SuperAdminSessionVerifier` | 不可变版本链与超管权限边界不变 |
| `access` | 55–75 | 见任务 1.1.4（清理 `ScopedResourceSupport` 4 个零调用方法、合并活跃部门查询并补齐跨模块治理公共方法） | 三层可见性与显式授权边界不变 |
| `session` | 27–42 | 合并 3 处 ID 归一化与活跃 Run 计数 SQL（`SessionUpdateRequest` 改 `record` 归入阶段二） | 会话状态与活跃 Run 删改阻断契约不变 |
| `project` | 39–54 | 合并 3 个文本归一化方法（`ProjectUpdateRequest` 改 `record` 归入阶段二） | 软删解绑与审计语义不变 |
| `common` | 38–48 | `PromptBoundarySanitizer.wrapTag` 委托 `sanitizeTagContent`、正则替换改 `replaceAll`；`Hashes` 提取 `sha256()`；`ArchivePaths` 复用 `CommonUtils` | 零外部业务依赖与提示词隔离边界不变 |
| `web` + 根包 | 13–20 | `GlobalExceptionHandler` 流式收敛；`AthenaApplication` 参数拼接简化 | 错误码脱敏与 CLI 模式不启动 Web 容器行为不变 |

---

## 3. 阶段二：配置属性 `record` 化与 PATCH DTO 现代 Java 改造

阶段二预计额外净减 **1,050–1,200 SLOC**（保持 `FileLength <= 600` 门禁），涉及较广的测试构造写法调整，集中安排在阶段一验收合并后执行。

### 任务 2.1：22 个 `*Properties` 构造器绑定 `record` 改造与 `AthenaPropertiesConfig` 移除（-975 至 -1,125 SLOC）

1. **改造范围**（`backend/src/main/java/com/athena/config/properties/` 全部 22 个配置类）：
   - `EmbeddingProperties`、`EvalProperties`、`FeishuProperties`、`GuardrailsProperties`、`HttpClientProperties`、`KnowledgeWorkerProperties`、`LlmProperties`、`MaintenanceWorkerProperties`、`McpProperties`、`OcrProperties`、`QdrantProperties`、`RedisProperties`、`RerankProperties`、`RetryProperties`、`RunStreamProperties`、`RunWorkerProperties`、`SandboxProperties`、`SecurityProperties`、`SkillProperties`、`StorageProperties`、`ToolProperties`、`WorkersProperties`。
2. **改造方案**：
   - 将上述 22 个类转为 Java `record`，直接标注 `@ConfigurationProperties(prefix = "athena.xxx")`。
   - 在 `record` 紧凑构造器中处理 `null` 默认值填充与数值/字符串边界校验（保持与原字段默认值及 `AthenaGuardrailValidator` 完全一致）。
   - 在配置入口启用 `@ConfigurationPropertiesScan("com.athena.config.properties")`，删除全透传的 `AthenaPropertiesConfig`（116 SLOC）并收缩 `AthenaProperties` 中冗余的嵌套 getter/setter。
3. **71 个测试文件适配步骤**：
   - 生产代码对 22 个 `*Properties` 的 setter 调用数为 0；测试代码中存在跨 71 个测试文件的 setter 与无参构造调用。
   - 为测试代码提供统一默认值构造工厂或静态构建辅助（放置于 `src/test/java` 测试支撑包），按模块批量替换测试中的 `new XxxProperties()` + `setXxx(...)`，每完成一个模块测试包立即运行对应集成测试验证。

### 任务 2.2：PATCH 请求 DTO 改用 `record` + `Optional`（-74 SLOC）

- **变更对象**：
  1. `SessionUpdateRequest`（-28 SLOC）转为 `record` + `Optional<T>`。
  2. `ProjectUpdateRequest`（-46 SLOC）转为 `record` + `Optional<T>`。
- **Jackson 三态保持要求**：须保证反序列化严格区分三种输入状态：
  - 字段未传：参数为 `null`（不修改原值）；
  - 字段显式传 `null`：参数为 `Optional.empty()`（清空或执行原有 `null` 语义）；
  - 字段传非空值：参数为 `Optional.of(value)`（更新为新值）。
- **验证点**：针对 `SessionController` / `ProjectController` 的 PATCH 集成测试须覆盖上述三态场景。

---

## 4. 阶段三：门禁调整与协作者类合并

阶段三预计额外净减 **2,700–3,370 SLOC**。前置条件为阶段二验收合并且修改 Checkstyle 文件长度上限。

### 任务 3.1：Checkstyle 门禁调整

- 修改 [checkstyle.xml](file:///Users/xqy/Documents/code/athena/backend/config/checkstyle/checkstyle.xml)：将 `<module name="FileLength"><property name="max" value="600"/></module>` 调整为 `value="1200"`。
- 保留其余全部规则不变：`MethodLength <= 100`、`CyclomaticComplexity <= 15`、`NestedIfDepth <= 3`、`NestedForDepth <= 2`、`NestedTryDepth <= 2`。

### 任务 3.2：全模块协作者类合并明细表

| 模块 | 待合并协作者类 | 目标宿主类 | 预计净减 SLOC | 测试适配要点 |
| :--- | :--- | :--- | ---: | :--- |
| `run` | `RunSubmissionSupport`、`RunInteractionSupport`、`RunResponseProjector`、`RunStreamReplaySupport`、`RunStreamSnapshotSupport`、`SessionHistoryRecallSupport`、`RunContextCompressionSupport`、`RunContextTranscriptSupport`、`RunFinalizationSupport`、`RunPromptContextSupport`、`SubagentDispatchSupport`、`SubagentLifecycleSupport`、`ToolBatchExecutionSupport`、`ToolResultPersistenceSupport`、`ToolRoundSubagentSupport`（15 个） | 分别合并回 7 个宿主类：`RunService`、`RunStreamService`、`SessionHistoryRecallService`、`RunContextAssembler`、`RunExecutor`、`SubagentRunCoordinator`、`ToolRoundCoordinator` | 1,060–1,140 | 调整直接构造或引用上述 15 个内部协作者类的测试 |
| `eval` | `EvalRunSummarySupport`、`EvalTrialContextSupport`、`EvalReportExportSupport`（3 个） | `EvalRunService`、`EvalTrialRunner`、`EvalReportService` | 320–450 | 调整对应评测服务与 Trial 测试构造 |
| `knowledge` | `KnowledgeDocumentPersistenceSupport`、`KnowledgeIndexService` 等 4 组拆分协作者 | `KnowledgeDocumentService`、`KnowledgeJobExecutor`、`KnowledgeSearchService` 等 | 280–400 | 调整文档入库与索引测试 |
| `llm` | `ModelProfileSupport`、`LlmModelValidator`、`OpenAiStreamSupport`（3 个） | `ModelProfileService`、`OpenAiStreamingClient` | 160–220 | 调整模型校验与流式客户端测试 |
| `mcp` | `McpConfigValidator`、`McpServerToolSyncSupport`（2 个） | `McpService` | 160–210 | 调整 MCP 配置校验与工具同步测试 |
| `skill` | `SkillPersistenceSupport`、`MarkdownSkillParser` / 拆分协作者（2 个） | `PersonalSkillService`、`SkillService` | 130–180 | 调整技能持久化与解析测试 |
| `org` | `OrgQuerySupport`、`FeishuDirectorySyncSupport`（2 个） | `OrgService` | 130–160 | 调整组织查询与飞书同步测试 |
| `tool` | `SkillToolProjectionSupport`、`ToolSchemaNormalizer`（2 个） | `SkillToolProvider`、`ToolArgumentsValidator` | 120–160 | 调整工具 Schema 校验测试 |
| `memory` | `MemoryQuerySupport`、`MemorySearchSupport`、`MemoryPromptBuilder`（3 个） | `MemoryService` | 120–150 | 调整记忆检索与提示词组装测试 |
| `auth` | `AuthInputNormalizer`、`AuthSessionPortAdapter`（2 个） | `AuthService` | 55–75 | 调整认证输入与会话端口测试 |
| `sandbox` | `DelegatingSandboxExecutionClient` / `SandboxWorkspaceService` | `SandboxToolExecutor` | 45–70 | 调整沙盒执行与工作区测试 |
| `access` | `VisibilityConfigValidator`、`AccessPolicyEvaluator`（2 个） | `AccessPolicyService` | 45–60 | 调整权限评估与可见性校验测试 |
| `file` | `SessionFileValidator` | `SessionFileService` | 35–45 | 调整文件校验测试 |
| `subagent` | `SubagentValidator` | `SubagentService` | 40–50 | 调整子智能体校验测试 |

---

## 5. 分阶段验证流程、命令清单与量化验收标准

每个原子变更集提交前均须依次通过以下 4 级验证（全部命令在工作区根目录执行或按前缀切换至 `backend/`）：

### 5.1 静态编译与 Checkstyle 门禁

```bash
cd backend && mvn -o test-compile checkstyle:check
```

验收标准：退出码为 0，0 个 Checkstyle 违规。

### 5.2 架构与测试策略门禁

```bash
cd backend && mvn -o test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest
```

验收标准：2/2 通过，0 个新增顶层包循环依赖边，0 个 Mock 框架依赖。

### 5.3 模块定向集成测试

按改动模块运行对应测试集，例如：

```bash
# 阶段一核心模块定向验证示例
cd backend && mvn -o test -Dtest="*Run*Test,*Context*Test,*Eval*Test"
cd backend && mvn -o test -Dtest="*Knowledge*Test,*Tool*Test,*Skill*Test,*Mcp*Test,*Llm*Test,*Subagent*Test"
cd backend && mvn -o test -Dtest="*Org*Test,*Auth*Test,*Memory*Test,*Sandbox*Test,*File*Test,*Access*Test,*Maintenance*Test,*Preference*Test,*Session*Test,*Project*Test,*SystemPrompt*Test"
```

### 5.4 全量集成测试与代码指标复核

1. **全量集成测试**（须连接本地 PostgreSQL 与 Redis）：
   ```bash
   cd backend && mvn -o test
   ```
   验收标准：除第 1.2 节记录的 6 项基线既有失败外，零新增测试失败或跳过。
2. **SLOC 与纯注释行复核**：统计 `backend/src/main/java/com/athena` 总非空代码行与纯注释行，核验净减行数符合阶段目标且既有有效注释零误删。

---

## 6. 风险控制、提交粒度与回滚策略

### 6.1 高风险点与对策

| 风险项 | 影响范围 | 对策 |
| :--- | :--- | :--- |
| Jackson `record` + `Optional` 三态反序列化退化 | `SessionUpdateRequest`、`ProjectUpdateRequest` | 使用 Jackson `Jdk8Module` 验证“未传为 `null`、显式 `null` 为 `Optional.empty()`、非空为 `Optional.of(...)`”，补充三态 PATCH 集成测试 |
| `@Nullable` 单构造器多 Bean 注入冲突 | `run` 模块 10 个核心 Bean | 改造后立即启动完整 Spring 上下文集成测试，确认无 `NoSuchBeanDefinitionException` 或 `NoUniqueBeanDefinitionException` |
| MyBatis `record` 构造器映射失败 | `SubagentMapper`、`KnowledgeChunkMapper` | 在 `@Results` / XML 映射中核对构造器参数顺序与 `@Arg` 注解（或全参构造匹配列顺序），通过真实数据库查询集成测试验证 |
| `@ConfigurationProperties` `record` 绑定默认值丢失 | `config/properties/*` 22 个配置类 | 在每个 `record` 紧凑构造器显式处理 `null` 默认值，并运行 `AthenaGuardrailValidator` 与全量配置绑定测试 |
| `afterCommit` 与 `execution_epoch` 时序错位 | `run`、`memory`、`knowledge` | 抽取 `CommonUtils.runAfterCommit` 时保持原事务同步语义（无活跃事务时立即执行，有事务时注册 `afterCommit`），租约续期与 epoch 校验逻辑逐行核对不变 |
| `eval` 对 `run` 签名依赖断裂 | `eval` 引用 20 个 `com.athena.run` 类 | 在 `run` 模块改造期间同步编译运行 `eval` 全部测试，保持 `RunService.createEvalRun` 等跨模块入口签名不变 |
| 动态表名拼接引入 SQL 注入风险 | `DatabaseMaintenanceMapper` | 仅允许内部硬编码枚举常量表名白名单映射，严禁接收任何外部入参作为表名 |

### 6.2 提交粒度与回滚策略

1. **原子提交原则**：
   - 任务 1.1 的每项跨模块杠杆单独提交；
   - 各业务模块（任务 1.2–1.7）按模块独立提交；
   - 阶段二按“22 个 `*Properties` + 测试适配”与“2 个 PATCH `record`”分批提交；
   - 阶段三按“修改 `checkstyle.xml`”与“各模块协作者合并”分批提交。
2. **回滚机制**：三阶段之间及各独立提交之间不跨阶段耦合，任一阶段或单模块回归出现异常时，可直接通过 `git revert <commit>` 精确回滚该批次，不影响其余已完成精简成果。
