# Athena Enterprise Agent Platform (Java 21 + Spring Boot 3.4)

Athena 是一个企业级 Agent 对话、工作流、工具治理与知识库平台。后端采用 **Java 21 + Spring Boot 3.4** 单进程一体化部署（Web API + Flyway 数据库迁移 + RunWorker + KnowledgeWorker + 离线运维 CLI），配套前端与测试 MCP Server。

## 技术架构

- **后端 (`backend/`)**:
  - **语言与框架**: Java 21 (Virtual Threads), Spring Boot 3.4.3, MyBatis-Plus 3.5.9
  - **数据库与迁移**: PostgreSQL 16+ (`pgvector` 0.8+), Flyway (`db/migration`)
  - **缓存与流传输**: Redis 7+ (认证限流、一次性 OAuth state、Run SSE 事件流)
  - **对象存储**: MinIO / S3 单私有桶按前缀隔离 (`session-files/`, `knowledge/`, `skills/`, `skill-logs/` 等)
  - **核心模块**: `auth`, `org`, `access`, `project`, `session`, `run`, `llm`, `mcp`, `tool`, `skill`, `subagent`, `systemprompt`, `file`, `knowledge`, `cli`
- **前端 (`frontend/`)**:
  - React + TypeScript + Vite + Nginx 反向代理（支持 SSE 流式无缓冲透传与 SPA 路由回退）
- **测试 Mock MCP Server (`mcp_servers/`)**:
  - 本地集成测试与 Docker 测试栈使用的 stdio/HTTP Mock MCP Server

## 本地开发

### 1. 启动基础设施依赖 (PostgreSQL + Redis + MinIO)

```bash
python3 scripts/bootstrap-test-secrets.py
docker compose -f compose.test.yml up -d
```

### 2. 后端编译与运行

```bash
cd backend
mvn test
mvn spring-boot:run
```

后端默认监听 `http://127.0.0.1:8000`，存活探针为 `GET /health`。环境变量兼容 `ATHENA_*`（由 `AthenaEnvironmentPostProcessor` 自动映射为 Spring Boot 属性与 JDBC 连接串）。

### 3. 前端本地开发

```bash
cd frontend
npm ci
npm run dev
```

## Docker Compose 全栈启动

### 一键测试环境

```bash
cp docker/test.env.example docker/test.env
# 在 docker/test.env 中配置 ATHENA_EMBEDDING_BASE_URL
python3 scripts/bootstrap-test-secrets.py
scripts/test-docker.sh up
```

### 生产环境部署

```bash
cp .env.example .env.prod
# 填写生产数据库、Redis、MinIO、Embedding、ATHENA_MCP_SECRET_KEY 与 ATHENA_SANDBOX_AUTH_TOKEN
docker compose --profile sandbox-image build sandbox-runtime
docker compose --env-file .env.prod up -d
```

若线上将沙盒部署在独立宿主机/节点（推荐），可在沙盒节点运行 [compose.sandbox.yml](compose.sandbox.yml)：

```bash
docker compose -f compose.sandbox.yml --profile sandbox-image build sandbox-runtime
ATHENA_SANDBOX_AUTH_TOKEN=<shared-token> ATHENA_SANDBOX_BIND_ADDR=<private-ip> docker compose -f compose.sandbox.yml up -d --build
```

业务端将 `ATHENA_SANDBOX_ENDPOINT` 指向独立沙盒节点地址（如 `http://<private-ip>:8090`）即可。

## 隔离沙盒执行架构 (`sandbox/`)

- **架构拓扑**：`backend` 通过 `ATHENA_SANDBOX_ENDPOINT`（测试混部时走内部网络 `sandbox-control-net`，线上分部署时直连独立沙盒节点）调用 Go 编写的无业务密钥网关 `sandbox-gateway`；网关直连宿主机 `/var/run/docker.sock`，为每次脚本执行拉起一次性断网短命容器 (`athena-sandbox-runtime:latest`)。
- **沙盒安全性**：执行容器强制 `--network=none`、`--read-only`、`--cap-drop=ALL`、`no-new-privileges`、非 root (`1000:1000`)、内存/CPU/PID/文件大小硬限额，并将 `/workspace` 挂载于限额 `tmpfs`（默认 256 MiB）避免耗尽宿主机磁盘；Linux 宿主机安装 gVisor 后可设置 `ATHENA_SANDBOX_OCI_RUNTIME=runsc` 启用用户态内核强隔离。
- **运行时与能力**：预装 Python 3.12 数据分析与文档栈（`numpy`/`pandas`/`scipy`/`matplotlib`/`seaborn`/`openpyxl`/`pypdf`/`python-docx` 等）、Bash 与 Node.js，同时支持 Skill 多语言脚本 (`skill_execute`) 与 Agent 即时代码执行 (`sandbox_execute`)，输入文件挂载至 `/workspace/inputs/`，写入 `/workspace/outputs/` 的产物自动持久化至会话文件。
- **核心配置 (`ATHENA_SANDBOX_*`)**：`ATHENA_SANDBOX_MODE=remote`（生产护栏强制；本地 `mode=local` 时自动关闭 `sandbox_execute` 防止在宿主机 JVM 进程内运行模型即时脚本）、`ATHENA_SANDBOX_ENDPOINT`、`ATHENA_SANDBOX_AUTH_TOKEN`、`ATHENA_SANDBOX_TOOL_ENABLED`、`ATHENA_SANDBOX_TOOL_REQUIRES_APPROVAL`、`ATHENA_SANDBOX_TIMEOUT_SECONDS`、`ATHENA_SANDBOX_MAX_TIMEOUT_SECONDS`。

## 离线运维 CLI (`com.athena.cli`)

通过 `--athena.cli=<subcommand>` 或容器入口 `cli <subcommand>` 启动时，应用自动禁用 Tomcat 与后台 Worker，执行完毕后返回对应退出码：

```bash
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
