# Athena Enterprise Agent Platform (Java 21 + Spring Boot 3.4)

Athena 是一个企业级 Agent 对话、工作流、工具治理与知识库平台。本仓库为 Athena v2 的 **Java 21 + Spring Boot 3.4** 复刻版本，后端采用单进程一体化部署（Web API + Flyway 数据库迁移 + RunWorker + KnowledgeWorker + 离线运维 CLI），前端与测试 MCP Server 复用自 Athena v2。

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
# 填写生产数据库、Redis、MinIO、Embedding 与 ATHENA_MCP_SECRET_KEY
docker compose --env-file .env.prod up -d
```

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
