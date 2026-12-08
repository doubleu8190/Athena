# Athena Enterprise Agent Platform (Java 21 + Spring Boot 3.4)

Athena 是一个企业级 Agent 对话、工作流、工具治理与知识库平台。后端采用 **Java 21 + Spring Boot 3.4** 单进程一体化部署（Web API + Flyway 数据库迁移 + RunWorker + KnowledgeWorker + 离线运维 CLI），配套前端与测试 MCP Server。

## 技术架构

- **后端 (`backend/`)**:
  - **语言与框架**: Java 21 (Virtual Threads), Spring Boot 3.4.3, MyBatis-Plus 3.5.9
  - **数据库与迁移**: PostgreSQL 16+（初始迁移仍需 pgvector）、Qdrant 1.20.3、Flyway (`db/migration`)
  - **缓存与流传输**: Redis 7+ (认证限流、一次性 OAuth state、Run SSE 事件流)
  - **对象存储**: MinIO / S3 单私有桶按前缀隔离 (`session-files/`, `knowledge/`, `skills/`, `skill-logs/` 等)
  - **核心模块**: `auth`, `org`, `access`, `project`, `session`, `run`, `llm`, `mcp`, `tool`, `skill`, `subagent`, `systemprompt`, `file`, `knowledge`, `cli`
  - **容器构建**: `backend/Dockerfile`、`backend/entrypoint.sh`、`backend/compose.yml`
- **前端 (`frontend/`)**:
  - React + TypeScript + Vite + Nginx 反向代理（支持 SSE 流式无缓冲透传与 SPA 路由回退，含 `frontend/Dockerfile`、`frontend/compose.yml`）
- **基础设施 (`infra/`)**:
  - 本地与测试基础设施编排（PostgreSQL + pgvector、Qdrant、Redis、MinIO、Sandbox Gateway & Runtime、PaddleOCR），持久化数据与凭据统一存放于外部 `../docker_volume/athena`（相对 `infra/` 为 `../../docker_volume/athena`）
- **测试 Mock MCP Server (`mcp_servers/`)**:
  - 本地集成测试与 Docker 测试栈使用的 stdio/HTTP Mock MCP Server

## 本地开发

### 1. 启动基础设施依赖 (PostgreSQL + Qdrant + Redis + MinIO + 沙盒网关 + OCR)

```bash
cd infra && ./scripts/infra.sh up
```

### 2. 后端编译与运行

```bash
cd backend
mvn test
mvn spring-boot:run
```

后端默认监听 `http://127.0.0.1:8000`，存活探针为 `GET /health`。所有环境变量均在 `application.yml` 中通过 `${ATHENA_*:默认值}` 占位符声明并支持覆盖。

### 3. 前端本地开发

```bash
cd frontend
npm ci
npm run dev
```

## Docker Compose 启动

各模块分别维护独立的 `compose.yml`：

### 1. 启动基础设施 (`infra/`)

```bash
cd infra && ./scripts/infra.sh up
```

### 2. 启动后端 (`backend/`)

基于 `application.yml` 默认本地测试配置构建启动（如需覆盖配置，可通过环境变量或独立 Spring Profile 传入）：

```bash
cd backend
docker compose up -d --build
```

生产环境请勿使用 `application.yml` 中的本地测试环境默认凭据，需通过容器平台环境变量或外部挂载的 Spring Profile（如 `application-prod.yml`）覆盖数据库、Redis、MinIO、Sandbox、OCR 及 `ATHENA_MCP_SECRET_KEY` 等配置后启动。若线上将沙盒部署在独立宿主机/节点，业务端将 `ATHENA_SANDBOX_ENDPOINT` 指向独立沙盒节点地址（如 `http://<private-ip>:8090`）即可。

### 3. 启动前端 (`frontend/`)

```bash
cd frontend
docker compose up -d --build
```

## 隔离沙盒执行架构

- **架构拓扑**：`sandbox-gateway` 与 `sandbox-runtime` 由 `infra/` 统一托管（线上分部署时直连独立沙盒节点）。`backend` 通过 `ATHENA_SANDBOX_ENDPOINT`（默认 `http://host.docker.internal:8090`）调用 Go 编写的无业务密钥网关 `sandbox-gateway`；网关直连宿主机 `/var/run/docker.sock`，为每次脚本执行拉起一次性断网短命容器 (`athena-sandbox-runtime:latest`)。
- **沙盒安全性**：执行容器强制 `--network=none`、`--read-only`、`--cap-drop=ALL`、`no-new-privileges`、非 root (`1000:1000`)、内存/CPU/PID/文件大小硬限额，并将 `/workspace` 挂载于限额 `tmpfs`（默认 256 MiB）避免耗尽宿主机磁盘；Linux 宿主机安装 gVisor 后可设置 `ATHENA_SANDBOX_OCI_RUNTIME=runsc` 启用用户态内核强隔离。
- **运行时与能力**：预装 Python 3.12 数据分析与文档栈（`numpy`/`pandas`/`scipy`/`matplotlib`/`seaborn`/`openpyxl`/`pypdf`/`python-docx` 等）、Bash 与 Node.js，同时支持 Skill 多语言脚本 (`skill_execute`) 与 Agent 即时代码执行 (`sandbox_execute`)，输入文件挂载至 `/workspace/inputs/`，写入 `/workspace/outputs/` 的产物自动持久化至会话文件。
- **核心配置 (`ATHENA_SANDBOX_*`)**：`ATHENA_SANDBOX_MODE=remote`（生产护栏强制；本地 `mode=local` 时自动关闭 `sandbox_execute` 防止在宿主机 JVM 进程内运行模型即时脚本）、`ATHENA_SANDBOX_ENDPOINT`、`ATHENA_SANDBOX_AUTH_TOKEN`、`ATHENA_SANDBOX_TOOL_ENABLED`、`ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL`、`ATHENA_SANDBOX_TIMEOUT_SECONDS`、`ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS`。

## 离线运维 CLI (`com.athena.cli`)

通过 `--athena.cli=<subcommand>` 或容器入口 `cli <subcommand>` 启动时，应用自动禁用 Tomcat 与后台 Worker，执行完毕后返回对应退出码：

```bash
cd backend

# 1. 创建或重置本地应急 super_admin（密码需 >= 12 位）
docker compose run --rm backend cli bootstrap-super-admin --email=admin@example.com --password-stdin

# 2. 将已有活跃用户提权为 super_admin
docker compose run --rm backend cli promote-admin --email=alice@example.com

# 3. 离线触发飞书通讯录组织树原子同步
docker compose run --rm backend cli sync-feishu-org

# 4. 停写窗口内扫描并回收孤立/过期对象存储文件（默认 dry-run）
docker compose run --rm backend cli file-maintenance
docker compose run --rm backend cli file-maintenance --execute --confirm-all-writers-stopped
```

## 知识库混合检索

Qdrant 负责 BM25、向量检索和 RRF；Java 保留 Jieba 分词、Embedding、Rerank 与上下文组装。现有数据库需要在维护窗口回填索引后切换，详见 [Qdrant 切换与验证](docs/qdrant-knowledge-cutover.md)。
