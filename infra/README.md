# Athena Infra (`infra/`)

Athena 统一仓库的本地与测试基础设施编排目录，统一管理：
- `postgres`（PostgreSQL 18 + pgvector 0.8.7，端口 `127.0.0.1:5432`）
- `redis`（Redis 7.4.7，端口 `127.0.0.1:6379`，默认 `--maxmemory 512mb --maxmemory-policy volatile-lru`，可通过 `REDIS_MAXMEMORY`、`REDIS_MAXMEMORY_POLICY` 覆盖）
- `minio` & `minio-init`（MinIO + 自动初始化桶，端口 `127.0.0.1:9000` / `9001`）
- `clickhouse`（ClickHouse 24.8，HTTP 端口 `127.0.0.1:8123`，Native 端口 `127.0.0.1:9100`，默认数据库 `langfuse`）
- `sandbox-gateway` & `sandbox-runtime`（隔离沙盒编排网关，端口 `127.0.0.1:8090`）
- `ocr`（独立无状态 PaddleOCR 识别服务，端口 `127.0.0.1:8095`，模型缓存挂载至 `../../docker_volume/athena/data/ocr-models`）

持久化数据与密钥统一存放在外部数据目录（默认 `../../docker_volume/athena/`），实现**代码与数据彻底分离**。

## 目录结构

```text
infra/
├── compose.yml                  # 统一编排 postgres、redis、minio、minio-init、clickhouse、sandbox-gateway、ocr
├── docker/                      # 中间件镜像构建上下文（postgres, minio, minio-init, clickhouse）
├── ocr/                         # PaddleOCR 识别微服务源码与 Dockerfile
├── sandbox/                     # 沙盒编排网关 (Go) 与沙盒运行时镜像
├── scripts/
│   ├── infra.sh                 # 一键 up / down / status / logs
│   └── bootstrap-secrets.py     # 初始化外部数据目录中的 15 个 secrets（含 6 个 Langfuse secrets）
└── .env.example                 # 可选环境变量模板
```

## 快速使用

```bash
# 1. 启动共享基础设施（自动校验/初始化 ../../docker_volume/athena/secrets）
./scripts/infra.sh up

# 2. 查看状态
./scripts/infra.sh status

# 3. 停止容器（不删除挂载数据）
./scripts/infra.sh down
```

## 与业务模块对接

在 `../backend` 中配置共享凭据（来自 `../../docker_volume/athena/secrets/`）与 `ATHENA_SANDBOX_ENDPOINT=http://host.docker.internal:8090`，即可在 `backend/` 目录下直接通过 `docker compose up -d --build` 启动后端服务。

## Qdrant 知识库检索

`docker compose up -d --build qdrant` 启动 Qdrant 1.20.3，REST 仅绑定本机 6333。
后端配置 `ATHENA_QDRANT_URL`、`ATHENA_QDRANT_COLLECTION`、`ATHENA_QDRANT_API_KEY`；开发和测试必须使用独立 collection。
`ATHENA_QDRANT_API_KEY` 由环境注入，不提交到仓库。

数据位于统一数据目录的 `data/qdrant`，快照位于 `snapshots/qdrant`。
备份：对每个 collection 调用 `POST /collections/{collection}/snapshots`，完成后将对应快照复制到独立备份介质；PostgreSQL 和 MinIO 同时保留备份。
恢复：使用 Qdrant collection snapshot recovery API 恢复到独立 collection，校验数量及抽样查询后切换后端 collection 配置。不要在线复制正在写入的 storage 目录作为一致性备份。
完整迁移与恢复步骤见 [docs/qdrant-knowledge-cutover.md](../docs/qdrant-knowledge-cutover.md)。
