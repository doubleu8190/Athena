# Athena RAG 评测系统（Langfuse v3 + Ragas）

本目录提供独立于 Athena 主进程的 RAG 评测工程，包含自托管 Langfuse v3 栈与轻量 Python 评测执行器（`eval/runner`）。

Langfuse 复用 `infra/` 提供的 PostgreSQL、Redis、MinIO、ClickHouse 基础服务，并与 Athena 主业务按资源级逻辑隔离：
- PostgreSQL：独立数据库 `langfuse`（`POSTGRES_EVAL_DB`）
- MinIO：独立桶 `langfuse`（`MINIO_EVAL_BUCKET`）
- Redis：独立逻辑库 `db 2`（`REDIS_EVAL_DB`）
- ClickHouse：独立数据库 `langfuse`（`CLICKHOUSE_EVAL_DB`）

## 1. 启动 Langfuse 平台

推荐直接通过仓库根目录脚本一并启动基础设施、Athena 与 Langfuse：

```bash
cp eval/.env.example eval/.env
# 在 eval/.env 中填入与 docker_volume/athena/secrets/ 一致的凭据与 Langfuse 必填密钥
./start.sh
```

`start.sh` 通过 `--env-file` 分别加载各模块自己的 `.env`（根目录 `.env`、`infra/.env`、`eval/.env`），不再读取 `secrets/` 或向子进程注入环境变量。如需跳过 Langfuse，可传入 `./start.sh --skip-eval`。

如需单独启动 Langfuse（前提：`infra` 已启动并完成初始化）：

```bash
cp eval/.env.example eval/.env
# 在 eval/.env 中填入与 docker_volume/athena/secrets/ 一致的凭据与 Langfuse 必填密钥
docker compose -f eval/compose.yml --env-file eval/.env up -d
```

访问 `http://localhost:3000`，使用管理员账号登录。

## 2. 配置 Athena 后端 OTLP 上报

在根目录 `.env` 中开启（默认 `ATHENA_OTLP_ENABLED=false`）：

```env
ATHENA_OTLP_ENABLED=true
ATHENA_OTLP_ENDPOINT=http://langfuse-web:3000/api/public/otel/v1/traces
ATHENA_OTLP_AUTHORIZATION_HEADER=Basic <base64(LANGFUSE_PUBLIC_KEY:LANGFUSE_SECRET_KEY)>
```

## 3. 安装 Python Runner

```bash
cd eval/runner
python3 -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
```

运行 `testset_gen` 或未指定 `--skip-ragas` 的 `run_experiment` 时，需分别配置 LLM 与 Embedding 环境变量（各自独立，不共享 `base_url` 或 `api_key`）：

- LLM：`RAGAS_LLM_BASE_URL`、`RAGAS_LLM_API_KEY`、`RAGAS_LLM_MODEL`
- Embedding：`RAGAS_EMBEDDING_BASE_URL`、`RAGAS_EMBEDDING_API_KEY`、`RAGAS_EMBEDDING_MODEL`

## 4. 合成测试集并推送至 Langfuse Dataset

```bash
python -m athena_eval.testset_gen \
  --docs-dir /path/to/eval-docs \
  --dataset-name rag-hr-golden-v1 \
  --testset-size 20
```

## 5. 执行多变体 A/B 实验

```bash
python -m athena_eval.run_experiment \
  --config eval/configs/rag_ab_example.yaml \
  --strict-corpus
```

仅执行确定性指标（跳过 Ragas LLM Judge）：

```bash
python -m athena_eval.run_experiment \
  --config eval/configs/rag_ab_example.yaml \
  --skip-ragas
```

## 6. 运行指标与归因测试

```bash
pytest eval/runner/tests
```
