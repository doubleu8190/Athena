# Athena 企业级 Agent 平台

Athena 提供项目与会话管理、流式 Agent 对话、工具审批和知识库。Java 21 + Spring Boot 3.4 后端在同一进程中运行 Web API、Flyway、RunWorker 和 KnowledgeWorker，也可独立以 CLI 模式启动。React 18 + TypeScript 前端在开发环境使用 Vite，在容器中由 Nginx 同源托管并代理 API 和 SSE。

## 主要能力

- **对话与运行** — 提供多厂商 LLM 网关，支持 `OpenAI 标准协议`（`chat_completions`）、`Anthropic 标准协议`（`anthropic_messages`），支持供应商管理、上游模型目录同步、模型限流（`max_rpm`）、流式正文和思考、工具调用、上下文压缩及用量记录。RunWorker 从 PostgreSQL 队列领取任务，通过租约和执行代次控制状态写入。SSE 使用 Redis Streams 缓存增量，支持断线续传和从持久化快照恢复。
- **项目与会话** — 支持项目指令、默认技能、关联知识库，以及会话附件与生成文件的预览和下载。个人偏好页可管理手动记录和通过 `save_user_memory` 保存的记忆。
- **工具与权限** — 管理后台支持配置 LLM 供应商、模型与压缩策略、系统提示词、MCP 服务、工具管理（审批策略与结果摘要模板）、企业与部门技能、子智能体以及评测系统。主对话只负责需求澄清、子智能体调度与结果汇总，业务工具（MCP、知识库、Skill 与沙盒）仅授权给子智能体。会话可在等待用户输入或工具审批后继续运行。系统支持身份参数自动绑定（`athena.security.identity-bound-params`）及工具重试与熔断机制。
- **知识库** — 文档由 KnowledgeWorker 异步解析、切片并索引。Qdrant 执行 BM25、向量检索和 RRF 融合，Java 负责 Jieba 分词、调用 Embedding 和 Rerank 服务以及组装上下文。PostgreSQL 保存文档版本和切片，MinIO/S3 保存原文件，PaddleOCR 提供文档 OCR 识别。

## 仓库结构

| 目录 | 用途 |
| --- | --- |
| [backend/](backend/) | Java 后端、Flyway 迁移、Worker、运维 CLI 和容器配置 |
| [frontend/](frontend/) | Web 前端、Vite 开发服务器和 Nginx 容器配置 |
| [infra/](infra/) | PostgreSQL 18 + pgvector、Qdrant 1.20.3、Redis 7.4、MinIO、隔离沙盒网关和 PaddleOCR |
| [mcp_servers/](mcp_servers/) | 本地联调和测试用 Python stdio MCP Server（含 `enterprise_recruitment` 与 `enterprise_payroll`） |
| [docs/](docs/) | 设计文档、数据库表结构、运维切换及场景测试集 |
| [compose.yml](compose.yml) / [start.sh](start.sh) | 全栈一键编排与启动脚本 |

## 本地开发

需要 Docker（含 Compose 插件）、Python 3、JDK 21、Maven，以及 Node.js 22 和 npm。以下命令从仓库根目录执行。

### 1. 启动基础设施并读取开发凭据

```bash
./infra/scripts/infra.sh up
./infra/scripts/infra.sh status
```

等待依赖容器就绪。首次启动会在外部数据目录生成凭据，默认路径相对仓库根目录为 `../docker_volume/athena/secrets/`。后端需使用同一套凭据。若通过 `infra/.env` 修改了 `ATHENA_DATA_DIR`，将下面的路径改为实际目录（相对路径以 `infra/` 为基准）。

```bash
secrets_dir=../docker_volume/athena/secrets
export ATHENA_DATABASE_USERNAME="$(cat "$secrets_dir/postgres_user")"
export ATHENA_DATABASE_PASSWORD="$(cat "$secrets_dir/postgres_password")"
export ATHENA_STORAGE_ACCESS_KEY="$(cat "$secrets_dir/minio_root_user")"
export ATHENA_STORAGE_SECRET_KEY="$(cat "$secrets_dir/minio_root_password")"
export ATHENA_MCP_SECRET_KEY="$(cat "$secrets_dir/mcp_secret_key")"
export ATHENA_SANDBOX_AUTH_TOKEN="$(cat "$secrets_dir/sandbox_auth_token")"
export ATHENA_OCR_API_KEY="$(cat "$secrets_dir/ocr_api_key")"
```

如修改了数据库名、对外端口、存储桶或 Qdrant API Key，也要据此覆盖 [application.yml](backend/src/main/resources/application.yml) 中对应的连接配置。

### 2. 启动后端和前端

在已导出凭据的终端启动后端，然后在另一终端启动前端。

```bash
mvn -f backend/pom.xml spring-boot:run
```

```bash
cd frontend
npm ci
npm run dev
```

- 前端默认地址为 `http://localhost:5173`。Vite 将 `/api` 代理到 `http://127.0.0.1:8000`，可通过 `VITE_API_PROXY_TARGET` 覆盖。
- 后端存活探针为 `GET /health`，OpenAPI 文档位于 `GET /v3/api-docs`，Swagger UI 位于 `/swagger-ui/index.html`。
- 首次登录前可用下文的 `bootstrap-super-admin` 创建本地管理员。登录后先进入“管理后台 → LLM 供应商”创建供应商并同步或配置模型，再进入“管理后台 → 模型与压缩策略”启用并设为默认模型，然后发起对话。
- 知识库向量索引需要单独提供 Embedding 服务（`ATHENA_EMBEDDING_*`）。可通过 `ATHENA_RERANK_*` 配置重排服务。

### 测试环境账号选择登录与业务 MCP 联动

非生产环境设置 `ATHENA_AUTH_MOCK_ENABLED=true` 后，后端启动时会幂等预置 5 个测试部门、6 个平台测试账号（`MOCK001`–`MOCK006`，覆盖 `super_admin`、`dept_admin`、`member`）与 12 个场景角色测试账号（4 个招聘角色账号 `U9002`、`U9003`、`U9009`、`U9012`；8 个薪酬角色账号 `P9001`–`P9005`、`P9007`–`P9009`）。场景角色账号的 `employee_no` 与对应 MCP 的身份参数一致；`athena.security.identity-bound-params` 会将已登录用户的 `employee_no` 自动绑定到 `operator_id`、`operator_no`、`auditor_no`、`applicant_no`、`requester_no` 等参数，模型不可见。登录页会默认跳转到 `/select-account`，按平台角色列出所有启用账号（包括已有账号）；点击任一账号即可建立真实会话。退出登录后也会回到该页面。

账号选择页保留“使用邮箱密码登录”入口，跳转到 `/login?local=1`。`ATHENA_ENV=production` 时测试账号选择接口不可用，即使环境变量设为 `true`；生产环境的普通登录仍使用 `/login`。`ATHENA_AUTH_MOCK_ENABLED` 在根目录 `compose.yml` 中透传给后端。

- **招聘系统 MCP（`mcp_servers/enterprise_recruitment`）**：提供 8 个 Profile（共 55 个工具，含集中式状态机约束）。根目录 `compose.yml` 会只读挂载 `mcp_servers/`；`start.sh` 在 `ATHENA_AUTH_MOCK_ENABLED=true` 时自动初始化招聘状态并执行 `mcp_servers/enterprise_recruitment/athena_integration.py`，幂等注册 8 个 MCP Server 与只读子智能体 `recruitment-analytics-auditor`。详见 [测试环境招聘 MCP 联动](mcp_servers/README.md#测试环境招聘-mcp-联动)。
- **薪酬系统 MCP（`mcp_servers/enterprise_payroll`）**：提供 2 个只读 Profile（`payroll_audit` 8 个工具、`comp_analytics` 7 个工具，共 15 个工具）。可通过以下命令幂等注册 2 个 MCP Server 与 2 个只读子智能体（`payroll-variance-auditor`、`comp-analytics-auditor`）：

```bash
python3 mcp_servers/enterprise_payroll/athena_integration.py --athena-url http://127.0.0.1:8000
```

## Docker Compose 启动

### 一键启动（推荐）

在仓库根目录准备 `.env` 文件（包含数据库、Redis、MinIO、Qdrant、MCP、沙盒及 OCR 等连接配置）后，执行：

```bash
./start.sh
```

需要重新构建镜像时追加 `--build`（或 `-b`）。脚本会依次启动 `infra/compose.yml` 中的基础设施并等待健康检查通过，再拉起根目录 `compose.yml` 中的 `backend`（默认端口 `8000`，可用 `BACKEND_PORT` 覆盖）和 `frontend`（默认端口 `8081`，可用 `FRONTEND_PORT` 覆盖）。若 `.env` 中设置了 `ATHENA_AUTH_MOCK_ENABLED=true`，脚本还会自动初始化招聘系统状态并注册招聘 MCP。

### 独立 Compose 启动

先按本地开发步骤启动基础设施并导出凭据。后端和前端使用各自的 Compose 项目。默认通过 `host.docker.internal` 访问宿主机映射端口。部署时需确认容器可达各依赖。如果宿主机只向回环地址发布依赖端口，且该地址对容器不可达，可使用宿主机运行后端，或为容器配置共享网络及对应的依赖地址。

后端 Compose 需要显式传入凭据。例如在 `backend/compose.override.yaml` 中配置以下环境变量，让容器继承当前终端已导出的值。

```yaml
services:
  backend:
    environment:
      - ATHENA_DATABASE_USERNAME
      - ATHENA_DATABASE_PASSWORD
      - ATHENA_STORAGE_ACCESS_KEY
      - ATHENA_STORAGE_SECRET_KEY
      - ATHENA_MCP_SECRET_KEY
      - ATHENA_SANDBOX_AUTH_TOKEN
      - ATHENA_OCR_API_KEY
```

```bash
(cd backend && docker compose up -d --build)
(cd frontend && docker compose up -d --build)
curl -fsS http://127.0.0.1:8000/health
```

后端宿主机端口默认为 `8000`，可用 `BACKEND_PORT` 覆盖。前端宿主机端口默认为 `80`，可用 `PORT` 覆盖。若修改后端端口，需同时将前端的 `ATHENA_BACKEND_UPSTREAM` 指向对应的 `host:port`。

生产环境使用 `ATHENA_ENV=production`、HTTPS 和独立的凭据。通过 Compose 覆盖文件、容器平台环境变量或外部 Spring 配置注入生产设置，并配置远程沙盒（`ATHENA_SANDBOX_MODE=remote`）。数据库、对象存储及加密密钥等变量见 [application.yml](backend/src/main/resources/application.yml)。

## 隔离沙盒

基础设施脚本构建沙盒运行时镜像并启动 Go 网关。在 `ATHENA_SANDBOX_MODE=remote` 下，后端通过 `ATHENA_SANDBOX_ENDPOINT` 和 `ATHENA_SANDBOX_AUTH_TOKEN` 调用网关。网关通过 Docker 为每次执行创建一次性容器，禁用网络，使用只读根文件系统和非 root 用户，并限制 CPU、内存、进程数和工作区大小。

远程沙盒支持 Skill 脚本与 `sandbox_execute`，提供 Python、Bash 和 Node.js。输入位于 `/workspace/inputs/`，`/workspace/outputs/` 中符合限制的产物会保存为会话文件。后端默认使用 `local` 模式，此时 `sandbox_execute` 关闭。Linux 宿主机已安装并注册 gVisor 时，可在基础设施配置中设置 `ATHENA_SANDBOX_OCI_RUNTIME=runsc`。

## 运维 CLI

CLI 模式不启动 HTTP 服务或后台 Worker，执行完成后返回退出码。宿主机可以用 `java -jar` 加 `--athena.cli=<subcommand>`，容器内使用 `cli <subcommand>`。CLI 需使用与目标后端一致的连接配置。

宿主机首次创建管理员时，在已导出凭据的终端执行以下命令。`--password-stdin` 从标准输入读取一行 12–128 个字符的密码。

```bash
mvn -f backend/pom.xml -DskipTests package
java -jar backend/target/athena-backend-0.1.0-SNAPSHOT.jar \
  --athena.cli=bootstrap-super-admin --email=admin@example.com --password-stdin
```

使用容器部署时，在 `backend/` 下执行。

```bash
docker compose run --rm backend cli bootstrap-super-admin --email=admin@example.com --password-stdin
docker compose run --rm backend cli promote-admin --email=alice@example.com
docker compose run --rm backend cli sync-feishu-org
docker compose run --rm backend cli file-maintenance
```

`file-maintenance` 默认只扫描。确认所有写入端均已停止后，才使用 `--execute --confirm-all-writers-stopped` 回收对象。重建知识库索引使用 `knowledge-reindex`，具体步骤见 [Qdrant 切换与验证](docs/qdrant-knowledge-cutover.md)。

## 数据库升级与测试

Flyway 启动时自动应用 `backend/src/main/resources/db/migration/` 下的迁移脚本（当前包含至 `V18__add_llm_providers_and_protocol.sql`）。全新数据库仍需安装 `pgvector`，以执行历史 V1 迁移。旧版 PostgreSQL 知识库向 Qdrant 迁移、索引重建和备份恢复步骤见 [Qdrant 切换与验证](docs/qdrant-knowledge-cutover.md)。

```bash
mvn -f backend/pom.xml test
(cd frontend && npm ci && npm run lint && npm run typecheck && npm test && npm run build)
```

部分后端集成测试需要额外服务和环境变量，见 [Qdrant 验证说明](docs/qdrant-knowledge-cutover.md)。更多启动和工具使用说明见 [基础设施](infra/README.md)、[前端](frontend/README.md) 和 [MCP Server](mcp_servers/README.md)。
