# 代码审核标准操作规程（SOP）

## 1. 文档概述与适用范围

本规程定义了 Athena 仓库面向“个人 + 多 AI Agent（Antigravity / Claude Code / Codex）协同开发”的代码审核流程、防线分层、路由规则、问题分级与闭环机制。

- **当前覆盖范围**：优先完整落地 `backend/`，编码细则以 [backend-coding-standards.md](file:///Users/udouble/Documents/code/Athena_Java/docs/backend-coding-standards.md) 为准。
- **范围边界**：不对 `backend/src/test/java` 执行编码规范细节审查（Checkstyle 已排除测试目录），测试源码仅受 `TestStrategyGuardrailTest` 门禁及本文第 5 节 Step 6 的测试策略审查约束。
- **扩展预留**：脚本与文档结构已为 `frontend/` 预留扩展位（见第 8 节）。

---

## 2. 三层防线与端到端流程图

代码审核采用“**本地提交前/合入前门禁 + 自适应 AI 审核 → 本地 `pre-push` 快速静态门禁 → GitHub CI 全量集成测试兜底 → 人工终审合并**”三层防线：

```mermaid
flowchart LR
    A["编写代码（人 / AI Agent）"] --> B["本地门禁脚本 gate.sh --fast"]
    B -- "未通过" --> A
    B -- "通过" --> C["采集元数据 gate.sh --diff-meta"]
    C --> D{"自适应路由"}
    D -- "常规改动" --> E["独立单审查员（全量清单）"]
    D -- "大/高风险改动" --> F["3 视角独立并行审查 + 聚合去重"]
    E --> G["只读报告 + 落盘 var/review-reports/"]
    F --> G
    G --> H{"人工确认修复范围"}
    H -- "确认修复（最多 2 轮）" --> I["定向修复 → 门禁 → 增量复审"]
    I -- "仍有未决 P0 且已满 2 轮" --> J["强制交还人工裁决"]
    I -- "通过" --> K["git push 触发 .githooks/pre-push"]
    H -- "无 P0 / 暂缓 P1" --> K
    K --> L["GitHub CI 全量门禁与容器集成测试"]
    L --> M["人工终审合并"]
```

### 各层级职责与触发时机

| 层级 | 触发时机 | 执行内容 | 外部依赖 | 交付产物 |
| :--- | :--- | :--- | :--- | :--- |
| **本地快速门禁** | 开发完成、AI 审核前 | Checkstyle + ArchUnit（`scripts/review/gate.sh --fast`） | 无（仅 JDK 25，约 15s） | 控制台通过/失败结果 |
| **本地 AI 审核** | 快速门禁通过后 | 按 `.agents/skills/code-review/SKILL.md` 执行独立上下文审核 | 无云端 Key 依赖（复用当前 Agent） | 结构化报告 + `var/review-reports/*.md` |
| **本地受影响测试** | 涉及业务行为改动或修复闭环时 | `scripts/review/gate.sh --affected-tests` 按变更包运行集成测试 | 视具体测试而定 | 受影响包测试结果 |
| **本地 `pre-push` Hook** | `git push` 涉及 `backend/` 变更时 | 自动执行 `scripts/review/gate.sh --fast` | 无 | 阻塞不合规推送 |
| **GitHub CI** | Push / Pull Request | 全量构建、Checkstyle、ArchUnit 及容器化（PG/Redis/Qdrant/MinIO）集成测试 | GitHub Actions 服务容器 | CI 流水线状态 |

---

## 3. 规范分级映射与问题分级标准

后端编码规范的三个执行强度级别与本规程的问题级别一一映射：

| 编码规范级别 | 审核 SOP 级别 | 判定标准 | 处置方式 |
| :--- | :--- | :--- | :--- |
| `[强制门禁]` | 构建/推送阻塞 | Checkstyle 与 ArchUnit 自动校验项 | 未通过即阻塞本地门禁、`pre-push` 与 CI，禁止新增豁免或 Baseline |
| `[评审红线]` | **P0（阻塞合并）** | 明确的逻辑/并发/安全缺陷、数据一致性风险、违背规范 `[评审红线]`、核心路径缺测试、日志泄露敏感信息 | 必须修复并复审通过后方可合并 |
| `[推荐实践]` | **P1（建议修复或登记技术债）** | 局部可维护性欠佳、次要边界待完善、非核心性能或监控指标缺口 | 原则上当前 PR 修复；暂缓时在 PR 模板记录跟踪项 |
| `[推荐实践]`（轻量） | **P2（可选优化）** | 命名微调、局部表达简化 | 不阻塞合并，默认不进入自动修复 |

---

## 4. 自适应 AI 审核路由规则

路由判定由 `scripts/review/gate.sh --diff-meta` 自动计算，输出 `RECOMMENDED_ROUTE`。无论路由到哪一分支，AI 审核均须使用**独立审查上下文**，不继承写码阶段的推导过程。

### 4.1 路由触发阈值与高风险路径

满足以下**任一条件**时，路由为 `MULTI_PERSPECTIVE`（3 视角并行独立审查 + 主控聚合去重）；否则路由为 `SINGLE_REVIEWER`（单独立审查员）：

- **变更规模**：`BACKEND_MAIN_LINES_CHANGED > 300`（统计 `backend/src/main`、`backend/pom.xml`、`backend/config`、`backend/src/test/resources/architecture` 的增删总行数）。
- **跨包范围**：`TOUCHED_PACKAGE_COUNT >= 3`（变更触及 3 个及以上 `com.athena.<pkg>` 顶层包）。
- **高风险路径**：变更文件命中以下任意前缀或文件：
  - `backend/src/main/resources/db/migration/`（数据库 Schema 迁移）
  - `backend/src/main/java/com/athena/auth/`、`access/`、`security/`、`approval/`、`sandbox/`（认证鉴权与执行权限边界）
  - `backend/src/main/java/com/athena/run/`、`graph/`、`tool/`、`llm/`（核心编排与 AI/Agent 链路）
  - `backend/config/checkstyle/`、`backend/src/test/resources/architecture/`、`backend/pom.xml`（门禁规则、基线与构建依赖）

### 4.2 多视角职责划分

对应检查清单位于 `.agents/skills/code-review/checklists/`：

| 视角 | 清单文件 | 核心审查维度 |
| :--- | :--- | :--- |
| 规范与架构 | `standards-arch.md` | 编码规范 `[评审红线]`、SLAP、参数与签名、空值/`Optional`、API 与 PATCH 契约、Javadoc/Why 注释、禁为测试改正式代码 |
| 逻辑安全性能 | `logic-security-perf.md` | Step 1 需求对齐、Step 2 边界/并发/事务、Step 3 安全与防越权/Prompt 注入、Step 4 性能与资源释放 |
| 测试与可观测 | `test-observability.md` | Step 6 核心/边界/回归覆盖、断言真实性与无 Mock 边界、Step 7 结构化日志/脱敏/指标埋点 |

### 4.3 聚合去重与误报过滤硬约束

- 每条问题必须提供真实文件路径、行号（或符号名）与代码事实依据。
- 多个视角命中同一根因时合并为一条，保留最高级别。
- 必须剔除：本次未改动的历史存量问题、已在上游/拦截器/框架层兜底的伪问题、Checkstyle/ArchUnit 已拦截的机械项、缺乏证据的猜测性建议。

---

## 5. 标准审核维度（Step 0 ~ Step 7）

### Step 0：确定性准入

- `scripts/review/gate.sh --fast` 通过（Checkstyle 0 违规、ArchUnit 11 条全部通过、Baseline 只减不增）。
- Diff 范围明确，无临时调试产物、无误提交的本地临时文件。
- 涉及 `common`、`config`、`web` 或数据库迁移脚本时，确认需要补充全量集成测试（本地或 CI）。

### Step 1：对齐需求

- **通用要求**：实现覆盖任务验收标准，无遗漏或范围蔓延；对外 API、事件结构、数据库字段及配置向后兼容，或具备明确的迁移与回滚方案。
- **后端重点**：请求/响应字段类型、错误码、HTTP 状态码与契约一致。
- **AI/Agent 重点**：模型选型、Prompt 意图、工具清单及输出结构符合设计预期。

### Step 2：审查边界 Case

- **空值与零值**：正确处理 `null`、空字符串、空集合、数值 `0`、极值与精度。
- **状态机与异常**：非法状态转移明确拒绝；禁止静默吞异常；业务校验失败统一抛出 `DomainException` 并携带精确 `HttpStatus` 与稳定蛇形错误码。
- **并发与事务**：高并发写入与重试具备唯一约束、租约（Lease）或原子状态更新；`@Transactional` 收敛在 Service 层，禁止在事务内发起外部 HTTP / LLM / MinIO IO。
- **外部依赖与 AI 链路**：外部 HTTP 调用具备超时与有限重试（仅幂等操作）；AI/Agent 链路具备上下文超限处理、结构化输出解析兜底、流式断连释放与循环终止上限。

### Step 3：审查安全问题

- **敏感信息**：禁止硬编码密码、API Key、私钥、Token 或真实 PII；422 参数校验禁止回显原始敏感输入值。
- **认证与防越权**：受保护接口强制认证与归属校验（防 IDOR 与垂直越权）；参数化查询防 SQL 注入；校验外部输入防命令注入、SSRF 与路径遍历。
- **AI/Agent 权限**：系统指令与不可信用户输入/检索文档隔离；高危工具走白名单与审批控制；RAG/向量查询携带租户/用户过滤条件。

### Step 4：审查性能问题

- **数据库与内存**：消除 N+1 查询，高频条件命中索引，列表查询强制分页/上限；无界缓存或全局集合泄漏拦截。
- **资源释放**：连接、流、锁、SSE 在正常与异常路径确定释放。
- **AI/Agent 成本与延迟**：精简冗余上下文，无依赖的多路调用支持并行执行。

### Step 5：审查代码可维护性

- 机械性规则（长度、圈复杂度、嵌套深度、导入、命名格式）由 Checkstyle 拦截。
- 人工与 AI 聚焦：[backend-coding-standards.md](file:///Users/udouble/Documents/code/Athena_Java/docs/backend-coding-standards.md) 中的 `[评审红线]`（SLAP、参数个数、`boolean` 标志参数、魔法值、复杂布尔条件、模糊命名、`@Nullable`/`Optional` 边界、Javadoc/Why 注释）。

### Step 6：测试覆盖与真实性

- 核心路径、关键边界、缺陷回归用例完备。
- 断言验证真实输出、状态变更或持久化结果；禁止无断言或仅断言内部调用次数的脆弱测试。
- 遵守无 Mock 集成测试边界：内部依赖（PostgreSQL、Redis、MinIO、Qdrant、Service/Mapper）走真实实现；外部第三方 HTTP API 允许本地 JDK `HttpServer` 协议桩。
- 核心主流程、权限边界、多阶段编排或外部契约变更须附带文档驱动 E2E 验证记录。

### Step 7：日志与可观测性

- 禁止输出密码、API Key、Token、Cookie、`Authorization` 头及未脱敏敏感载荷。
- 统一使用 SLF4J 参数化格式，携带可关联上下文（如 `trace_id`、`run_id`、`session_id`）。
- `ERROR` 仅用于需人工关注的故障；禁止高频循环内打印 `INFO`/`DEBUG`。
- 新增核心接口、异步任务或 AI 链路具备关键耗时、错误率、Token 消耗及告警信号。

---

## 6. 审修分离与有限修复闭环

1. **默认审修分离**：审核执行阶段保持只读，不直接修改业务或测试源码；报告同步输出在对话中并落盘至 `var/review-reports/<YYYYMMDD-HHMMSS>-<branch-safe>.md`。
2. **人工确认范围**：由用户确认本轮要修复的条目（例如“修复全部 P0”或“修复全部 P0 与指定 P1”）；P2 默认不自动修改。
3. **最多 2 轮有限闭环**：
   - 第 `k` 轮（`k ∈ {1, 2}`）：按确认范围定向修复 → 运行 `scripts/review/gate.sh --fast`（涉及业务行为改动时补充 `--affected-tests`）→ 独立上下文仅对**本轮修复 Diff** 执行增量复审。
   - 若确认范围的 P0 清零且门禁通过，闭环结束。
   - 若第 2 轮结束仍有未决 P0 或门禁失败，**强制停止自动修改**，完整汇报残留问题与原因，交由人工裁决。

---

## 7. 日常操作速查

```bash
# 1. 首次克隆仓库后启用本地 pre-push Hook
scripts/review/gate.sh --install-hooks

# 2. 查看当前工作区变更元数据与推荐 AI 审核路由
scripts/review/gate.sh --diff-meta --mode working

# 3. 查看当前分支相对基线分支的元数据（PR 前）
scripts/review/gate.sh --diff-meta --mode branch --base main

# 4. 运行快速静态门禁（自动探测 JDK 25，约 15s）
scripts/review/gate.sh --fast

# 5. 运行受影响后端包集成测试（依赖本地容器服务）
scripts/review/gate.sh --affected-tests --mode working

# 6. 触发 AI 审核（在 Antigravity / Claude Code / Codex 中）
#    指示 Agent 加载并执行 .agents/skills/code-review/SKILL.md

# 7. 查看历史本地审核报告
ls -lt var/review-reports/
```

---

## 8. `frontend/` 扩展预留说明

后续将审核流程扩展至 `frontend/` 时，仅需在既有架构上增量接入：

1. 在 `scripts/review/gate.sh` 的 `run_fast_gate` 中按 `frontend/` 变更条件调用 `npm --prefix frontend run lint && npm --prefix frontend run typecheck`。
2. 在 `.githooks/pre-push` 中放开 `frontend/` 变更触发条件。
3. 在 `.agents/skills/code-review/checklists/` 下新增 `frontend.md`（覆盖状态竞态、XSS/CSRF、Loading/Empty/Error 态、渲染性能与 Playwright 回归用例）。
4. 保持现有 `SINGLE_REVIEWER` / `MULTI_PERSPECTIVE` 路由与 2 轮修复闭环不变。
