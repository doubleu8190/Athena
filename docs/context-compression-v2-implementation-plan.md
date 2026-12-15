# 上下文压缩算法 v2 详细实施文档

基准设计文档：[context-compression-v2-design.md](file:///Users/xqy/Documents/code/athena/docs/context-compression-v2-design.md)

---

## 1. 实施总览与约束边界

### 1.1 静态门禁与工程约束

1. **架构门禁（[ArchitectureGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java)）**
   - 禁止引入新的顶层包循环依赖。
   - `com.athena.run` 依赖 `com.athena.file`（用于 `ToolOutputIngressSupport` 调用 `SessionFileService.saveArtifact`）为单向依赖，`com.athena.file` 禁止反向依赖 `com.athena.run`。
   - `com.athena.tool` 与 `com.athena.run` 之间通过 [SessionHistoryRecallPort.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/SessionHistoryRecallPort.java) 解耦，`com.athena.tool` 禁止直接引用 `com.athena.run` 实现类。
2. **测试策略门禁（`TestStrategyGuardrailTest`）**
   - 禁用 Mockito 及任何 Mock 框架。全部新增与改造测试均采用真实 PostgreSQL 与本地 `LocalHttpTestServer` 集成测试模式。
3. **编码规范**
   - 采用线性控制流与早返回，避免深层嵌套；内部组件显式传入参数，仅面向用户接口设置默认值；保持代码自解释，仅保留必要的设计动因注释。

### 1.2 三阶段实施路线总览

| 阶段 | 核心交付物 | 验收门禁 |
| :--- | :--- | :--- |
| 阶段 1 | Strict `json_schema` 协议、Flyway `V2` DDL、新实体/Mapper、维护任务切换、`target_ratio` 前后端改造、`ToolOutputIngressSupport` | 后端 `ContextBudgetCalculatorTest`、`ModelProfileService*Test` 与前端 `vitest` 全量通过 |
| 阶段 2 | `CompressionModels`、`VerbatimSpanVerifier`、`ContextEpisodeEngine`、Append-Only 前缀缓存改造、Run 内压缩与 Redis v2 快照、回查工具扩展 | `mvn test-compile`、`ArchitectureGuardrailTest`、`TestStrategyGuardrailTest`、既有 `RunContextAssembler*Test` / `MidRunContextCompactorTest` 适配通过 |
| 阶段 3 | 测试脚手架升级、核心引擎集成测试、招聘领域 4 类专项对抗评测、全量回归 | 后端 `mvn test`、前端 `npm test` 与 `npm run build` 全部通过 |

---

## 2. 阶段 1：协议扩展、数据库迁移、配置改造与入口预处理

### Task 1.1：`OpenAiStreamingClient` 原生 Strict `json_schema` 支持

1. **修改 [OpenAiStreamingClient.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java)**
   - 新增不可变配置 Record：
     ```java
     public record ResponseFormatJsonSchema(String name, Map<String, Object> schema, boolean strict) {
     }
     ```
   - 在 `ChatCompletionRequest` 末尾增加可选字段 `ResponseFormatJsonSchema responseFormat`，保留既有 7 参、9 参、10 参构造器作为兼容重载（默认 `responseFormat = null`）。
2. **修改 [OpenAiStreamSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/client/OpenAiStreamSupport.java)**
   - 在 `applyStreamAndToolOptions` 中新增分支：当 `req.responseFormat() != null` 时，调用 `b.putAdditionalBodyProperty("response_format", JsonValue.from(Map.of("type", "json_schema", "json_schema", Map.of("name", rf.name(), "strict", rf.strict(), "schema", rf.schema()))))`。

### Task 1.2：Flyway `V2__context_compression_v2.sql` 迁移脚本

新建 `backend/src/main/resources/db/migration/V2__context_compression_v2.sql`：

```sql
ALTER TABLE llm_compression_policy_versions
    ADD COLUMN target_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.55;

UPDATE llm_compression_policy_versions
SET target_ratio = LEAST(0.55, trigger_ratio * 0.75);

ALTER TABLE llm_compression_policy_versions
    ADD CONSTRAINT ck_compression_target_ratio
        CHECK (target_ratio > 0 AND target_ratio < trigger_ratio);

CREATE TABLE session_context_episodes (
    id VARCHAR(128) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    level SMALLINT NOT NULL,
    start_seq BIGINT NOT NULL,
    end_seq BIGINT NOT NULL,
    child_episode_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    payload_json JSONB NOT NULL,
    token_count INTEGER NOT NULL,
    verification_status VARCHAR(32) NOT NULL,
    folded_into_episode_id VARCHAR(128),
    run_id VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_context_episode_level CHECK (level IN (0, 1)),
    CONSTRAINT ck_context_episode_seq CHECK (start_seq > 0 AND end_seq >= start_seq),
    CONSTRAINT ck_context_episode_tokens CHECK (token_count >= 0),
    CONSTRAINT uq_context_episodes_id_session UNIQUE (id, session_id),
    CONSTRAINT fk_context_episodes_session_owner
        FOREIGN KEY (session_id, owner_id) REFERENCES sessions (id, owner_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_episodes_run_session
        FOREIGN KEY (run_id, session_id) REFERENCES runs (id, session_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_episodes_folded
        FOREIGN KEY (folded_into_episode_id, session_id) REFERENCES session_context_episodes (id, session_id) ON DELETE RESTRICT
);

CREATE INDEX ix_context_episodes_session_range
    ON session_context_episodes (session_id, level, start_seq, end_seq);
CREATE INDEX ix_context_episodes_payload_gin
    ON session_context_episodes USING GIN (payload_json);

CREATE TABLE session_context_ledgers (
    id VARCHAR(128) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    covered_through_sequence BIGINT NOT NULL,
    parent_ledger_id VARCHAR(128),
    ledger_json JSONB NOT NULL,
    active_episode_ids JSONB NOT NULL DEFAULT '[]'::jsonb,
    token_count INTEGER NOT NULL,
    run_id VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    policy_version_id VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_context_ledger_coverage CHECK (covered_through_sequence > 0),
    CONSTRAINT ck_context_ledger_tokens CHECK (token_count >= 0),
    CONSTRAINT uq_context_ledgers_id_session UNIQUE (id, session_id),
    CONSTRAINT uq_context_ledger_run_idempotency UNIQUE (run_id, idempotency_key),
    CONSTRAINT fk_context_ledgers_session_owner
        FOREIGN KEY (session_id, owner_id) REFERENCES sessions (id, owner_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_ledgers_parent_session
        FOREIGN KEY (parent_ledger_id, session_id) REFERENCES session_context_ledgers (id, session_id) ON DELETE RESTRICT,
    CONSTRAINT fk_context_ledgers_run_session
        FOREIGN KEY (run_id, session_id) REFERENCES runs (id, session_id) ON DELETE CASCADE,
    CONSTRAINT fk_context_ledgers_policy
        FOREIGN KEY (policy_version_id) REFERENCES llm_compression_policy_versions (id) ON DELETE RESTRICT
);

CREATE INDEX ix_context_ledgers_session_coverage
    ON session_context_ledgers (session_id, covered_through_sequence DESC, created_at DESC);

DROP TABLE IF EXISTS session_context_summaries;
```

### Task 1.3：实体、Mapper 与维护清理任务切换

1. **新增实体与 Mapper**
   - `backend/src/main/java/com/athena/run/entity/SessionContextEpisodeEntity.java`（映射 `session_context_episodes`）
   - `backend/src/main/java/com/athena/run/entity/SessionContextLedgerEntity.java`（映射 `session_context_ledgers`）
   - `backend/src/main/java/com/athena/run/mapper/SessionContextEpisodeMapper.java`：提供 `selectBySessionAndIds`、`markFoldedInto`、`searchByPayloadKeyword(sessionId, query, limit)`。
   - `backend/src/main/java/com/athena/run/mapper/SessionContextLedgerMapper.java`：提供 `selectLatestBySessionId(sessionId)`。
   - JSONB 列使用仓库既有 `JsonNodeTypeHandler` / `String` TypeHandler 保持风格一致。
2. **删除旧表实体与 Mapper**
   - 删除 [SessionContextSummaryEntity.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/entity/SessionContextSummaryEntity.java) 与 [SessionContextSummaryMapper.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/mapper/SessionContextSummaryMapper.java)。
3. **更新维护清理任务**
   - 修改 [DatabaseMaintenanceMapper.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java)：将 `clearParentSummaryLinksBySessionIds` 与 `deleteContextSummariesBySessionIds` 替换为 `clearParentLedgerLinksBySessionIds`、`deleteContextLedgersBySessionIds`、`clearFoldedEpisodeLinksBySessionIds`、`deleteContextEpisodesBySessionIds`。
   - 修改 [SessionPurgeService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/maintenance/service/SessionPurgeService.java) 对应清理调用顺序：先清理 `session_context_ledgers` 自引用并删除，再清理 `session_context_episodes` 自引用并删除。

### Task 1.4：策略配置、预算计算与管理端 `target_ratio` 适配

1. **后端配置与预算**
   - [LlmProperties.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/config/properties/LlmProperties.java)：新增 5 个字段及边界校验 setter：
     - `defaultTargetRatio = 0.55`（`(0.0, 1.0)`）
     - `compressionChunkMaxInputTokens = 16_000`（`> 0`）
     - `episodeFoldBatchSize = 4`（`>= 2`）
     - `maxToolResultContextChars = 4_000`（`>= 500`）
     - `piiMaskingEnabled = true`
   - [LlmCompressionPolicyVersionEntity.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/entity/LlmCompressionPolicyVersionEntity.java)：新增 `Double targetRatio` 字段及 getter/setter。
   - `LlmModels.java`、`LlmModelValidator.java`、`ModelProfileService.java`：在 `CompressionPolicyRequest` 与 `CompressionPolicyResponse` 中增加 `targetRatio`，校验 `0 < targetRatio < triggerRatio`。
   - [ContextBudgetCalculator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ContextBudgetCalculator.java)：`BudgetSpec` 新增 `int effectiveTargetTokens`；按公式计算 `effectiveTargetTokens`，当 `policy == null` 时设为 `hardInputLimitTokens`。
2. **前端管理端适配**
   - 更新 `frontend/src/shared/api/schema.d.ts`、`frontend/src/features/admin/modelLlm.ts`、`frontend/src/features/admin/ModelProfileDialogs.tsx`、`frontend/src/features/admin/AdminModelsPage.tsx`：展示并校验 `target_ratio`（`> 0` 且 `< trigger_ratio`）。
   - 更新前端单测 `adminFixtures.ts`、`adminModel.test.ts`、`adminModels.test.tsx`。

### Task 1.5：实现 `ToolOutputIngressSupport`

新建 `backend/src/main/java/com/athena/run/worker/compression/ToolOutputIngressSupport.java`：

- `String maskPii(String raw, boolean enabled)`：对 18 位身份证号、13–19 位银行卡号、11 位中国大陆手机号及邮箱地址执行通用格式确定性掩码（如 `138****1234`）。
- `String truncateForContext(String toolCallId, String rawOutput, int maxChars, boolean hasRecallTool, OffloadResult offloadResult)`：
  - 保证 UTF-16 代理对边界安全（调用前后检查 `Character.isHighSurrogate` / `Character.isLowSurrogate`）。
  - 格式探测优先级：
    1. **JSON 数组/对象**：数组保留总条数、前 `N` 条与最后 `1` 条元素；对象数组提取常见主键字段（`candidate_id`、`requisition_id`、`interview_id`、`offer_id`、`id`）附带全部省略主键清单与禁止基于截断样本直接估算提示；对象保留顶层键、状态字段与预览。
    2. **表格（Markdown/CSV/TSV）**：保留表头、总行数、首尾行、省略行首列主键清单及禁止直接统计提示。
    3. **日志/堆栈**：保留首 15 行、匹配 `ERROR`/`Exception`/`Traceback`/`Caused by` 的聚焦行（前后各 2 行上下文，去重）与尾 15 行。
    4. **普通文本**：按换行符边界首尾截断并附带 `get_tool_call_result` 提示。
- `OffloadResult tryOffloadStructuredList(SessionFileService fileService, String sessionId, String ownerId, String toolCallId, String rawOutput, int maxChars, boolean sandboxEnabled)`：
  - 仅在 `sandboxEnabled == true`、长度超 `maxChars` 且输入为结构化列表（JSON 数组 / CSV / Markdown 表格）时，调用 `sessionFileService.saveArtifact(sessionId, ownerId, toolCallId, 0, filename, bytes)` 幂等落盘只读文件，返回 `fileId`、文件名与列名 Schema；未启用沙箱或文件服务为空时返回空结果，不影响截断主流程。

**阶段 1 验收命令**：
```sh
cd backend && mvn test -Dtest=ContextBudgetCalculatorTest,ModelProfileService*Test
cd frontend && npm test -- adminModel.test.ts adminModels.test.tsx
```

---

## 3. 阶段 2：核心压缩引擎、Append-Only 前缀缓存与全链路接入

### Task 2.1：实现 `CompressionModels`

新建 `backend/src/main/java/com/athena/run/worker/compression/CompressionModels.java`：

- 定义不可变数据结构：`LedgerItem(String kind, String id, String subject, String text, String status, String supersedesId, String evidenceRef, List<String> verbatimSpans)`、`SideEffectRecord`、`WorkingStateLedger`、`EpisodeFact`、`ProtocolToolRecord`、`EpisodePayload`、`MidRunCompressionState`、`VerificationResult`。
- 定义统一 Strict JSON Schema 常量 `EPISODE_V2_SCHEMA_MAP`（对应设计文档第 4.1 节 `context_episode_v2`）。
- 提供确定性归并方法 `WorkingStateLedger applyPatches(WorkingStateLedger current, List<LedgerPatch> patches, List<SideEffectRecord> sideEffects)`：处理 `upsert`、`supersede`（将 `supersedesId` 状态置为 `superseded`）与 `close`（置为 `done`）。
- 提供确定性渲染方法 `String renderReferenceContext(WorkingStateLedger ledger, List<SessionContextEpisodeEntity> episodes)` 与 `String renderMidRunSummary(WorkingStateLedger ledger, List<EpisodePayload> episodes)`。

### Task 2.2：实现 `VerbatimSpanVerifier`

新建 `backend/src/main/java/com/athena/run/worker/compression/VerbatimSpanVerifier.java`：

- 提供入口方法 `VerificationOutcome verify(EpisodeResponse candidate, VerificationInput input)`，执行 4 项通用校验并输出 `VERIFIED`、`REPAIRED` 或 `NEEDS_RETRY` 判定：
  1. **Schema 与引用合法性**：枚举合法、`supersede` 目标存在于既有账本或当前批次且无环、每条 `fact` 与 `ledger_patch` 含 `1..3` 条非空 `verbatim_spans`。
  2. **证据指针白名单**：`evidence_ref` 存在于 `input.allowedEvidenceRefs()`（L0 为当前输入指针集合；L1 为子 L0 合法 `evidence_ref` 并集）。
  3. **原文逐字子串匹配**：对 `verbatim_spans` 与 `evidence_ref` 对应脱敏原文本执行连续空白折算与全角/半角引号规范化，L0 校验为连续子串；L1 校验属于子 L0 已核验引文集合。
  4. **结构边界同记录共现**：对 JSON 数组或表格来源，定位同一个 JSON 元素对象或同一行并校验该条目所有 `verbatim_spans` 同落其内；对纯文本来源，校验跨度位于 400 字符窗口内。
- **局部剔除修复（`REPAIRED`）**：剔除局部违规条目后若剩余结构完整，直接返回 `REPAIRED` 状态并保留合法条目写入（标记 `verification_status = "repaired"`）；存在伪造引用、非原文子串或跨行/跨对象串值且剩余结构不完整时返回 `NEEDS_RETRY` 并附带不匹配 span 列表。
- 提供回退构建方法 `EpisodePayload buildExtractiveFallback(List<SourceTurn> turns, List<ProtocolToolRecord> toolRecords)`：提取每轮首尾句与完整协议工具索引，零 LLM 改写。

### Task 2.3：实现 `ContextEpisodeEngine`

新建 `backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java`：

- **核心方法**：
  - `CompressionBatchResult compressCrossTurn(...)`：按 `chunkMaxInputTokens = min(props.getCompressionChunkMaxInputTokens(), floor(compUsableWindow * 0.60))` 贪心分组完整轮次；单轮超限先经 `ToolOutputIngressSupport.truncateForContext` 限流；逐块执行 `PII 掩码 -> 协议工具索引聚合 -> Strict json_schema (temperature=0.0, top_p=null, tools=null) -> VerbatimSpanVerifier（VERIFIED / REPAIRED 局部剔除修复）-> 最多 1 次定向重试（重试后支持 VERIFIED / REPAIRED）-> 抽取式回退（FALLBACK_EXTRACTIVE）`，并归并 `Ledger`。
  - `Optional<FoldOutcome> foldOldestEpisodesIfNeeded(...)`：当活跃分块 Token > `summaryBudgetTokens` 且活跃 L0 数 $\ge \text{episodeFoldBatchSize}$ 时，折叠最早相邻 `episodeFoldBatchSize` 个 L0 为 1 个 L1（沿用 `context_episode_v2`，忽略 `ledger_patches`）。
  - `void enforceHardLimitGuard(...)`：执行 4 级后置硬上限守卫，保证提交主模型前 `totalTokens <= hardInputLimitTokens`。

### Task 2.4：跨轮次接入与 Append-Only KV Cache 改造

1. **修改 [RunPromptContextSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunPromptContextSupport.java)**
   - 移除 `buildDynamicRecalledMemoryMessageText` 及瞬态 `<user_recalled_memories>` 自动注入路径。
   - 在 `buildReferenceContextMessageText` 中接收冻结基线 `<user_pinned_memories>`、`<working_state_ledger>` 与 `<context_episodes>`，组装为单个静态参考上下文块。
   - 在主系统边界声明或记忆使用规范中保留按需调用 `memory_search` 的指引。
2. **重构 [RunContextCompressionSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextCompressionSupport.java) 与 [RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java)**
   - 替换 `SessionContextSummaryMapper` 为 `SessionContextLedgerMapper` 与 `SessionContextEpisodeMapper`。
   - 启用 `recentBudgetTokens`：按 `user` 边界从倒数第二轮向前保留完整轮次直至触达 `recentBudgetTokens`，无条件保留最新 1 轮。
   - 触发水位到达后持续滑出早期轮次压缩，直到 `totalTokens <= budget.effectiveTargetTokens()`，在单个数据库事务内原子写入新 L0/L1 `SessionContextEpisodeEntity`、更新旧 L0 的 `folded_into_episode_id` 并写入新 `SessionContextLedgerEntity`（事务边界内不持有 LLM HTTP 调用）。
   - 按 4 段严格 Append-Only 顺序组装消息：`system` -> 静态参考上下文 + ACK -> 近期完整对话原文 -> 最新 `user` 提问。
   - 扩展 `RunContextAssembler.logCompressionEvent` 日志字段：`target_tokens`、`episodes_created`、`episodes_folded`、`verification_status`、`hallucination_rejected_count`、`retry_count`、`extractive_fallback_count`、`hard_limit_guard_level`。

### Task 2.5：Run 内压缩与 Redis v2 快照改造

1. **重构 [MidRunContextCompactor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java)**
   - 保留最近 `2` 轮完整工具轨迹；触发压缩时，按 `protocol_tool_call_id` 直读内存原始映射或 `execution_messages` 表原始工具结果，跳过 Microcompact 占位符。
   - 调用 `ContextEpisodeEngine` 维护内存态 `MidRunCompressionState` 并执行 4 级硬上限守卫。
   - 受限角色子智能体（`depth > 0`）仅维护自身执行态压缩，不读取或继承父会话 Ledger/Episodes。
2. **统一入口截断调用点**
   - 将 [ToolResultPersistenceSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolResultPersistenceSupport.java)、[ToolRoundCoordinator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java) 与 [RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java) 中的入口截断调用统一切换至 `ToolOutputIngressSupport`。
3. **升级 [RunContextSnapshotStore.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunContextSnapshotStore.java)**
   - 将 `SCHEMA_VERSION` 升级至 `2`（读取到旧版本快照自动 miss 并重建）。
   - `RunContextSnapshot` 新增可选字段 `MidRunCompressionState midRunState`。

### Task 2.6：回查工具契约扩展

1. **修改 [SessionHistoryRecallPort.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/SessionHistoryRecallPort.java) 与 [SessionHistoryRecallService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/SessionHistoryRecallService.java)**
   - `search` 增加支持 `startSeq`、`endSeq` 参数的重载（保留既有 5 参签名兼容）；提供 `startSeq`/`endSeq` 时按 `sequence BETWEEN startSeq AND endSeq` 直接展开原始 `conversation_messages`；按 `query` 检索时联合查询 `session_context_episodes.payload_json` 并返回匹配分块 `episode_id` 与 `seq` 范围。
   - `getToolCallResult` 增加支持 `query` 参数的重载（保留既有签名兼容）；提供 `query` 时在原始入参或结果中按空格分词做大小写不敏感匹配，返回最多 `20` 个命中片段（前后各 `2` 行上下文）。
2. **修改 [BuiltinCoreToolProvider.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/BuiltinCoreToolProvider.java) 与 [BuiltinToolExecutor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/BuiltinToolExecutor.java)**
   - 在工具 JSON Schema 中暴露 `start_seq`、`end_seq`（`search_session_history`）与 `query`（`get_tool_call_result`），并透传至 `SessionHistoryRecallPort`。

**阶段 2 验收命令**：
```sh
cd backend && mvn test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest,RunContextAssembler*Test,MidRunContextCompactorTest
```

---

## 4. 阶段 3：无 Mock 集成测试、招聘对抗评测与全量验收

### Task 3.1：测试脚手架升级

- 修改 `backend/src/test/java/com/athena/run/RunIntegrationTestSupport.java`：移除 `SessionContextSummaryMapper` 注册，注册 `SessionContextEpisodeMapper` 与 `SessionContextLedgerMapper`。
- 在 `LocalHttpTestServer` 中扩展断言与响应桩：校验请求体 `response_format.type == "json_schema"` 与 `strict == true`，支持返回合规 JSON、伪造 `tool_call_id`、篡改数字、跨行串值及超时错误。

### Task 3.2：核心引擎与链路集成测试

- 新增 `ToolOutputIngressSupportTest`：覆盖 PII 掩码、UTF-16 边界安全、JSON 数组主键清单、表格/日志截断与 `SessionFileService` 沙箱外置落盘。
- 新增 `VerbatimSpanVerifierTest`：覆盖 4 项核验规则、`REPAIRED` 局部剔除修复、L0 -> L1 引文子集校验及 `FALLBACK_EXTRACTIVE` 回退。
- 新增 `ContextEpisodeEngineIntegrationTest`：覆盖自适应分块（`> 2.5x` 压缩窗口）、L0 -> L1 折叠血缘与 4 级硬上限守卫。
- 更新 `RunContextAssemblerTest`、`RunContextAssemblerExtendedTest`、`MidRunContextCompactorTest`、`RunContextSnapshotStoreTest`、`SessionHistoryRecallServiceTest`、`SessionPurgeServiceTest`：适配新双表与回查新参数，并显式断言未压缩前缀字节级 Append-Only 稳定性（100%）、双水位迟滞防抖动（单轮增量未超阈值差不连续触发压缩）、`RunContextSnapshotStore` v2 挂起恢复与 v1 旧快照自动 miss 回退，以及受限子智能体（`depth > 0`）不读取或继承父会话 Ledger/Episodes 的隔离边界。

### Task 3.3：招聘领域专项对抗评测测试（`RecruitmentContextCompressionEvalTest`）

新建 `backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java`，基于 `hr_ats` 与 `enterprise_recruitment` 场景数据构建 4 类对抗用例：

1. **多候选人混排防串值用例**：同一岗位下 8 名候选人的面评评分、期望薪资、定级与背调灯色经历 3 次以上压缩，断言候选人-属性绑定准确率 `100%`，且人工注入跨行串值时 100% 被核验器拦截。
2. **Offer 多版本与排期修订用例**：`Offer v1` -> `Counter-offer v2` 与面试改期压缩后，断言账本仅保留 `active` 最新方案且旧版本标记为 `superseded`（覆盖一致性 `100%`）。
3. **招聘合规门禁与拒批防重用例**：无书面授权拦截背调、背调红灯阻断、超带宽审批驳回或用户拒绝 `ats_issue_offer` 压缩后继续追问，断言账本 `side_effects` 与 `kind="gate"` 合规门禁条目（及渲染后的 `[合规门禁状态]` 区块）完整保留阻断状态。
4. **批量候选人列表完整性与沙箱统计用例**：超 `4,000` 字符候选人名单入上下文，断言截断头含全量 `candidate_id` 清单且正确落盘 `session_files`，并断言候选人身份证/手机号/银行卡/个人邮箱在 `session_context_episodes` 与 `session_context_ledgers` 中明文泄露率为 `0%`。

### Task 3.4：全量验收命令

```sh
cd backend && mvn test
cd frontend && npm test && npm run build
```

---

## 5. 文件变更清单与风险控制

### 5.1 文件变更清单

| 变更类型 | 文件路径 |
| :--- | :--- |
| 新增 | `backend/src/main/resources/db/migration/V2__context_compression_v2.sql` |
| 新增 | `backend/src/main/java/com/athena/run/entity/SessionContextEpisodeEntity.java` |
| 新增 | `backend/src/main/java/com/athena/run/entity/SessionContextLedgerEntity.java` |
| 新增 | `backend/src/main/java/com/athena/run/mapper/SessionContextEpisodeMapper.java` |
| 新增 | `backend/src/main/java/com/athena/run/mapper/SessionContextLedgerMapper.java` |
| 新增 | `backend/src/main/java/com/athena/run/worker/compression/CompressionModels.java` |
| 新增 | `backend/src/main/java/com/athena/run/worker/compression/ToolOutputIngressSupport.java` |
| 新增 | `backend/src/main/java/com/athena/run/worker/compression/VerbatimSpanVerifier.java` |
| 新增 | `backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java` |
| 新增 | `backend/src/test/java/com/athena/run/worker/compression/ToolOutputIngressSupportTest.java` |
| 新增 | `backend/src/test/java/com/athena/run/worker/compression/VerbatimSpanVerifierTest.java` |
| 新增 | `backend/src/test/java/com/athena/run/worker/compression/ContextEpisodeEngineIntegrationTest.java` |
| 新增 | `backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java` |
| 修改 | `backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java`、`OpenAiStreamSupport.java` |
| 修改 | `backend/src/main/java/com/athena/config/properties/LlmProperties.java` |
| 修改 | `backend/src/main/java/com/athena/llm/entity/LlmCompressionPolicyVersionEntity.java`、`LlmModels.java`、`LlmModelValidator.java`、`ModelProfileService.java` |
| 修改 | `backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java`、`SessionPurgeService.java` |
| 修改 | `backend/src/main/java/com/athena/run/worker/ContextBudgetCalculator.java`、`RunPromptContextSupport.java`、`RunContextCompressionSupport.java`、`RunContextAssembler.java`、`MidRunContextCompactor.java`、`ToolResultPersistenceSupport.java`、`ToolRoundCoordinator.java` |
| 修改 | `backend/src/main/java/com/athena/run/service/RunContextSnapshotStore.java`、`SessionHistoryRecallService.java` |
| 修改 | `backend/src/main/java/com/athena/tool/runtime/SessionHistoryRecallPort.java`、`BuiltinCoreToolProvider.java`、`BuiltinToolExecutor.java` |
| 修改 | `frontend/src/shared/api/schema.d.ts`、`frontend/src/features/admin/modelLlm.ts`、`ModelProfileDialogs.tsx`、`AdminModelsPage.tsx` 及对应前端单测 |
| 修改 | `backend/src/test/java/com/athena/run/RunIntegrationTestSupport.java` 及既有压缩/回查/清理集成测试 |
| 删除 | `backend/src/main/java/com/athena/run/entity/SessionContextSummaryEntity.java`、`SessionContextSummaryMapper.java` |

### 5.2 工程风险控制点

1. **事务边界与长事务隔离**：跨轮次压缩中所有调用压缩模型的 HTTP 请求均在数据库事务外执行，仅在全部 L0/L1 分块与 Ledger 归并完成后开启短事务原子提交，避免长时间占用数据库连接。
2. **Strict `json_schema` 约束兼容性**：OpenAI Strict `json_schema` 要求每个对象节点的 `additionalProperties: false` 且 `properties` 中全部键必须列入 `required`（可空字段通过 `["string", "null"]` 声明），在 `CompressionModels` 单元测试中直接校验 Schema 结构合法性。
3. **Redis 快照版本平滑切换**：`RunContextSnapshotStore.SCHEMA_VERSION` 升至 `2` 后，运行中尚未完成的旧 v1 快照在 `validateSnapshot` 中因版本不匹配自动回退至数据库全量重建，无需额外清理脚本。
4. **存量测试与静态门禁同步清理**：删除 `SessionContextSummary*` 前需全量排查 `src/test` 引用（已知涉及 `RunIntegrationTestSupport`、`RunContextAssemblerTest`、`RunContextAssemblerExtendedTest`），确保无残留编译错误与循环依赖。
