> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 数据库字段命名全栈规范化实施文档

> 本文档基于 [database-schema.md](./database-schema.md) 的字段命名审查结果与架构对齐决策制定，用于指导数据库基线、后端持久层与服务层、OpenAPI 契约、前端工程及数据库文档的同步改造。

---

## 1. 背景与既定决策

在经历多轮迭代后，Athena 数据库在局部语义表达与跨表命名一致性方面积累了若干偏差，具体表现为：同类外键（如指向 `llm_model_profile_versions.id`）存在多种命名、JSONB 列 `_json` 后缀混用、部分时间/状态/哈希字段后缀不统一，以及 `tool_call_id` 在协议标识与内部记录外键之间存在语义冲突。同时，迁移目录中存在两个版本号同为 `V2` 的脚本（`V2__add_compression_trigger_ratio.sql` 与 `V2__eval_two_phase_grading.sql`）。

本次改造采用以下既定决策：

1. **数据库迁移策略**：将 `V2__add_compression_trigger_ratio.sql` 与 `V2__eval_two_phase_grading.sql` 合并至 [V1__initial_schema.sql](../backend/src/main/resources/db/migration/V1__initial_schema.sql) 并删除两个 V2 文件；直接在 `V1__initial_schema.sql` 中完成建表列名、约束与索引重命名，随后重置开发库（`athena`）与测试库（`athena_test`）。
2. **整改范围**：执行全量规范化，涵盖 64 处字段重命名、2 处 V2 迁移合并及配套文档同步。
3. **代码影响边界**：全栈同步修改，覆盖 PostgreSQL DDL、后端 Entity / Mapper / Service / DTO / Controller / 集成测试、OpenAPI 类型定义（[schema.d.ts](../frontend/src/shared/api/schema.d.ts)）、前端 TypeScript / 组件 / 单测 / E2E 用例，以及数据库结构文档。
4. **映射机制**：依赖后端 [application.yml](../backend/src/main/resources/application.yml) 中既有的 `mybatis-plus.configuration.map-underscore-to-camel-case: true` 与 `spring.jackson.property-naming-strategy: SNAKE_CASE` 配置，保持数据库 `snake_case` 列名、Java `camelCase` 属性与 JSON `snake_case` 字段之间的一对一映射关系。

---

## 2. 全库统一命名规范

本轮改造及后续新增表结构均遵循以下 10 项命名规则：

| 序号 | 规范主题 | 规则定义 | 标准正例 |
| --- | --- | --- | --- |
| 1 | 外键与模型档案引用 | 指向 `llm_model_profile_versions(id)` 的外键统一命名为 `*_model_profile_id`（无额外修饰语时直接为 `model_profile_id`）；Embedding 配置标识命名为 `embedding_profile_id`。 | `model_profile_id`、`compression_model_profile_id`、`judge_model_profile_id`、`embedding_profile_id` |
| 2 | JSONB 列后缀 | 原生 `JSONB` 类型列统一省略 `_json` 后缀。 | `config`、`input_schema`、`model_snapshot`、`tags`、`turns`、`run_ids` |
| 3 | 时间戳后缀 | 时间点列统一采用 `<动词过去分词>_at` 格式，不使用 `_time` 或 `_until` 后缀。 | `revoked_at`、`lease_expires_at`、`last_synced_at`、`approval_requested_at` |
| 4 | 状态机列名 | 状态枚举列统一命名为 `status`，不使用 `state`。 | `knowledge_document_versions.status`、`knowledge_jobs.status` |
| 5 | 对象存储键与 MIME | MinIO 对象键统一使用 `*_object_key`（主对象键直接为 `object_key`）；MIME 类型统一使用 `mime_type`。 | `object_key`、`extracted_text_object_key`、`mime_type` |
| 6 | 幂等键与请求指纹 | 客户端幂等键统一命名为 `idempotency_key`，请求参数指纹统一命名为 `request_fingerprint`。 | `knowledge_requests.idempotency_key`、`run_requests.request_fingerprint` |
| 7 | 哈希摘要后缀 | 固定采用 SHA-256 算法的摘要列统一命名为 `<对象>_sha256`。 | `content_sha256`、`token_sha256`、`snapshot_sha256`、`package_sha256` |
| 8 | 工具调用 ID 区分 | LLM 协议侧工具调用标识统一命名为 `protocol_tool_call_id`（父调用为 `parent_protocol_tool_call_id`）；指向 `run_tool_calls(id)` 的内部外键统一命名为 `tool_call_id` 或 `source_tool_call_id`。 | `run_tool_calls.protocol_tool_call_id`、`runs.parent_protocol_tool_call_id`、`skill_executions.tool_call_id`、`session_files.source_tool_call_id` |
| 9 | 错误码列名 | 业务错误码列统一使用 `error_code`，移除 `safe_` 前缀。 | `runs.error_code`、`run_tool_calls.error_code` |
| 10 | 布尔、序数、围栏与正文 | 布尔列统一省略 `is_` 前缀（规避 SQL 保留字 `PRIMARY`，采用 `primary_department`；`is_baseline` 改为 `baseline`）；轮次统一为 `round_no`，排序统一为 `sort_order`，乐观锁版本统一为 `version`，重试计数统一为 `attempt_count`，分布式租约围栏统一为 `execution_epoch`，正文列统一为 `content`。 | `primary_department`、`baseline`、`round_no`、`sort_order`、`version`、`attempt_count`、`execution_epoch`、`content` |

---

## 3. 完整字段变更映射清单

以下按业务域列出全部 64 处字段重命名及 2 处 V2 迁移合并项。

### 3.1 域 1：组织架构与认证授权（5 处）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `departments` | `order_index` | `sort_order` | `orderIndex` | `sortOrder` | 对齐域 7 排序字段命名 |
| `departments` | `synced_at` | `last_synced_at` | `syncedAt` | `lastSyncedAt` | 对齐 `users.last_synced_at` |
| `auth_sessions` | `token_hash` | `token_sha256` | `tokenHash` | `tokenSha256` | 同步修改唯一约束 `uq_auth_sessions_token_sha256` |
| `auth_sessions` | `revoked_time` | `revoked_at` | `revokedTime` | `revokedAt` | 同步修改索引 `ix_auth_sessions_user_state (user_id, revoked_at, expires_at)` |
| `user_departments` | `is_primary` | `primary_department` | `isPrimary` / `primary` | `primaryDepartment` | 去掉 `is_` 前缀并规避 SQL 保留字 `PRIMARY` |

### 3.2 域 3：LLM 与系统提示词配置（2 处重命名 + 1 处 V2 合并）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `llm_model_profile_versions` | `api_key_key_version` | `api_key_encryption_key_version` | `apiKeyKeyVersion` | `apiKeyEncryptionKeyVersion` | 消除 `key_key` 连续重复 |
| `llm_default_model_profile` | `profile_id` | `model_profile_id` | `profileId` | `modelProfileId` | 统一模型档案外键命名 |
| `llm_compression_policy_versions` | *（V2 新增）* | `trigger_ratio` | `triggerRatio` | `triggerRatio` | 合并 `V2__add_compression_trigger_ratio.sql`：`DOUBLE PRECISION NOT NULL DEFAULT 0.75` 及 `ck_compression_trigger_ratio` |

### 3.3 域 4：扩展能力 — MCP / Skill / Subagent（7 处）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `mcp_servers` | `config_json` | `config` | `configJson` | `config` | 去掉 `_json` 后缀 |
| `mcp_servers` | `key_version` | `secrets_key_version` | `keyVersion` | `secretsKeyVersion` | 明确与 `secrets_ciphertext` / `secrets_nonce` 的归属关系 |
| `mcp_tools` | `input_schema_json` | `input_schema` | `inputSchemaJson` | `inputSchema` | 去掉 `_json` 后缀 |
| `mcp_tools` | `parameter_labels_json` | `parameter_labels` | `parameterLabelsJson` | `parameterLabels` | 去掉 `_json` 后缀 |
| `mcp_tools` | `result_labels_json` | `result_labels` | `resultLabelsJson` | `resultLabels` | 去掉 `_json` 后缀 |
| `skills` | `scope` | `visibility_scope` | `scope` | `visibilityScope` | 同步修改 `ck_skills_*`、`uq_skills_*` 及 `ix_skills_*` 中对 `scope` 的引用 |
| `skills` | `revision` | `version` | `revision` | `version` | 统一乐观锁版本号命名 |

### 3.4 域 5：项目与知识库（13 处）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `knowledge_sources` | `storage_key` | `object_key` | `storageKey` | `objectKey` | 同步修改唯一约束 `uq_knowledge_sources_object_key` 及 `SessionFileMapper.findReferencedObjectKeys` |
| `knowledge_sources` | `media_type` | `mime_type` | `mediaType` | `mimeType` | 对齐 `session_files.mime_type` |
| `knowledge_sources` | `sha256` | `content_sha256` | `sha256` | `contentSha256` | 统一 SHA-256 摘要列格式 |
| `knowledge_document_versions` | `content_hash` | `content_sha256` | `contentHash` | `contentSha256` | 统一 SHA-256 摘要列格式 |
| `knowledge_document_versions` | `profile_id` | `embedding_profile_id` | `profileId` | `embeddingProfileId` | 区分 Embedding 配置与 LLM 模型档案 |
| `knowledge_document_versions` | `state` | `status` | `state` | `status` | 同步修改 `ck_knowledge_versions_status` |
| `knowledge_index_staging` | `vector_json` | `vector` | - | - | 无独立 Entity；同步修改 `KnowledgeIndexStageMapper` |
| `knowledge_jobs` | `state` | `status` | `state` | `status` | 同步修改 `ck_knowledge_jobs_status` 及 5 个含 `state` 的索引条件/字段 |
| `knowledge_jobs` | `attempt` | `attempt_count` | `attempt` | `attemptCount` | 明确重试次数计数语义 |
| `knowledge_jobs` | `lease_until` | `lease_expires_at` | `leaseUntil` | `leaseExpiresAt` | 同步修改 `ix_knowledge_jobs_lease` 与 `ix_knowledge_jobs_owner_processing_lease` |
| `knowledge_jobs` | `fencing_token` | `execution_epoch` | `fencingToken` | `executionEpoch` | 统一分布式租约围栏术语 |
| `knowledge_requests` | `request_key` | `idempotency_key` | `requestKey` | `idempotencyKey` | 含复合主键 `PRIMARY KEY (owner_id, operation, idempotency_key)` |
| `knowledge_requests` | `request_hash` | `request_fingerprint` | `requestHash` | `requestFingerprint` | 统一请求指纹命名 |

### 3.5 域 6：会话与 Agent 执行链路（20 处）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `execution_messages` | `tool_call_id` | `protocol_tool_call_id` | `toolCallId` | `protocolToolCallId` | 同步修改 `uq_execution_messages_scope_tool` 及 `ck_execution_messages_tool_call` |
| `run_requests` | `request_id` | `idempotency_key` | `requestId` | `idempotencyKey` | 同步修改 `uq_run_requests_scope_key` |
| `run_requests` | `fingerprint` | `request_fingerprint` | `fingerprint` | `requestFingerprint` | 统一请求指纹命名 |
| `runs` | `model_config_version_id` | `model_profile_id` | `modelConfigVersionId` | `modelProfileId` | 统一模型档案外键命名 |
| `runs` | `safe_error_code` | `error_code` | `safeErrorCode` | `errorCode` | 统一错误码列名；需同步 SSE / 召回 JSON 字段 |
| `runs` | `report_message_id` | `response_message_id` | `reportMessageId` | `responseMessageId` | 同步修改延迟复合外键 `(response_message_id, session_id)` |
| `runs` | `parent_tool_call_id` | `parent_protocol_tool_call_id` | `parentToolCallId` | `parentProtocolToolCallId` | 明确存储父级协议工具调用 ID；需同步 `SubagentRunCoordinator` 与投影模型 |
| `run_snapshots` | `model_snapshot_json` | `model_snapshot` | `modelSnapshotJson` | `modelSnapshot` | 消除 `run_snapshots` 表内 JSONB 后缀不一致 |
| `run_tool_calls` | `tool_call_id` | `protocol_tool_call_id` | `toolCallId` | `protocolToolCallId` | 同步修改 `uq_run_tool_calls_protocol_id (run_id, protocol_tool_call_id)` |
| `run_tool_calls` | `requested_at` | `approval_requested_at` | `requestedAt` | `approvalRequestedAt` | 明确审批发起时间语义 |
| `run_tool_calls` | `safe_error_code` | `error_code` | `safeErrorCode` | `errorCode` | 统一错误码列名 |
| `run_tool_calls` | `round` | `round_no` | `round` | `roundNo` | 对齐 `run_reasoning_rounds.round_no` |
| `run_reasoning_rounds` | `text` | `content` | - | - | 无独立 Entity；同步修改 `RunReasoningMapper` |
| `session_context_summaries` | `text` | `content` | `text` | `content` | 统一正文列命名 |
| `session_context_summaries` | `operation_id` | `idempotency_key` | `operationId` | `idempotencyKey` | 同步修改 `uq_context_summary_run_operation`（可重命名为 `uq_context_summary_run_idempotency`） |
| `session_context_summaries` | `compression_model_version_id` | `compression_model_profile_id` | `compressionModelVersionId` | `compressionModelProfileId` | 统一模型档案外键命名 |
| `session_files` | `sha256` | `content_sha256` | `sha256` | `contentSha256` | 统一 SHA-256 摘要列格式 |
| `session_files` | `source_call_id` | `source_tool_call_id` | `sourceCallId` | `sourceToolCallId` | 外键指向 `run_tool_calls(id)` |
| `session_files` | `extracted_text_key` | `extracted_text_object_key` | `extractedTextKey` | `extractedTextObjectKey` | 同步修改 `uq_session_files_extracted_text_object_key` 及 `findReferencedObjectKeys` |
| `skill_executions` | `tool_call_record_id` | `tool_call_id` | `toolCallRecordId` | `toolCallId` | 外键指向 `run_tool_calls(id)` |

> 注：域 6 共计 20 行（`execution_messages` 1 + `run_requests` 2 + `runs` 4 + `run_snapshots` 1 + `run_tool_calls` 4 + `run_reasoning_rounds` 1 + `session_context_summaries` 3 + `session_files` 3 + `skill_executions` 1 = 20 处，含前序汇总中 `run_reasoning_rounds`、`session_context_summaries`、`session_files` 与 `skill_executions` 的全部条目；全库合计 `5 + 2 + 7 + 13 + 20 + 17 = 64` 处列重命名，覆盖前序清单全部变更点，无遗漏）。

### 3.6 域 7：评测系统 Eval（17 处重命名 + 1 处 V2 合并）

| 表名 | 原列名 | 新列名 | 原 Java 属性 | 新 Java 属性 | 关联约束 / 索引 / 备注 |
| --- | --- | --- | --- | --- | --- |
| `eval_datasets` | `tags_json` | `tags` | `tagsJson` | `tags` | 去掉 `_json` 后缀 |
| `eval_case_drafts` | `context_setup_json` | `context_setup` | `contextSetupJson` | `contextSetup` | 去掉 `_json` 后缀 |
| `eval_case_drafts` | `turns_json` | `turns` | `turnsJson` | `turns` | 去掉 `_json` 后缀 |
| `eval_case_drafts` | `tool_mocks_json` | `tool_mocks` | `toolMocksJson` | `toolMocks` | 去掉 `_json` 后缀 |
| `eval_case_drafts` | `approval_policy_json` | `approval_policy` | `approvalPolicyJson` | `approvalPolicy` | 去掉 `_json` 后缀 |
| `eval_case_drafts` | `graders_json` | `graders` | `gradersJson` | `graders` | 去掉 `_json` 后缀 |
| `eval_dataset_versions` | `snapshot_hash` | `snapshot_sha256` | `snapshotHash` | `snapshotSha256` | 统一 SHA-256 摘要列格式 |
| `eval_version_cases` | `case_id` | `draft_case_id` | `caseId` | `draftCaseId` | 同步修改 `ix_eval_version_cases_ver_case` |
| `eval_version_cases` | `payload_json` | `payload` | `payloadJson` | `payload` | 去掉 `_json` 后缀 |
| `eval_runs` | `is_baseline` | `baseline` | `isBaseline` / `baseline` | `baseline` | 去掉 `is_` 前缀 |
| `eval_runs` | `execution_overrides_json` | `execution_overrides` | `executionOverridesJson` | `executionOverrides` | 去掉 `_json` 后缀 |
| `eval_runs` | `judge_config_json` | `judge_config` | `judgeConfigJson` | `judgeConfig` | 去掉 `_json` 后缀 |
| `eval_runs` | `budget_config_json` | `budget_config` | `budgetConfigJson` | `budgetConfig` | 去掉 `_json` 后缀 |
| `eval_runs` | `summary_metrics_json` | `summary_metrics` | `summaryMetricsJson` | `summaryMetrics` | 去掉 `_json` 后缀 |
| `eval_trials` | `case_id` | `draft_case_id` | `caseId` | `draftCaseId` | 同步修改 `ix_eval_trials_run_case` |
| `eval_trials` | `run_ids_json` | `run_ids` | `runIdsJson` | `runIds` | 去掉 `_json` 后缀 |
| `eval_trials` | `trajectory_summary_json` | `trajectory_summary` | `trajectorySummaryJson` | `trajectorySummary` | 去掉 `_json` 后缀 |
| `eval_trials` | *（V2 合并）* | `status` 枚举 + `grading_latency_ms` | `gradingLatencyMs` | `gradingLatencyMs` | 合并 `V2__eval_two_phase_grading.sql`：`ck_eval_trials_status` 补充 `'awaiting_grading'`、`'grading'`，新增 `grading_latency_ms BIGINT` |
| `eval_grader_results` | `evidence_json` | `evidence` | `evidenceJson` | `evidence` | 去掉 `_json` 后缀 |
| `eval_grader_results` | `judge_model_id` | `judge_model_profile_id` | `judgeModelId` | `judgeModelProfileId` | 统一模型档案外键命名 |

---

## 4. 分阶段实施步骤

### 阶段 1：数据库基线重构

1. **编辑迁移脚本**：更新 [V1__initial_schema.sql](../backend/src/main/resources/db/migration/V1__initial_schema.sql)，按第 3 章映射修改全部列名、外键定义、`CHECK` 约束、唯一约束及部分索引表达式。
2. **合并 V2 脚本**：
   - 在 `llm_compression_policy_versions` 建表语句中合入 `trigger_ratio DOUBLE PRECISION NOT NULL DEFAULT 0.75` 及 `CONSTRAINT ck_compression_trigger_ratio CHECK (trigger_ratio > 0 AND trigger_ratio < 1)`。
   - 在 `eval_trials` 建表语句中合入 `grading_latency_ms BIGINT` 及更新后的 `ck_eval_trials_status` 约束。
   - 删除 `backend/src/main/resources/db/migration/V2__add_compression_trigger_ratio.sql` 与 `backend/src/main/resources/db/migration/V2__eval_two_phase_grading.sql`。
3. **阶段核验**：使用 `grep` 检查 `V1__initial_schema.sql` 中是否残留第 3 章所列的任何旧列名。

### 阶段 2：后端持久化层更新（Entity 与 Mapper）

按业务域分批修改 `backend/src/main/java/com/athena/` 下的 `entity/` 与 `mapper/`：

1. **涉及包范围**：`org`、`auth`、`llm`、`mcp`、`skill`、`knowledge`、`file`、`message`、`run`、`eval`、`maintenance`。
2. **Entity 改造**：重命名 Java 字段及 Getter / Setter；若存在显式 `@TableField(...)`、`@TableId(...)` 注解，同步更新注解列名。
3. **Mapper 改造**：
   - 更新 `@Select`、`@Insert`、`@Update`、`@Delete` 注解及动态 SQL 中的列名与别名。
   - 更新 `QueryWrapper`、`UpdateWrapper`、`LambdaQueryWrapper`（若引用属性方法名）。
   - 重点核查无独立 Entity 的两个 Mapper：[KnowledgeIndexStageMapper.java](../backend/src/main/java/com/athena/knowledge/mapper/KnowledgeIndexStageMapper.java)（`vector`）与 [RunReasoningMapper.java](../backend/src/main/java/com/athena/run/mapper/RunReasoningMapper.java)（`content`）。
   - 重点核查跨表 SQL：[SessionFileMapper.java](../backend/src/main/java/com/athena/file/mapper/SessionFileMapper.java) 中的 `findReferencedObjectKeys`（`knowledge_sources.object_key`、`session_files.extracted_text_object_key`）及 [DatabaseMaintenanceMapper.java](../backend/src/main/java/com/athena/maintenance/mapper/DatabaseMaintenanceMapper.java)。

### 阶段 3：后端业务层、API 契约与测试更新

1. **Service 与 Worker**：同步更新所有调用新 Getter / Setter 的服务类、Worker 调度类及协调器（如 `SubagentRunCoordinator`、`SessionHistoryRecallService`、`RunEventPublisher`、`KnowledgeJobWorker`、`EvalTrialRunner`、`LlmJudgeGrader`、`OpsCliRunner`）。
2. **DTO 与 Controller（API 契约）**：更新各模块 `*Models.java`（Java Record / DTO 字段名）与 `*Controller.java` 请求/响应字段名、查询参数名。
3. **手工 JSON 载荷**：检索并更新通过 `Map.of`、`HashMap.put`、`ObjectNode.put` 手工构造的字段键（如 `safe_error_code` → `error_code`、`parent_tool_call_id` → `parent_protocol_tool_call_id` 等）。
4. **后端测试**：更新 `backend/src/test/java/com/athena/` 下全部单元测试、集成测试中的实体构造、JSON 断言路径及原生 SQL 验证语句。
5. **阶段核验**：重置 `athena_test` 库后执行 `mvn test-compile` 确认编译通过。

### 阶段 4：OpenAPI 与前端全栈同步

1. **更新 OpenAPI 类型**：启动后端服务（或导出最新 OpenAPI JSON），在 `frontend/` 目录执行 `npm run generate:api` 重新生成 [schema.d.ts](../frontend/src/shared/api/schema.d.ts)。
2. **更新前端业务代码**：同步修改 `frontend/src/features/` 下各模块 `api.ts`、类型适配器、React 组件及状态管理中引用的变更字段（例如 `safe_error_code` → `error_code`、`is_primary` → `primary_department`、`is_baseline` → `baseline`、`*_json` 去掉后缀、`scope` → `visibility_scope`、`revision` → `version` 等）。
3. **更新前端测试与 E2E**：同步更新 Vitest 单元测试及 `frontend/e2e/` 下的 Playwright 测试脚本与 fixtures（如 `adminFixtures.ts`、`skills.live.contract.ts`、`skills.live.fixtures.ts`）。

### 阶段 5：数据库文档同步

1. 更新 [database-schema.md](./database-schema.md)：
   - 同步第 3 节 49 张表的全部变更列名、约束名与索引定义。
   - 同步合入 `llm_compression_policy_versions.trigger_ratio` 与 `eval_trials.grading_latency_ms`（及 `eval_trials.status` 枚举）。
   - 修正第 47 行总表数表述（48 → 49）与第 325 行域 6 表清单（补全 `run_snapshots`）。
2. 更新 [database-schema-audit.md](./database-schema-audit.md)：
   - 记录本轮字段命名全栈规范化与 V2 基线合并的完成状态。

### 阶段 6：全链路验证

1. **重置数据库**：清空并重建开发库 `athena` 与测试库 `athena_test`，验证 Flyway 从零执行 `V1__initial_schema.sql` 成功。
2. **后端验证**：在 `backend/` 目录执行 `mvn test`，确认全部单元测试与集成测试通过。
3. **前端验证**：在 `frontend/` 目录依次执行 `npm run typecheck`、`npm run lint`、`npm run test`、`npm run build`。
4. **端到端验证**：启动完整前后端服务后执行 `npm run test:e2e`，确认核心交互与管理后台链路通过。
5. **残留扫描**：对 `backend/`、`frontend/`、`docs/` 执行旧字段名全文检索，逐条核对无未处理残留。

---

## 5. 关键风险与排查要点

| 编号 | 风险点 | 影响 | 排查与规避方式 |
| --- | --- | --- | --- |
| R-1 | 硬编码字符串列名遗漏 | MyBatis-Plus Wrapper、原生 SQL 注解及手工拼装的 `Map`/`ObjectNode` 不受编译器类型检查约束，运行期才暴露 SQL 语法或字段缺失异常。 | 每完成一个模块即用 `grep` 按旧列名（snake_case 与 camelCase）全仓检索；重点排查 SSE 事件载荷与召回投影逻辑。 |
| R-2 | `tool_call_id` 命名接力混淆 | `execution_messages` 与 `run_tool_calls` 的 `tool_call_id` 改为 `protocol_tool_call_id`，同时 `skill_executions.tool_call_record_id` 改为 `tool_call_id`，跨文件全局替换会导致语义错乱。 | 严格按模块和实体类逐文件手动修改，禁止对 `tool_call_id` 执行跨目录批量替换。 |
| R-3 | 外部 LLM 协议报文字段误改 | 向 OpenAI 兼容模型接口发送与解析的 JSON 报文中 `tool_call_id` 属于外部协议规范，不可随数据库列名修改。 | 区分 LLM Client 协议层（保留 `tool_call_id`）与数据库持久层/内部 DTO（改为 `protocol_tool_call_id`）。 |
| R-4 | MinIO 孤儿对象清理误删 | `knowledge_sources.storage_key` 改为 `object_key`、`session_files.extracted_text_key` 改为 `extracted_text_object_key` 后，若遗漏清理 SQL 会导致对象引用统计缺失。 | 同步修改 `SessionFileMapper.findReferencedObjectKeys` 与 `OpsCliRunner` 核对逻辑。 |
| R-5 | 复合外键与局部索引同步 | `uq_run_tool_calls_protocol_id`、`uq_execution_messages_scope_tool`、`ix_auth_sessions_user_state`、`ix_knowledge_jobs_*` 等引用了变更列。 | 修改 `V1__initial_schema.sql` 时逐行核对每张表下方的 `CONSTRAINT` 与 `CREATE INDEX` 语句。 |
| R-6 | Flyway 历史校验冲突 | 将两个 V2 合并入 V1 后，存量库的 `flyway_schema_history` 会报 checksum 或版本缺失错误。 | 实施验证前必须重建 `athena` 与 `athena_test` 数据库。 |

---

## 6. 验收清单

- [ ] `backend/src/main/resources/db/migration/` 仅保留 `V1__initial_schema.sql`，已合入全部 V2 变更并应用全部列重命名。
- [ ] 空库执行 Flyway 迁移一次性成功，无 SQL 或约束冲突。
- [ ] `backend/` 全量 `mvn test` 通过（无跳过或放宽断言）。
- [ ] `frontend/src/shared/api/schema.d.ts` 已基于最新后端 OpenAPI 重新生成。
- [ ] `frontend/` 下 `npm run typecheck`、`npm run lint`、`npm run test`、`npm run build` 全部通过。
- [ ] `frontend/` 下 `npm run test:e2e` 全部通过。
- [ ] [database-schema.md](./database-schema.md) 与 [database-schema-audit.md](./database-schema-audit.md) 已完成同步更新。
- [ ] 全仓检索第 3 章所列旧字段名（排除外部 LLM 协议体与合理业务注释）无遗留引用。
