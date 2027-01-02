# RAG Subagent 声明式图收敛与 Langfuse + Ragas 评测系统设计方案

状态：Phase 1 ~ Phase 4 已实施完成（数据库迁移已合并至 `V1__initial_schema.sql`）。

本文档描述将 Athena 知识库检索（RAG）能力收敛至内置 Subagent、基于声明式图编排 Corrective RAG 全流程，并以自托管 Langfuse + Ragas + 轻量 Python Runner 替代内置 `com.athena.eval` 模块的完整架构设计、数据契约、分阶段实施路线与验证策略。

---

## 0. 背景与已确认设计决策

当前 `builtin_knowledge_search`（`knowledge_search`）由主 Agent 直接调用，检索链路（召回、融合、重排、邻接合并与裁剪）耦合在 `KnowledgeSearchService` 单一方法内，难以在 Graph Studio 中可视化编排与分阶段调优。同时，评测体系需要覆盖召回、精排、引用真实性与语义忠实度，并支持多版本 A/B 对比。

已确认的设计决策如下：

| 维度 | 决策 |
| --- | --- |
| 入口收敛与绑定形态 | 主 Agent 移除直接 `knowledge_search` 工具；为 Subagent 增加声明式图绑定能力，预置内置 RAG Subagent 并绑定可版本化的声明式图，支持管理员在 Graph Studio 中调优与发布新版本。 |
| 默认 RAG 流程 | Corrective RAG 分阶段图：Query 改写/拆分 → 并发多路混合召回 → 跨路去重融合与 Rerank → 证据充分性评估（不足时有限次改写重检）→ 带引用的结构化综合/拒答。 |
| 声明式节点粒度 | 新增两个细粒度标准节点：`knowledge_retrieve_node`（召回）与 `knowledge_rerank_node`（跨路融合、重排、邻接合并与预算裁剪），便于画布调参、Checkpoint 落盘与分阶段白盒评测。 |
| RAG Subagent 输出契约 | 返回结构化 JSON：包含 `answer`（带引用标注）、`sufficiency`（充分性状态）、`citations`（精排引用清单）与 `diagnostics`（轮次/通道/降级诊断）。 |
| 评测系统选型 | 放弃内置 `com.athena.eval` 模块，采用自托管 **Langfuse v3 + Ragas + 轻量 Python Runner**；Athena 侧仅承担 OTLP Trace 上报与 RAG 声明式图直测端点。 |
| Ground Truth 与指标体系 | 采用切片无关的黄金证据标注（`document_id` + 可选定位器 + `expected_facts`）；建立确定性检索/精排指标、确定性引用/拒答断言、Ragas 语义指标三层体系，并输出 `failure_stage` 故障阶段归因标签。 |
| 语料隔离与 A/B 对比 | 评测集绑定固定评测专用知识库并校验 `corpus_fingerprint`；Runner 支持覆写 `graph_version_id`、检索参数及对照 `knowledge_base_ids` 进行横向对比。 |

---

## 1. Subagent 收敛与主 Agent 边界改造

### 1.1 主 Agent 工具收敛

当前 `builtin_knowledge_search`（`knowledge_search`）由 `backend/src/main/java/com/athena/tool/runtime/BuiltinCoreToolProvider.java` 直接向主 Agent 暴露，底层通过 `backend/src/main/java/com/athena/knowledge/worker/KnowledgeSearchHookImpl.java` 调用 `backend/src/main/java/com/athena/knowledge/service/KnowledgeSearchService.java`。

收敛改造点：
1. **移除主 Agent 直接工具暴露**：从 `BuiltinCoreToolProvider.java` 的默认工具注册与 `backend/src/main/java/com/athena/common/BuiltinToolIds.java` 的默认允许集合中移除 `builtin_knowledge_search`；主 Agent 统一通过 `backend/src/main/java/com/athena/tool/runtime/SubagentToolProvider.java` 的 `dispatch_subagents` 委派至内置 RAG Subagent（`subagent_slug = "knowledge_rag"`）。
2. **保留底层检索服务并拆分阶段**：保留 `KnowledgeSearchService.java` 及其 HTTP 管理接口，将其拆分为可独立调用的纯召回（`retrieveCandidates(...)`）与跨路融合重排打包（`rerankAndPack(...)`）两个细粒度方法；原有 `search(...)` 组合调用二者，新声明式节点分别调用对应阶段，避免重复实现。
3. **关闭知识库时的可见性控制**：当会话显式配置 `knowledgeBaseIds = []`（关闭知识库）或当前用户无可读知识库时，`SubagentToolProvider.java` 自动过滤掉 `knowledge_rag`，避免主 Agent 无效委派。

### 1.2 Subagent 声明式图绑定能力

当前 `backend/src/main/java/com/athena/subagent/entity/SubagentEntity.java` 仅支持固定 ReAct 对话图（由 `backend/src/main/java/com/athena/run/graph/SubagentGraphResolver.java` 硬编码装配 `backend/src/main/java/com/athena/conversation/workflow/ConversationGraphFactory.java`）。

开发阶段直接合入 `V1__initial_schema.sql`，扩展 `subagents` 表：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `execution_mode` | `VARCHAR(32) NOT NULL DEFAULT 'REACT'` | 执行模式：`REACT`（通用 ReAct 图）或 `DECLARATIVE_GRAPH`（声明式图） |
| `graph_slug` | `VARCHAR(128)` | 绑定的声明式图逻辑标识（如 `rag_corrective_default`） |
| `graph_version_id` | `VARCHAR(64)` | 可选：锁定具体 `GraphVersion` ID；为 `NULL` 时自动解析 `graph_slug` 当前已发布（published）最新版本 |
| `is_builtin` | `BOOLEAN NOT NULL DEFAULT FALSE` | 是否系统预置 Subagent（防误删，允许管理员在 Studio 发布新图版本覆盖行为） |

同时在迁移或启动初始化器中预置：
- 内置 Subagent：`slug = "knowledge_rag"`、`execution_mode = 'DECLARATIVE_GRAPH'`、`graph_slug = 'rag_corrective_default'`、`is_builtin = true`。
- 内置声明式图定义 `rag_corrective_default` 及其初始已发布版本（`v1`）。

### 1.3 `SubagentGraphResolver` 双模式分发与上下文透传

在 `SubagentGraphResolver.java` 中按 `subagent.getExecutionMode()` 分支：
- `REACT`：保持现有逻辑。
- `DECLARATIVE_GRAPH`：
  1. 通过 `GraphVersionResolver` 解析 `graph_version_id`（若为空则取 `graph_slug` 最新已发布版本），获取已编译的 `CompiledGraph`。
  2. 派生受限 `CapabilityPolicy`：继承父级 `dataBoundary`（允许的知识库集合）与预算上限，禁用嵌套 `dispatch_subagents` 与所有写操作工具。
  3. 构造子图初始输入载荷与运行时扩展（`NodeContext.extension(...)`）：
     - 输入通道：`user_query`（来自委派参数 `task`）、`knowledge_base_ids`（来自父会话配置，可为 `null` 表示自动三层权限解析）、`project_id`、`owner_id`、`retrieval_options`（`top_k`、`rerank_enabled`、`score_threshold`、`context_budget_tokens`、`max_retries`）。
     - 运行时扩展：注入 `LlmNodeRuntime`、`KnowledgeSearchService`、`SubgraphLookup` 等，与 Graph Studio 直接运行声明式图共享同一套执行链路。

---

## 2. 声明式图扩展与 Corrective RAG 全流程

### 2.1 新增两个标准声明式节点

通过 `backend/src/main/java/com/athena/graph/declarative/DeclarativeNodeHandlerProvider.java` 机制注册至 `backend/src/main/java/com/athena/graph/nodes/DeclarativeNodeActionRegistry.java`，同步加入 `backend/src/main/java/com/athena/graph/nodes/StandardNodeCatalog.java` 与 `backend/src/main/java/com/athena/graph/declarative/DeclarativeNodeConfigValidator.java`。

#### 节点 A：`knowledge_retrieve_node`（知识库混合召回节点）
- **职责**：执行三层权限解析（项目库 + 部门库 + 公共库）与 `CapabilityPolicy.dataBoundary` 过滤，对单条或多条 Query 并发执行 Qdrant BM25 + 向量 + RRF 召回，仅做召回与元数据水合，不做 Rerank 与邻接合并。
- **核心配置字段**：
  - `queries_expr`（CEL 表达式，返回 `List<String>` 或单个 `String`，如 `state.rewritten_queries`）
  - `base_ids_expr`（可选 CEL 表达式，默认取 `input.knowledge_base_ids`）
  - `candidate_limit_per_query`（默认 `20`，上限 `40`）
  - `max_parallel_queries`（默认 `4`，通过虚拟线程并发执行）
  - `output_channel`（默认 `raw_candidates`）
- **输出数据结构（写入 `raw_candidates` 通道）**：

```json
{
  "round": 1,
  "searched_base_ids": ["kb_xxx"],
  "query_results": [
    {
      "query": "子查询文本",
      "channels": ["keyword", "semantic"],
      "degraded_reasons": [],
      "latency_ms": 42,
      "hits": [
        {
          "chunk_id": "chk_1",
          "document_id": "doc_1",
          "version_id": "ver_1",
          "knowledge_base_id": "kb_xxx",
          "chunk_ordinal": 3,
          "title": "文档标题",
          "text": "切片文本",
          "locators": [{"kind": "page", "value": "5"}],
          "retrieval_score": 0.812,
          "channels": ["keyword", "semantic"]
        }
      ]
    }
  ]
}
```

#### 节点 B：`knowledge_rerank_node`（跨路融合、重排与上下文组装节点）
- **职责**：接收单轮或多轮累积的 `raw_candidates`，按 `chunk_id` 去重并执行跨查询 RRF 融合；按配置调用 `RemoteRerankClient` 统一精排、应用 `score_threshold` 过滤、执行同文档邻接切片合并与 `context_budget_tokens` Token 预算裁剪。
- **核心配置字段**：
  - `query_expr`（用于 Rerank 打分的主问题表达式，如 `state.user_query`）
  - `candidates_channel`（默认 `raw_candidates`）
  - `top_k`（默认 `6`，可被运行时 `retrieval_options.top_k` 覆写）
  - `rerank_enabled`（默认 `true`）
  - `score_threshold`（可选阈值，如 `0.35`）
  - `merge_adjacent`（默认 `true`）
  - `context_budget_tokens`（默认 `3000`）
  - `output_channel`（默认 `reranked_evidence`）
- **输出数据结构（写入 `reranked_evidence` 通道）**：

```json
{
  "round": 1,
  "rerank_applied": true,
  "degraded_reasons": [],
  "input_candidate_count": 34,
  "deduped_count": 21,
  "output_count": 6,
  "total_tokens": 1840,
  "latency_ms": 68,
  "items": [
    {
      "citation_index": 1,
      "chunk_id": "chk_1",
      "chunk_ids": ["chk_1", "chk_2"],
      "document_id": "doc_1",
      "version_id": "ver_1",
      "knowledge_base_id": "kb_xxx",
      "title": "文档标题",
      "text": "合并后的精排文本",
      "locators": [{"kind": "page", "value": "5"}],
      "retrieval_score": 0.812,
      "rerank_score": 0.924,
      "channels": ["keyword", "semantic"]
    }
  ]
}
```

### 2.2 默认声明式图 `rag_corrective_default` 拓扑与 Channel 设计

```mermaid
flowchart TD
    START(["__START__"]) --> QR["query_rewrite (llm_node) - Query 改写与多子查询拆分"]
    QR --> RET["retrieve_hybrid (knowledge_retrieve_node) - 多路并发混合召回"]
    RET --> RR["rerank_and_pack (knowledge_rerank_node) - 跨路去重、Rerank、邻接合并与预算裁剪"]
    RR --> GRADE["grade_evidence (llm_node) - 证据充分性评估与缺口诊断"]
    GRADE --> ROUTER{"route_after_grade (branch_router_node)"}
    ROUTER -- "INSUFFICIENT 且 retry_count < max_retries" --> QR
    ROUTER -- "证据充足或达到重检上限" --> SYN["synthesize_answer (llm_node) - 带引用综合回答 / 明确拒答"]
    SYN --> END(["__END__"])
```

#### 状态通道（Channels）定义

| Channel 名 | 类型 | Reducer / 语义 | 用途 |
| --- | --- | --- | --- |
| `user_query` | `last_value` | 覆盖 | 主 Agent 传入的原始检索任务 |
| `rewritten_queries` | `last_value` | 覆盖 | 当前轮次改写/拆分后的子查询列表（1~4 条） |
| `raw_candidates` | `reducer` | `append_list` | 累积各轮 `knowledge_retrieve_node` 输出，保留全轮次召回轨迹 |
| `reranked_evidence` | `last_value` | 覆盖 | 最新一轮 `knowledge_rerank_node` 精排与合并后的证据包 |
| `rerank_history` | `reducer` | `append_list` | 记录每轮精排快照与指标（供评测系统按轮次白盒分析） |
| `evidence_assessment` | `last_value` | 覆盖 | `grade_evidence` 输出：`sufficiency`、`missing_aspects`、`retry_guidance` |
| `retry_count` | `reducer` | `int_sum`（或由节点显式递增） | 当前重检次数（初始 `0`，默认上限 `max_retries = 2`） |
| `final_answer` | `last_value` | 覆盖 | `synthesize_answer` 产出的符合统一输出契约的结构化 JSON |

说明：若 `backend/src/main/java/com/athena/graph/declarative/BuiltInReducers.java` 尚无 `int_sum` 归约器，可直接补充或在 `grade_evidence` 输出中显式写入递增后的 `retry_count`（`last_value`）。

#### 环路安全与预算约束
- `branch_router_node` 条件显式检查 `state.evidence_assessment.sufficiency == 'INSUFFICIENT' && state.retry_count < max_retries`（默认 `max_retries = 2`）。
- 图级 `recursion_limit` 设为 `18`（单轮 5 步 × 最多 3 轮 + 缓冲），作为内核级兜底熔断。
- `query_rewrite`、`grade_evidence`、`synthesize_answer` 三个 `llm_node` 均启用结构化 JSON 输出模式，配备严格 Schema 约束与解析兜底。

### 2.3 RAG Subagent 输出契约

`synthesize_answer` 节点最终写入 `final_answer` 通道，并作为子图输出返回给主 Agent：

```json
{
  "answer": "根据《员工休假制度》[1]，入职满 1 年不满 10 年的员工享有 5 天带薪年假；未休年假可顺延至次年 3 月 31 日前使用[2]。",
  "sufficiency": "SUFFICIENT",
  "citations": [
    {
      "index": 1,
      "chunk_id": "chk_01",
      "chunk_ids": ["chk_01"],
      "document_id": "doc_leave_policy",
      "version_id": "ver_3",
      "knowledge_base_id": "kb_hr",
      "title": "员工休假制度 v3.pdf",
      "locators": [{"kind": "page", "value": "4"}],
      "excerpt": "累计工作已满1年不满10年的，年休假5天。"
    }
  ],
  "diagnostics": {
    "rounds": 1,
    "searched_base_ids": ["kb_hr", "kb_public"],
    "channels": ["keyword", "semantic"],
    "rerank_applied": true,
    "degraded_reasons": []
  }
}
```

`sufficiency` 枚举：`SUFFICIENT`（证据充分）、`PARTIAL`（部分覆盖，已说明缺口）、`INSUFFICIENT`（知识库中无相关证据，明确拒答）。

---

## 3. RAG 评测系统设计（Langfuse + Ragas）

### 3.1 总体架构与职责边界

放弃 Athena 内置 `com.athena.eval` 模块后，由 Athena 负责图执行与可观测上报，由独立 `eval/` 体系负责数据集管理、指标计算、实验对比、人工复核与 CI 门禁：

```mermaid
flowchart TB
    subgraph Athena["Athena 后端 (Java 25)"]
        RagApi["RAG 声明式图直测端点 - POST /api/v1/admin/graphs/rag/execute"]
        ConvApi["主 Agent 对话端点 (端到端回归)"]
        Pregel["PregelRunner 与声明式节点拦截器"]
        Otel["OpenTelemetry OTLP Exporter (透传 W3C traceparent)"]
        RagApi --> Pregel
        ConvApi --> Pregel
        Pregel --> Otel
    end

    subgraph EvalRunner["独立评测执行器 (eval/runner - Python)"]
        Runner["run_experiment.py (并发调度 / 多变体矩阵 / 语料指纹校验 / CI 门禁)"]
        DetMetrics["metrics_det.py (Recall@K / MRR / NDCG / ΔMRR / 引用与拒答校验)"]
        RagasMetrics["metrics_ragas.py (Faithfulness / Context Recall / Precision / Correctness)"]
        TestsetGen["testset_gen.py (Ragas TestsetGenerator 合成评测集)"]
        Runner --> DetMetrics
        Runner --> RagasMetrics
    end

    subgraph Langfuse["Langfuse v3 自托管平台 (eval/compose.yml)"]
        LF_Dataset["Datasets (切片无关黄金评测集)"]
        LF_Exp["Experiments (多变体横向对比矩阵)"]
        LF_Trace["Traces & Spans (节点级白盒钻取)"]
        LF_Queue["Annotation Queues (人工复核队列)"]
    end

    LF_Dataset --> Runner
    TestsetGen --> LF_Dataset
    Runner -- "HTTP + traceparent" --> RagApi
    Runner -- "HTTP + traceparent" --> ConvApi
    Otel -- "OTLP HTTP (/api/public/otel/v1/traces)" --> LF_Trace
    DetMetrics -- "Langfuse SDK Scores" --> LF_Exp
    RagasMetrics -- "Langfuse SDK Scores" --> LF_Exp
    LF_Exp --> LF_Queue
```

### 3.2 Athena 后端最小对接面

`backend/pom.xml` 当前仅引入 `micrometer-registry-prometheus`，尚未接入 OpenTelemetry OTLP。Athena 侧新增以下两项低侵入能力：

#### 1. OpenTelemetry OTLP Trace 上报（对接 Langfuse）
- **实现位置**：零外部依赖实现于 `com.athena.common.tracing`（`OtlpTracingProperties`、`OtlpTraceExporter`），通过 JDK `HttpClient` 以标准 OTLP/HTTP JSON 异步上报至 Langfuse 接收端（`POST /api/public/otel/v1/traces`），开关配置为 `athena.observability.otlp.*`（默认关闭）。
- **Span 映射规范**：
  - 顶层 `Trace`：对应一次 Run；支持读取 HTTP 请求头 `traceparent`（W3C Trace Context），使评测 Runner 创建的 Langfuse Experiment Trace 与 Athena 内部所有节点 Span 归入同一棵 Trace 树。
  - 节点 `Span`：在 `PregelRunner` 节点拦截器中按 Superstep 为 `query_rewrite`、`retrieve_hybrid`、`rerank_and_pack`、`grade_evidence`、`synthesize_answer` 及嵌套 `Subgraph` 创建子 Span，记录节点输入/输出摘要、耗时、重检轮次与通道降级标记。
  - LLM `Generation`：在 `LlmClient` 调用层标注 OpenTelemetry GenAI 语义属性（`gen_ai.request.model`、`gen_ai.usage.input_tokens`、`gen_ai.usage.output_tokens`），供 Langfuse 识别为 `GENERATION` 并统计 Token 与费用。

#### 2. RAG 声明式图直测与语料指纹端点
新增管理员/测试角色专用接口 `POST /api/v1/admin/graphs/rag/execute`：
- **请求参数**：
  - `graph_slug`（默认 `rag_corrective_default`）与可选 `graph_version_id`（支持 A/B 指定版本）
  - `user_query`（必选）
  - `knowledge_base_ids`（可选覆写，支持同一图对比不同切片/Embedding 构建的对照知识库）
  - `retrieval_options`（可选覆写：`top_k`、`rerank_enabled`、`score_threshold`、`context_budget_tokens`、`max_retries`）
- **响应体**：
  - `run_id`、`trace_id`、`graph_version_id`
  - `corpus_fingerprint`：目标知识库下所有活跃 `(document_id, active_version_id)` 排序列表计算的 SHA-256 指纹
  - `final_output`：第 2.3 节定义的标准结构化输出（`answer`、`sufficiency`、`citations`、`diagnostics`）
  - `rag_trace`：按重检轮次记录的 `rewritten_queries`、`raw_candidates`、`reranked_evidence`、`evidence_assessment`、各阶段耗时与 Token 统计

### 3.3 独立评测工程目录与部署（`eval/`）

```text
eval/
├── compose.yml                  # Langfuse v3 自托管栈（web / worker / postgres / clickhouse / redis / minio）
├── .env.example                 # Langfuse 密钥、Athena 目标 URL、Judge LLM 配置
├── README.md                    # 启停、造数、跑测与 CI 门禁说明
├── configs/
│   └── rag_ab_example.yaml      # 多变体 A/B 实验配置（图版本 / 检索参数 / 对照知识库 / 门禁阈值）
└── runner/
    ├── pyproject.toml           # Python 3.12 + langfuse + ragas + httpx + pydantic
    └── src/athena_eval/
        ├── athena_client.py     # 鉴权、调用 RAG 直测/主对话接口、注入 W3C traceparent
        ├── models.py            # RagEvalTrace / RagCaseSpec / VariantConfig 数据契约
        ├── metrics_det.py       # 确定性指标（召回/精排 Recall@K, MRR, NDCG, ΔMRR, 引用/拒答）
        ├── metrics_ragas.py     # Ragas 语义评分封装（Faithfulness, Context Recall/Precision, Correctness）
        ├── attribution.py       # 单 Case 故障阶段自动归因标签
        ├── testset_gen.py       # Ragas TestsetGenerator 合成测试集并推送 Langfuse Dataset
        └── run_experiment.py    # 主实验 CLI：拉取 Dataset -> 并发跑变体 -> 回写 Scores -> 门禁判定
```

### 3.4 Langfuse Dataset 契约与指标回写规范

#### 1. Langfuse Dataset Item 契约（切片无关）
- `input`：

```json
{
  "query": "入职两年的员工有多少天年假，未休完能延到什么时候？",
  "knowledge_base_ids": ["kb_eval_hr_baseline"]
}
```

- `expected_output`：

```json
{
  "expected_answerable": true,
  "reference_answer": "入职满 1 年不满 10 年享有 5 天带薪年假，未休完可顺延至次年 3 月 31 日前使用。",
  "expected_evidence": [
    {
      "document_id": "doc_leave_policy",
      "document_key": "hr/leave-policy",
      "locators": [{"kind": "page", "value": "4"}],
      "expected_facts": [
        "入职满1年不满10年年假5天",
        "未休年假可顺延至次年3月31日"
      ],
      "relevance_grade": 3,
      "expected_chunk_ids": []
    }
  ]
}
```

- `metadata`：记录 `pinned_corpus_fingerprint`、用例分类标签（`single_hop` / `multi_hop` / `unanswerable` / `cross_doc`）。

匹配规则：检索命中判定优先按 `document_id`（或 `document_key`）匹配；标注了 `locators` 时要求 `document_id` 匹配且 `locators` 交集非空；仅当显式填写 `expected_chunk_ids` 时启用切片级严格匹配。调整切片大小、重叠长度或更换 Embedding 模型重建知识库后，只要文档逻辑标识不变，评测集可直接复用。

#### 2. 回写至 Langfuse 的三层 Scores 与故障阶段归因

| 分层 | Score 名称 | 来源 | 说明 |
| --- | --- | --- | --- |
| 检索与精排（确定性） | `retrieve_recall_at_k` / `retrieve_mrr` / `retrieve_ndcg` | `metrics_det.py` | 召回阶段（`knowledge_retrieve_node`）切片无关排序指标 |
| 检索与精排（确定性） | `rerank_recall_at_k` / `rerank_mrr` / `rerank_ndcg` / `rerank_delta_mrr` | `metrics_det.py` | 精排阶段（`knowledge_rerank_node`）指标与 Rerank 真实增益 |
| 引用与行为（确定性） | `citation_grounding` / `abstention_accuracy` / `retry_rounds` | `metrics_det.py` | 引用编号与 `chunk_id` 真实性、无答案拒答准确率、重检次数 |
| 语义质量（Ragas） | `ragas_faithfulness` / `ragas_context_recall` / `ragas_context_precision` / `ragas_answer_correctness` | `metrics_ragas.py` | Ragas 声明级忠实度、上下文事实覆盖、信噪比与答案正确性 |
| 故障归因（分类标签） | `failure_stage` | `attribution.py` | 枚举：`PASS` / `RETRIEVAL_MISS` / `RERANK_DROP` / `RETRY_MISSED` / `GENERATION_HALLUCINATION` / `CITATION_INVALID` |

`failure_stage` 判定规则：
- `RETRIEVAL_MISS`：`retrieve.recall == 0`
- `RERANK_DROP`：`retrieve.recall > 0` 且 `rerank.recall == 0`
- `RETRY_MISSED`：`rerank.recall == 0` 且 `grade_evidence` 判定为 `SUFFICIENT` 未触发重检
- `CITATION_INVALID`：`citation_grounding < 1.0`
- `GENERATION_HALLUCINATION`：`ragas_context_recall >= 0.8` 且 `ragas_faithfulness` 低于阈值
- `PASS`：上述检查全部通过且核心指标达标

#### 3. 语料漂移校验与多变体 A/B 对比
- **语料指纹校验**：Runner 校验 Athena 返回的 `corpus_fingerprint` 与 Dataset 记录的 `pinned_corpus_fingerprint`；不一致时在 Langfuse Experiment Run Metadata 中写入 `corpus_drifted: true` 并在 CLI 输出显式告警，CI 严格模式下直接返回非零退出码阻断。
- **多变体配置示例（`rag_ab_example.yaml`）**：
  - `variant_baseline`：`graph_version_id = v1`、`knowledge_base_ids = ["kb_eval_chunk512"]`
  - `variant_prompt_v2`：`graph_version_id = v2`、`knowledge_base_ids = ["kb_eval_chunk512"]`
  - `variant_chunk_1024`：`graph_version_id = v1`、`knowledge_base_ids = ["kb_eval_chunk1024"]`
  - 执行后在 Langfuse Experiments 页面按分阶段指标横向对比，并将低分/幻觉 Case 送入 Annotation Queue 人工复核。

---

## 4. 分阶段实施路线与验证策略

### 4.1 实施阶段划分

| 阶段 | 核心交付内容 | 涉及范围 |
| --- | --- | --- |
| **Phase 1：声明式 RAG 节点与 Subagent 图绑定** | 拆分 `KnowledgeSearchService` 召回与精排接口；新增 `knowledge_retrieve_node` 与 `knowledge_rerank_node` 并注册至 `StandardNodeCatalog`；执行 `V4` 迁移扩展 `subagents` 表并改造 `SubagentGraphResolver` 支持 `DECLARATIVE_GRAPH`。 | `knowledge/service`、`graph/nodes`、`graph/declarative`、`subagent`、`run/graph` |
| **Phase 2：默认 Corrective RAG 图与主 Agent 收敛** | 预置 `rag_corrective_default` 声明式图与内置 `knowledge_rag` Subagent；从主 Agent 移除直接 `builtin_knowledge_search`；验证 Graph Studio 编排、发布新版本后主对话即时生效。 | `tool/runtime`、`conversation/workflow`、`graph/studio`、`db/migration` |
| **Phase 3：OTLP 上报与 Langfuse + Ragas 评测工程落地** | 在 Athena 后端接入 OTLP Trace 上报（支持 `traceparent` 透传）并暴露 `POST /api/v1/admin/graphs/rag/execute`；搭建 `eval/compose.yml`（Langfuse v3）与 `eval/runner/`（确定性指标、Ragas 评分器、测试集合成、多变体 A/B Runner 与 CI 门禁）。 | `backend/pom.xml`、`observability`、`graph/runtime`、`eval/` |
| **Phase 4：旧内置评测模块剥离与全链路验证** | 新增 Flyway 迁移清理 `eval_*` 表与业务表评测列，移除 `com.athena.eval` 与 `frontend/src/features/evals/`；完成 RAG Subagent 集成测试与 Langfuse + Ragas 端到端回归验证。 | `backend/src/main/java/com/athena/eval`、`frontend/src/features/evals`、测试套件 |

### 4.2 验证策略

1. **后端集成测试（禁用 Mock，基于真实 PostgreSQL + Qdrant）**：
   - 验证 `knowledge_retrieve_node` 三层权限隔离与 `CapabilityPolicy.dataBoundary` 过滤；
   - 验证 `knowledge_rerank_node` 跨路去重、Rerank 降级容错、邻接合并与 Token 预算裁剪；
   - 验证 `rag_corrective_default` 证据不足时回流重检并在 `max_retries` 处终止；
   - 验证主 Agent 无法直接调用 `knowledge_search`，且通过 `knowledge_rag` Subagent 返回合规结构化 JSON 与引用。
2. **评测闭环端到端验证**：
   - 启动 `eval/compose.yml`（Langfuse）与 Athena 后端，运行 `eval/runner` 对 `v1` 与 `v2` 两个 RAG 声明式图版本发起 A/B 实验；
   - 验证 Langfuse 中呈现：Dataset Run 对比矩阵、每条 Case 挂载的 Athena 内部节点 Span 树、三层 Scores 与 `failure_stage` 归因标签、以及修改评测知识库文档后的 `corpus_drifted` 告警。


## 当前验证记录（2027-01-02）

- **静态门禁**：`scripts/review/gate.sh --fast` 通过（Checkstyle 0 违例；ArchUnit `ArchitectureGuardrailTest` 15 项 + `TestStrategyGuardrailTest` 1 项共 16 项通过）。
- **隔离 PostgreSQL 18.7 与协议桩测试**：
  - `AdminRagEvalEndToEndPgIntegrationTest`（穿透 `MockMvc` → `AdminRagEvalController` → `RagGraphExecutionService` → PostgreSQL → 真实 `KnowledgeRerankPacker` + `RemoteRerankClient` 本地 `/rerank` 桩 → OTLP HTTP 桩）已通过，验证 HTTP 200、`status=COMPLETED`、`trace_id` 继承、`corpus_fingerprint`、默认 `COMPACT` 裁剪与根/全部 5 个子节点 Span 导出。
  - `RagGraphExecutionServicePgIntegrationTest`、`DeclarativeSubagentGraphResolverIntegrationTest`、`SubagentServiceTest`、`OtlpTraceExporterTest`、`NodeTelemetryTracerTest`、`RagGraphTraceProjectorTest`、`RagNodesAndExecutionTest` 已通过。
- **待完整容器环境联调项**：包含真实 Qdrant、Langfuse 与 Ragas 的端到端实验闭环尚未在当前工作区留存运行记录，需在完整容器栈启动后补测并归档结果。
