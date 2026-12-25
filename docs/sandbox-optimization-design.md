# Sandbox 功能优化设计文档

## 1. 背景与优化目标

基于当前仓库实现（`infra/sandbox/gateway/`、`infra/sandbox/runtime/`、`backend/src/main/java/com/athena/sandbox/`、`SandboxToolProvider.java`、`SkillScriptExecutor.java`），现有沙盒执行链路存在以下问题：

| 问题 | 现状 | 影响 |
| --- | --- | --- |
| 容器创建耗时叠加在请求路径 | 每次 `Execute` 同步调用 `CreateContainer` → `PutArchive` → `AttachContainer` → `StartContainer` | 单次短脚本执行需承担完整的容器创建延迟 |
| 大文件传输经 JSON Base64 全量缓冲 | `RemoteHttpSandboxClient` 将输入文件、技能包与产物做 Base64 编解码并全量读入内存；Gateway 在内存中构建完整 `tarBytes` 与 `stdoutTar` | 传输体积膨胀约 33%，大文件场景下 Backend 与 Gateway 内存峰值高 |
| 单镜像与单一资源配额 | `Config` 仅配置单一 `RuntimeImage`、`MemoryMB`、`CPUs`、`WorkspaceMB` | 轻量脚本与数据分析任务共用同一资源上限和依赖镜像 |
| 并发控制仅限全局 | Gateway 通过单一信号量 `sem`（`MaxConcurrency`）控制并发 | 单一用户可占满全局沙盒槽位，阻塞其他用户请求 |

本次优化目标：

1. **降低创建延迟**：引入按 Profile 隔离的 Pre-created 预热一次性容器池，零空闲内存占用，用完即毁。
2. **消除 Base64 膨胀与全量内存拷贝**：新增 `POST /v2/execute` 二进制 Multipart 流式协议，保持 Gateway 零对象存储凭证。
3. **支持多镜像与资源分级**：在完全断网（`NetworkMode: "none"`）边界下，通过 Gateway Profile 配置实现镜像、资源配额与预热池大小的分级管理，并暴露发现接口。
4. **引入租户/用户级并发隔离**：在全局并发上限之外增加单用户并发上限，避免单用户耗尽全局槽位。

---

## 2. 总体架构与数据流

```mermaid
flowchart LR
    LLM["LLM / Skill 执行器"] --> Backend["Athena Backend (Java)"]
    Backend -- "GET /v1/profiles\n(X-Sandbox-Token)" --> GW["Sandbox Gateway (Go)"]
    Backend -- "POST /v2/execute\nmultipart/form-data\n(metadata + 二进制文件流)" --> GW
    GW -- "multipart/mixed\n(metadata + 二进制产物流)" --> Backend
    GW --> Admission["AdmissionController\n(请求数与字节预算)"]
    Admission --> OwnerLim["OwnerConcurrencyLimiter\n(单用户并发槽位)"]
    OwnerLim --> GlobalSem["全局信号量\n(MaxConcurrency)"]
    GlobalSem --> Pool["Profile 预热池\n(Pre-created 容器队列)"]
    Pool -- "池空时回退" --> DockerCreate["Docker CreateContainer"]
    Pool -- "命中池内容器" --> DockerExec["PutArchive (流式 tar)\n-> Attach -> Start -> Wait"]
    DockerCreate --> DockerExec
    DockerExec --> Destroy["RemoveContainer + 异步补池"]
    GW -. "零对象存储凭证" .- Storage["Backend ObjectStorageService"]
```

核心约束：

- 容器保持 `NetworkMode: "none"`、`ReadonlyRootfs: true`、`CapDrop: ["ALL"]`、`no-new-privileges:true` 及非 root 用户 `1000:1000`。
- Gateway 不持有任何 MinIO/S3 凭证；输入与产物经 Backend 与 Gateway 之间直接 HTTP 二进制流传输。
- 保留 `POST /v1/execute` JSON 接口以保持向后兼容，迁移完成后再评估下线。

---

## 3. 模块一：多镜像与资源 Profile 机制

### 3.1 设计要点

容器保持完全断网，依赖差异通过多个预构建镜像解决。Gateway 作为 Profile 的唯一配置源，通过 JSON 或 YAML 配置文件（环境变量 `SANDBOX_PROFILES_FILE`）定义各档位；未指定 `SANDBOX_PROFILES_FILE` 时，Gateway 基于现有环境变量自动生成内置 `standard` 默认档（可选通过配置文件追加 `heavy` 等高配档）。

### 3.2 Profile 配置字段

```json
{
  "default_profile": "standard",
  "profiles": [
    {
      "name": "standard",
      "description": "默认轻量级脚本与文档处理环境",
      "image": "athena-sandbox-runtime:latest",
      "memory_mb": 768,
      "workspace_mb": 256,
      "cpus": 1.0,
      "pids_limit": 64,
      "tmpfs_mb": 128,
      "fsize_mb": 50,
      "nofile": 256,
      "max_timeout_seconds": 180,
      "warm_pool_size": 2
    },
    {
      "name": "heavy",
      "description": "高内存数据分析与科学计算环境",
      "image": "athena-sandbox-runtime-data:latest",
      "memory_mb": 2048,
      "workspace_mb": 1024,
      "cpus": 2.0,
      "pids_limit": 128,
      "tmpfs_mb": 256,
      "fsize_mb": 100,
      "nofile": 512,
      "max_timeout_seconds": 300,
      "warm_pool_size": 0
    }
  ]
}
```

启动校验规则：

- `name` 仅允许小写字母、数字、连字符和下划线，全局唯一。
- `default_profile` 必须存在于 `profiles` 列表中。
- 所有数值字段须在安全上下限内（如 `memory_mb` 在 `[64, 32768]`，`cpus` 在 `[0.1, 32.0]`，`warm_pool_size` 在 `[0, 32]`）。
- `warm_pool_size` 总和不得超过全局硬上限（`SANDBOX_MAX_TOTAL_WARM_POOL_SIZE`，默认 16）。

### 3.3 发现接口 `GET /v1/profiles`

鉴权沿用 `X-Sandbox-Token` 请求头（恒定时间比较）。返回结构：

```json
{
  "default_profile": "standard",
  "profiles": [
    {
      "name": "standard",
      "description": "默认轻量级脚本与文档处理环境",
      "memory_mb": 768,
      "workspace_mb": 256,
      "cpus": 1.0,
      "max_timeout_seconds": 180,
      "warm_pool_enabled": true
    }
  ]
}
```

### 3.4 Backend 透传与审批绑定

1. **发现与缓存**：`RemoteHttpSandboxClient` 增加 `listProfiles()` 方法调用 `GET /v1/profiles`，结果按短 TTL（如 60 秒）缓存；请求失败时降级返回空列表或上次缓存值，不阻断 `standard` 默认档执行。
2. **工具 Schema 扩展**：`SandboxToolProvider` 的 `sandbox_execute` Schema 新增可选字段 `profile`（`string`），enum 与描述由当前缓存的 Profile 列表动态生成（发现失败时允许缺省）。
3. **审批摘要强绑定**：`SandboxModels.computeSandboxApprovalHash` 与 `SafeSandboxApprovalProjection` 纳入 `profile` 字段（缺省规范化为空串或默认档名），确保人工审批卡片展示的档位与实际执行一致。
4. **请求透传**：`SandboxExecutionRequest` 增加 `profile` 字段；`SandboxToolExecutor` 和 `SkillScriptExecutor` 透传该字段。Gateway 收到空 `profile` 时回落至 `default_profile`；收到未知 `profile` 时返回 HTTP 400（`sandbox_request_invalid`）。

---

## 4. 模块二：Pre-created 预热一次性容器池

### 4.1 生命周期策略

每个 `warm_pool_size > 0` 的 Profile 维护一个独立的 FIFO 缓冲队列，保存已执行 `CreateContainer` 但尚未执行 `StartContainer` 的容器 ID。

- **获取**：请求到达并取得并发槽位后，优先从对应 Profile 队列弹出容器 ID（非阻塞）；队列为空时直接调用 `CreateContainer` 冷启动兜底，并记录 `warm_pool_miss_total`。
- **销毁**：容器执行完毕或出错后一律 `RemoveContainer` 销毁，不跨请求复用。
- **异步补池**：每次消费池内容器后，通过后台补池协程将队列补充至 `warm_pool_size`；`warm_pool_size == 0` 的 Profile 始终按需冷启动。
- **健康与失效**：出池后若 `PutArchive` 或 `StartContainer` 返回容器不存在（404），丢弃该容器并自动执行一次冷启动重试，避免脏池导致请求失败。
- **优雅停机**：收到 `SIGINT`/`SIGTERM` 时，关闭补池协程，排空队列中所有未使用的预热容器并调用 `RemoveContainer`。

### 4.2 元数据注入解耦

由于 Pre-created 容器在请求到达前已完成 `CreateContainer`，容器创建时的 `Env` 不能包含请求级参数（`runtime`、`entrypoint`、`parameters_json`、`execution_id`）。因此改为：

- Gateway 将请求级元数据序列化为 `.athena-sandbox-meta.json`，随 `PutArchive` 一并写入容器 `/sandbox-in/.athena-sandbox-meta.json`。
- 元数据文件字段：

```json
{
  "execution_id": "sbxexec_...",
  "runtime": "python",
  "entrypoint": "_inline/script.py",
  "parameters_json": "{}"
}
```

- `infra/sandbox/runtime/entrypoint.sh` 更新逻辑：
  1. 拷贝 `/sandbox-in` 到 `/workspace` 之前或之后，优先检测 `/sandbox-in/.athena-sandbox-meta.json`。
  2. 若存在，使用 `jq` 解析出 `runtime`、`entrypoint` 与 `parameters_json`（写入 `/workspace/params.json` 并导出兼容环境变量 `ATHENA_SKILL_PARAMETERS`）。
  3. 拷贝用户文件时跳过 `.athena-sandbox-meta.json`，避免污染 `/workspace` 与 `/workspace/inputs`。
  4. 若元数据文件不存在，回退读取旧环境变量（`ATHENA_SANDBOX_RUNTIME`、`ATHENA_SANDBOX_ENTRYPOINT`），兼容 `POST /v1/execute` 旧调用路径。
  5. 环境变量中的静态资源上限（如 `ATHENA_SANDBOX_MAX_ARTIFACT_FILES` 等）仍在 `CreateContainer` 阶段按 Profile 写入。

### 4.3 容器标签与 GC 防护

池内容器创建时附加标签：

- `athena.sandbox=true`
- `athena.sandbox.managed=true`
- `athena.sandbox.pool=true`
- `athena.sandbox.profile=<name>`
- `athena.created_at=<unix_timestamp>`

`SweepOrphans` 清理逻辑调整：

- 对于 `athena.sandbox.pool=true` 且状态为 `created` 的容器，仅当其不在本进程活跃池队列中且创建时间超过宽限期（如 120 秒）时才视为遗留容器清理；活跃池内容器跳过清理，防止多实例共享 Docker daemon 时误删。
- 池内容器被请求认领时，可依据 `execution_id` 仅在日志与本地映射中追踪，并在执行完毕后立即删除。

### 4.4 监控指标

在 `GatewayMetrics`（`GET /metrics`）中新增按 `profile` 维度的 Prometheus 指标：

- `sandbox_warm_pool_size{profile="..."}`（gauge）：当前队列中可用 Pre-created 容器数。
- `sandbox_warm_pool_hit_total{profile="..."}`（counter）：命中预热池次数。
- `sandbox_warm_pool_miss_total{profile="..."}`（counter）：池空回退冷启动次数。
- `sandbox_warm_pool_refill_errors_total{profile="..."}`（counter）：后台补池创建容器失败次数。

---

## 5. 模块三：Backend 与 Gateway 直接 HTTP 二进制流传输

### 5.1 请求协议：`POST /v2/execute`（`multipart/form-data`）

鉴权沿用 `X-Sandbox-Token`。各 part 定义如下：

| Part Name | Content-Type | 数量 | 说明 |
| --- | --- | --- | --- |
| `metadata` | `application/json` | 1（必选，须为首个 part） | 执行元信息（见下） |
| `package_zip` | `application/zip` 或 `application/octet-stream` | 0 或 1 | 技能包原始二进制流（与 `inline_script` 互斥） |
| `input_file` | `application/octet-stream` | 0..N | 输入文件原始二进制流，文件名取自 `Content-Disposition` 的 `filename` 参数（经路径清洗与去重） |

`metadata` JSON 结构：

```json
{
  "execution_id": "sbxexec_...",
  "owner_id": "usr_...",
  "profile": "standard",
  "runtime": "python",
  "entrypoint": "scripts/run.py",
  "inline_script": "",
  "parameters_json": "{}",
  "timeout_seconds": 60
}
```

流式处理链路：

1. **Backend 侧**：`RemoteHttpSandboxClient` 使用 OkHttp `MultipartBody` 直接流式写出 `metadata` 与各文件流。`SandboxInputFile` 扩展为支持流式来源（如 `InputStreamSupplier` + `sizeBytes`），`SandboxToolExecutor` 直接传递 `ObjectStorageService.getStream(objectKey)` 而非先读入 `byte[]`。
2. **Gateway 侧**：
   - 继续通过 `AdmissionController` 约束并发请求数与 inflight 字节预算（`budgetReader` 包装 `r.Body`）。
   - 使用 `r.MultipartReader()` 顺序流式读取 part：首段校验 `metadata`、鉴权与参数后，依次获取租户并发槽位、全局并发槽位及容器。
   - 构建 `io.Pipe`，由生产者协程边从 multipart part 读取二进制流、边通过 `archive/tar` 写入 `tar.Writer`（同时完成 `.athena-sandbox-meta.json`、`params.json`、内联脚本或 `package_zip` 及 `inputs/<filename>` 写入），消费者直接作为 `docker.PutArchive` 的 `io.Reader` 请求体流式提交给 Docker Daemon。
   - 对 `input_file` 累计字节数与 `package_zip` 解压大小执行硬上限校验；超限时立即中止 pipe 并返回 HTTP 400 / 413。

### 5.2 响应协议：`multipart/mixed`

执行成功（HTTP 200）时，响应 `Content-Type: multipart/mixed; boundary=<boundary>`：

| Part Name | Content-Type | 数量 | 说明 |
| --- | --- | --- | --- |
| `metadata` | `application/json` | 1（首段） | `execution_id`、`exit_code`、`timed_out`、`oom_killed`、`termination_reason`、`output`、`truncated`、`artifacts_truncated`、`warnings` |
| `artifact` | `application/octet-stream` | 0..N | 每个产物的原始二进制流，`Content-Disposition` 携带 `filename`，自定义头 `X-Artifact-Size-Bytes` 携带字节数 |

执行失败（4xx / 5xx / 429）时，仍返回现有 `application/json` 格式的 `errorResponse`（`error`、`message`）。

Backend 侧流式消费：

- 逐段解析 `multipart/mixed`：先解析 `metadata` 获取执行状态与日志；随后每收到一个 `artifact` part，直接通过流式接口交由 `SessionFileService` 计算校验、检测 MIME 并写入对象存储，避免将所有产物同时驻留 JVM 堆内存。

### 5.3 兼容性

- Gateway 保留 `POST /v1/execute`（JSON Base64）端点，复用相同的 `SandboxExecutor`、`Profile` 配置、预热池与 `OwnerConcurrencyLimiter`。
- Gateway 的 `POST /v2/execute` 与 Backend `RemoteHttpSandboxClient` 对齐切换；`LocalProcessSandboxClient` 保持本地开发兼容，忽略或校验 `profile` 与 `ownerId` 字段。

---

## 6. 模块四：租户/用户级并发限流

### 6.1 `OwnerConcurrencyLimiter` 设计

在 Gateway 新增 `owner_limiter.go`：

- 数据结构：`sync.Mutex` + `map[string]int`（记录每个 `owner_id` 当前持有的活跃执行槽位数）。
- 默认上限：`SANDBOX_MAX_CONCURRENCY_PER_OWNER`（默认 `2`，允许范围 `[1, MaxConcurrency]`）。
- `owner_id` 为空时的处理：兼容旧调用路径，归入保留桶 `__anonymous__` 或仅受全局并发控制（建议配置开关 `SANDBOX_REQUIRE_OWNER_ID`，默认 `false` 归入 `__anonymous__`）。

### 6.2 槽位获取顺序

为避免单用户排队占用全局槽位，以及避免多锁嵌套死锁，严格按固定顺序非阻塞/有超时获取：

1. `AdmissionController.TryAcquire`：校验 HTTP 请求数与 inflight 字节预算。
2. `OwnerConcurrencyLimiter.TryAcquire(ownerID)`：校验单用户活跃数是否低于 `MaxConcurrencyPerOwner`。未通过时立即释放 Admission 并返回 `ErrOwnerBusy`。
3. 全局并发信号量 `e.sem`（带 `ConcurrencyWait` 超时）：获取全局执行槽位。超时时释放 Owner 槽位与 Admission 并返回 `ErrBusy`。
4. 退出时按逆序 `defer` 释放：全局槽位 → Owner 槽位 → Admission。

### 6.3 错误码与指标

- 超出单用户并发上限时，Gateway 返回 HTTP `429 Too Many Requests`，响应头 `Retry-After: 1`，响应体：

```json
{
  "error": "sandbox_owner_busy",
  "message": "per-owner sandbox concurrency capacity exhausted"
}
```

- `RemoteHttpSandboxClient` 解析 429 响应体中的 `error` 字段，区分 `sandbox_owner_busy` 与 `sandbox_busy`，抛出对应 `DomainException`。
- `SandboxToolExecutor.mapSandboxErrorMessage` 为 `sandbox_owner_busy` 提供明确提示文案。
- `GatewayMetrics` 新增：`sandbox_outcomes_total{outcome="owner_busy"}` 与当前活跃租户数指标 `sandbox_active_owners`。

---

## 7. 接口与数据结构变更清单

### 7.1 Gateway（`infra/sandbox/gateway/`）

| 文件 | 变更内容 |
| --- | --- |
| `profiles.go`（新增） | Profile 结构体、`SANDBOX_PROFILES_FILE` 解析与校验、默认 `standard` 档兜底构建、`ProfileRegistry` |
| `pool.go`（新增） | 按 Profile 维护的 Pre-created 容器池（获取、异步补池、失效剔除、优雅停机排空） |
| `owner_limiter.go`（新增） | `OwnerConcurrencyLimiter` 实现 |
| `config.go` | 新增 `ProfilesFile`、`MaxConcurrencyPerOwner`、`MaxTotalWarmPoolSize`、`RequireOwnerID` 配置项 |
| `executor.go` | 接入 `ProfileRegistry`、`ContainerPool`、`OwnerConcurrencyLimiter`；新增 `ExecuteStream` 支持流式 `PutArchive` 与 `.athena-sandbox-meta.json` 注入；`SweepOrphans` 跳过活跃池内容器 |
| `server.go` | 新增 `GET /v1/profiles` 与 `POST /v2/execute`（multipart 请求与响应）；429 区分 `sandbox_owner_busy` 与 `sandbox_busy` |
| `metrics.go` | 新增预热池指标、`owner_busy` outcome 计数与 `sandbox_active_owners` 指标 |
| `main.go` | 初始化 `ProfileRegistry` 与 `ContainerPool`；停机时排空销毁预热池 |

### 7.2 Runtime（`infra/sandbox/runtime/`）

| 文件 | 变更内容 |
| --- | --- |
| `entrypoint.sh` | 优先解析 `/sandbox-in/.athena-sandbox-meta.json` 获取 `runtime`、`entrypoint`、`parameters_json`；拷贝时排除该元数据文件；无该文件时回退旧环境变量 |
| `Dockerfile` | 确认 `jq` 已安装（当前已预装），无需额外依赖；如需 `heavy` 镜像则新增对应 Dockerfile |

### 7.3 Backend（`backend/src/main/java/com/athena/`）

| 文件 | 变更内容 |
| --- | --- |
| `sandbox/SandboxModels.java` | `SandboxExecutionRequest` 增加 `ownerId` 与 `profile`；支持流式 `SandboxInputFile`；`computeSandboxApprovalHash` 与 `SafeSandboxApprovalProjection` 纳入 `profile`；新增 `SandboxProfileInfo` DTO |
| `sandbox/SandboxExecutionClient.java` | 增加默认方法 `listProfiles()`（默认返回空列表） |
| `sandbox/RemoteHttpSandboxClient.java` | 实现 `GET /v1/profiles` 发现与 TTL 缓存；将 `execute()` 切换至 `POST /v2/execute` multipart 流式上传与响应解析；429 区分 `sandbox_owner_busy` |
| `sandbox/SandboxToolExecutor.java` | 传入 `ownerId` 与 `profile`；输入文件改为流式传递；产物改为流式落盘；新增 `sandbox_owner_busy` 错误文案映射 |
| `tool/runtime/SandboxToolProvider.java` | `sandbox_execute` Schema 增加可选 `profile` 字段 |
| `skill/runtime/SkillScriptExecutor.java` | 构造 `SandboxExecutionRequest` 时传入 `ownerId` 与可选 `profile` |
| `file/service/SessionFileService.java` | 如需要，补充流式接收 `InputStream` 的 `saveArtifactStream` 方法，避免大产物先转为 `byte[]` |

---

## 8. 分阶段实施计划与集成测试验证策略

全部测试禁用 Mock，统一采用集成测试模式（启动真实 Docker daemon / Gateway 进程与依赖服务）。

| 阶段 | 范围 | 验收标准与集成测试 |
| --- | --- | --- |
| 阶段 1：Profile 与租户限流 | Gateway `profiles.go`、`owner_limiter.go`、`GET /v1/profiles`；Backend `profile` / `ownerId` 透传与审批摘要绑定 | 1. Gateway 加载多 Profile 配置并通过 `GET /v1/profiles` 返回正确字段。<br>2. 未知 `profile` 返回 400。<br>3. 同一 `owner_id` 并发超限返回 429 `sandbox_owner_busy`，其他 `owner_id` 仍可正常执行。 |
| 阶段 2：Runtime 元数据解耦与 Pre-created 预热池 | `entrypoint.sh` 更新；Gateway `pool.go`、`SweepOrphans` 防护、停机排空与 Prometheus 指标 | 1. 验证 `.athena-sandbox-meta.json` 优先于环境变量且不泄漏到 `/workspace`。<br>2. 预热池命中后容器在执行完毕被销毁且异步补齐。<br>3. 池空时自动降级冷启动且执行成功。<br>4. 对比开启/关闭预热池的端到端延迟 P50/P95。<br>5. 停机时无残留 `athena.sandbox.pool=true` 容器。 |
| 阶段 3：`POST /v2/execute` 二进制流式传输 | Gateway `multipart/form-data` 解析、流式 `PutArchive`、`multipart/mixed` 响应；Backend `RemoteHttpSandboxClient` 与流式输入/产物对接 | 1. 传输大输入文件（如 20MB+）与生成大产物（如 20MB+）完成端到端执行并校验 SHA-256 一致。<br>2. 超出请求或产物上限时正确拒绝/截断并返回预期错误码。<br>3. 保留的 `POST /v1/execute` 旧接口回归通过。 |
| 阶段 4：端到端验证与观测核对 | 全链路 Backend → Gateway → Docker 运行时联调 | 1. 核对 `sandbox_exec_summary` 日志与 `/metrics` 指标。<br>2. 确认断网隔离（脚本访问外网失败）、只读根文件系统及非 root 运行属性保持不变。<br>3. 更新相关运维文档与配置样例。 |
