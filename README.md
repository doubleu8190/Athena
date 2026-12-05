# Athena Golang — 企业内部 AI 智能工作台（Go 1.26 复刻版）

本目录以现有 Go 后端为基础，对齐 Athena_Java 的 `a8cb4fb0` 版本。前端源码和 MCP 示例服务直接从 Java 项目复制。Go API、Run Worker、知识库 Worker 分别使用同一个 Go 二进制的不同子命令。

已移植逐轮推理持久化与读取、SSE 快照、任务历史分页、工具步骤详情、沙盒脚本审批与产物回收、可选远程重排和技能指南读取。Go Worker 已支持异步子代理、会话压缩，以及通过远程隔离沙盒执行技能包脚本。部分 API 边界和 Java 运行时选项仍需逐项对照。

## 核心技术栈

| 层级 | 技术选型 | 说明 |
| --- | --- | --- |
| **Web / SSE** | `Gin` | REST API、SSE 实时流、前置鉴权/同源校验与上传准入中间件 |
| **持久化与向量** | `GORM` + `pgx/v5` + `pgvector-go` | GORM 持久化模型、`FOR UPDATE SKIP LOCKED` 队列抢占、HNSW 混合检索 |
| **数据库迁移** | `golang-migrate/v4` (`go:embed`) | 内嵌初始 Schema、MCP 结果标签、推理轮次和审批哈希迁移 |
| **缓存与事件** | `go-redis/v9` | Run SSE 增量 Pub/Sub、原子 Lua 登录限流、OAuth 一次性 `state` |
| **对象存储** | `minio-go/v7` | 统一单桶按 `knowledge/`、`session-files/`、`skills/` 前缀隔离 |
| **加密与密码** | `crypto/aes` (GCM) + `x/crypto/argon2` | 与 Python `cryptography` / `pwdlib` 双向字节级互通 |
| **文档解析与分词** | `excelize/v2` + `ledongthuc/pdf` + `gse` + `archive/zip` | 纯 Go 解析 PDF/DOCX/XLSX/PPTX 与中文分词；预留可插拔 `OCRProvider` |
| **MCP & LLM** | 纯 Go JSON-RPC 2.0 (HTTP & stdio) + OpenAI SSE 客户端 | 零 CGO 支持流式推理、增量 Tool Calls 与本地/远程 MCP 工具 |

## 目录结构

Go 后端对应 Java 的 Maven 源码目录。业务包按领域组织，API、持久化实体、服务与 Worker 均放入对应领域。

```text
Athena_Golang/
├── backend/
│   ├── go.mod
│   └── src/
│       ├── main.go
│       ├── auth/{api,entity,service}/
│       ├── knowledge/{client,api,entity,pipeline,service,worker}/
│       ├── run/{api,entity,service,worker}/
│       ├── security/{crypto,filter}/
│       ├── …                           # 其他领域和公共包
│       └── resources/db/migration/
├── frontend/
├── mcp_servers/
├── sandbox/
├── docker/
├── scripts/
├── docs/
├── compose.yml
├── compose.test.yml
└── compose.sandbox.yml
```

业务包直接位于 `src`。单元测试和外部测试均以 `*_test.go` 放在对应源码包目录。

## 统一二进制子命令

```bash
# 构建统一二进制
cd backend && go build -o ./target/athena ./src

# 服务与迁移命令
./target/athena migrate              # 执行内嵌 SQL 数据库迁移
./target/athena api                  # 启动 HTTP/SSE API 服务（默认 0.0.0.0:8000）
./target/athena worker               # 启动 Run 异步执行 Worker
./target/athena knowledge-worker     # 启动知识库解析与向量索引 Worker

# 运维 CLI 命令
printf '%s\n' '<至少12位密码>' | ./target/athena bootstrap-super-admin --email admin@example.com --password-stdin --display-name "系统超管"
./target/athena promote-admin --email user@example.com
./target/athena sync-feishu-org
./target/athena file-maintenance     # 支持 --execute --confirm-all-writers-stopped
```

## 部署隔离沙盒

使用 `compose.sandbox.yml` 构建 `sandbox-runtime` 并启动 `sandbox-gateway`。在业务 Worker 中设置 `ATHENA_SANDBOX_TOOL_ENABLED=true`、`ATHENA_SANDBOX_MODE=remote` 和可访问的 `ATHENA_SANDBOX_ENDPOINT`。网关与 Worker 使用相同的 `ATHENA_SANDBOX_AUTH_TOKEN`。审批卡展示完整脚本，Worker 执行前再次核验审批摘要。产物保存到会话的对象存储空间。

Go 版使用独立的 Compose 项目名和应用镜像名。与 Java 版并行部署时，通过环境变量给前端、沙盒及测试基础设施分配不同的宿主机端口，并使用各自的测试数据库和存储桶。

## 测试与验证

```bash
cd backend
go vet ./...
go test -count=1 -race ./...
```
