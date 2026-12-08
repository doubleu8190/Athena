# 知识库 Qdrant 接入与切换

本期仅涉及知识库，长期记忆设计不变。Qdrant 1.20.3 负责 Jieba 词元的 BM25 检索、Cosine 向量检索和 RRF；PostgreSQL 保留权限、正文、来源定位和版本发布状态。Java 保留 Embedding、Rerank、邻接片段合并及上下文预算。

## 配置和索引

- 在 Athena_Infra 执行 `docker compose up -d --build qdrant`。后端设置 `ATHENA_QDRANT_URL`、`ATHENA_QDRANT_COLLECTION`、`ATHENA_QDRANT_API_KEY`、`ATHENA_QDRANT_TIMEOUT_SECONDS`。开发、测试环境使用独立 collection，向量维度必须与当前 Embedding 配置一致。
- Collection 使用 `dense` 命名向量和 Cosine 距离；`index_text` 使用 whitespace tokenizer、保留长度为 1 的词元、启用 BM25 scoring。文档和查询都先经过现有 Jieba 分词；查询保留停用词过滤、标识符优先和 20 个词元上限。
- Point ID 为 `UUID.nameUUIDFromBytes("athena:knowledge:" + chunkId)`；payload 保存原始切片 ID、知识库、文档、版本和 profile 标识，以及索引文本。索引文本包含标题/定位上下文，正文主存储仍为 PostgreSQL。
- 文档词元保留每次出现，供 BM25 统计词频和长度；Jieba 与正则只对同一原文位置的相同词元合并。查询侧继续去重，并保留 20 个词元上限。
- 每路最多 40 条候选，混合请求由 Qdrant 使用默认 RRF 参数融合，最多返回 80 条。语义阈值只作用于语义 prefetch。单通道请求直接使用对应检索得分。
- `channels` 顶层表示执行的检索通道；混合命中的单条结果标记 `hybrid`，前端展示“混合检索”。融合分数和旧 Java RRF 数值不同，不应跨版本比较绝对分数。

## 一致性与失败处理

搜索先从 PostgreSQL 读取可见活动版本 ID，作为两路 Qdrant 查询的过滤条件。取回候选后再次校验知识库权限、活动版本和删除状态，并从 PostgreSQL 取正文。旧版本的详情仍可按历史引用访问，已删除文档不返回详情。

入库分为切片落库、远程写索引、短事务发布三个阶段。`knowledge_index_staging` 仅保存待发布切片的 JSON 向量及生成向量时的标题，成功发布后删除。关键词文本始终按当前分词规则从已持久化切片构建。V6 删除了不再读取的 staging `index_text` 列，并移除了 Worker 的重复分词和写入逻辑。重试读取已有切片及 staging，不重新解析或更换切片 ID。Qdrant 写入成功但发布失败时，新切片仍不在可见活动版本列表中。

重命名投递 `reindex` 任务，同一版本的待处理重命名任务合并。任务读取最新标题；提交前再次检查标题，发生变化时重试。新版本发布同时投递旧版本索引清理任务。文档/知识库软删除立即阻断搜索，并持久化清理任务；Qdrant 和对象存储删除异常均进入任务重试。任务沿用已有最多三次尝试机制，失败任务可通过数据库查看错误码后人工处理。

Embedding 故障时，Qdrant 仍执行关键词检索；Qdrant 故障返回 `knowledge_search_unavailable`；Rerank 故障保留 Qdrant 排序并返回 `rerank_unavailable`。不兼容 profile 的切片只参与关键词检索。

## 当前部署与历史数据升级

知识库已经完整切换到 Qdrant，V5 位于默认的 `classpath:db/migration`，启动后自动删除 `knowledge_chunks.search_document`、`knowledge_chunks.embedding` 及其两个检索索引。无需额外 Flyway location 或启用开关。历史 V1 不修改；初始建库仍需 PostgreSQL vector 扩展，运行检索不再使用它。

2026-12-08 本机主库切换：先备份 public schema，停写核对任务后将原有 4 个活动切片回填到 `athena_knowledge_development` 并逐条核验，再启动默认迁移和新后端。已核实旧检索列及索引删除，原有切片 ID/正文/定位的联合校验值保持一致；主库混合检索、重排、片段读取和内置检索工具验证通过。备份位于 `var/backups/qdrant-cutover/athena-public-before-qdrant.dump`，仅本机保存，不纳入 Git。

对其他尚未切换的旧环境，使用维护窗口：

1. 备份 PostgreSQL，保存部署镜像；暂停 API 写入及组织同步，等待所有知识任务结束，再停止旧后端和其他写进程。
2. 构建新镜像，先停留在 V4 完成新索引回填：

   ```sh
   docker compose run --rm backend cli knowledge-reindex --confirm-all-writers-stopped --page-size=100 --spring.flyway.target=4
   ```

3. 启动维护模式，使用默认 Flyway target 应用 V5、V6：

   ```sh
   ATHENA_KNOWLEDGE_MAINTENANCE=true ATHENA_KNOWLEDGE_WORKER_ENABLED=false ATHENA_RUN_WORKER_ENABLED=false docker compose up -d backend
   ```

4. 验证新检索、权限、引用和数据库列已删除，再清除上述维护/Worker 环境覆盖，执行 `docker compose up -d backend` 恢复读写。前端也需重新构建部署。

V5 后旧版本后端无法直接运行。需要回滚时，应停止写入、恢复切换前数据库备份并部署对应旧镜像，不能直接运行旧检索代码访问新 schema。

## 索引重建与恢复

已切换的环境直接执行：

```sh
docker compose run --rm backend cli knowledge-reindex --confirm-all-writers-stopped --page-size=100
```

命令不启动 HTTP 或 Worker，并拒绝存在 queued/retry/processing 知识任务的环境。必须先停止所有写入进程，且续跑期间保持停写及同一数据库/collection。切片正文、ID 和来源定位保持原样；兼容当前 profile 的切片通过现有 Embedding 服务生成向量，不兼容 profile 只建立关键词索引并报告 incompatible 数量。工具不再探测或读取旧 PostgreSQL 检索列。

每批成功后输出 `after_chunk_id`，可使用 `--after-chunk-id=<最后成功ID>` 续跑，也可从头幂等执行。最后分页核验全部活动切片的 Qdrant 点均存在，输出 `knowledge_reindex_verified active_chunks=...`。collection 总点数可能含待清理旧版本，不能代替活动切片核验。

仓库 compose 已透传 Qdrant、维护开关和 Worker 开关。自定义 compose 同样需要显式透传。

### 仅刷新关键词索引文本

分词规则更新后，无需重新生成稠密向量。停写并等待知识任务结束后执行：

```sh
docker compose stop backend
docker compose run --rm backend cli knowledge-reindex --keywords-only --confirm-all-writers-stopped
docker compose up -d backend
```

该模式先核验切片点存在，再通过 Qdrant `set_payload` 只更新 `index_text`，不会调用 Embedding、替换向量或覆盖其他 payload 字段。仍支持分页检查点和幂等续跑；若缺少点，会失败而不会默默创建没有向量的新点。

2026-12-08 已使用该模式刷新主库的 4 个活动切片；逐点比对确认 ID、词汇集合、稠密向量和其他 payload 字段均未改变，4 个切片的词频已恢复。更新前后点数据及核验结果保存于 `var/backups/qdrant-frequency/`，不纳入 Git。

## 验证与观察

```sh
JAVA_HOME=$(/usr/libexec/java_home -v 21) \
QDRANT_TEST_URL=http://127.0.0.1:16333 \
mvn -f backend/pom.xml test
```

真实集成测试创建独立 PostgreSQL schema 和 Qdrant collection，保留样例供复核，不修改现有业务数据。需有 PostgreSQL、Qdrant 1.20.3 和 BGE-M3 服务；未设置 `QDRANT_TEST_URL` 时跳过真实集成测试。数据库连接和模型地址复用 application.yml 及其环境变量。

测试覆盖真实 BM25、Cosine/RRF、重复回填、活动版本过滤、个人数据隔离、profile 不兼容、旧引用读取、staging JSON 映射、V5 后重建，以及远程写入完成后发布失败的实际任务重试、重命名任务合并、旧版本清理失败重试、文档删除清理和真实内置检索工具的关键词降级。质量数据在 `backend/src/test/resources/knowledge/qdrant-quality-cases.json`，包含 30 条查询；报告生成到 `backend/target/qdrant-quality-report.json`。**样例由 Agent 编写，尚待人工确认，不能代替人工标注数据集验收。** 耗时比较只包含数据库检索请求，不包含模型、Rerank 或 HTTP 端到端耗时。

运行日志包含查询耗时、候选数、复核淘汰数、任务 ID、任务类型、错误码和是否可重试，不输出正文、向量或凭据。监控 failed/retry 任务和持续的 Qdrant 查询失败；修复依赖后按错误原因恢复任务。
