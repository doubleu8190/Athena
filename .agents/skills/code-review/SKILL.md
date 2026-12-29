---
name: code-review
description: 依据 Athena 编码规范与代码审核 SOP 执行独立上下文、自适应路由的本地代码审核与有限修复闭环（适用于 Antigravity / Claude Code / Codex）。
---

# Athena 代码审核 Skill

本 Skill 定义了仓库原生的代码审核执行协议，优先覆盖 `backend/`，预留 `frontend/` 扩展位。

## 1. 适用范围与输入

- 规范依据：[docs/backend-coding-standards.md](../../../docs/backend-coding-standards.md) 与 [docs/code-review-sop.md](../../../docs/code-review-sop.md)。
- 支持三种审查范围：
  - `working`（默认）：当前工作区未提交变更（`git diff HEAD` + 未跟踪文件）。
  - `staged`：仅暂存区变更（`git diff --cached`）。
  - `branch`：当前分支相对基线分支的变更（`git diff <base>...HEAD`）。
- 范围边界：遵守 `docs/backend-coding-standards.md` 第 1.1 节，**不对 `backend/src/test/java` 执行编码规范细节审查**；测试源码仅审查测试策略、覆盖缺口与断言真实性。

## 2. 执行步骤

### 2.1 前置确定性门禁

1. 运行路由元数据采集：
   ```bash
   scripts/review/gate.sh --diff-meta --mode <working|staged|branch> [--base <ref>]
   ```
2. 运行快速静态门禁（Checkstyle + ArchUnit）：
   ```bash
   scripts/review/gate.sh --fast
   ```
   - 若 `--fast` 失败，将失败输出直接记入报告的“确定性门禁状态”。
   - AI 审查阶段**不再重复报告** Checkstyle 或 ArchUnit 已经拦截的机械格式/依赖违例。

### 2.2 独立上下文自适应路由

**硬性原则**：审查必须使用独立的审查上下文（子代理或全新对话），不继承写码阶段的推导过程与自我辩护。

根据 `--diff-meta` 输出的 `RECOMMENDED_ROUTE` 执行路由：

- **`SINGLE_REVIEWER`**（常规小改动）：
  - 启动 **1 个独立审查子代理**，读取本 Skill 的全部 3 份清单文件：
    - `checklists/standards-arch.md`
    - `checklists/logic-security-perf.md`
    - `checklists/test-observability.md`
  - 一次性完成全量精简审查。

- **`MULTI_PERSPECTIVE`**（大改动或高风险改动，满足增删 > 300 行、触及 >= 3 个顶层包或命中高风险路径之一）：
  - **并行启动 3 个独立审查子代理**，分别绑定单一视角清单：
    1. 规范与架构审查员 -> `checklists/standards-arch.md`
    2. 逻辑安全性能审查员 -> `checklists/logic-security-perf.md`
    3. 测试与可观测审查员 -> `checklists/test-observability.md`
  - 每个子代理仅报告职责内问题，严禁越界猜测。

### 2.3 聚合去重与误报过滤

主控收到子代理输出后，执行以下硬性过滤规则再成稿：

1. **证据核验**：每条问题必须附带真实文件路径、行号（或符号名）与 Diff/代码事实依据。
2. **去重合并**：多个视角命中同一根因时合并为一条，保留最高级别。
3. **剔除误报**：
   - 剔除本次未改动的历史存量代码问题（除非本次改动直接放大了其故障面）。
   - 剔除已在上游校验、Spring 拦截器、GlobalExceptionHandler 或框架层兜底的伪问题。
   - 剔除 Checkstyle / ArchUnit 已覆盖的机械性规则。
   - 剔除缺乏具体依据的猜测性建议。
4. **统一定级**：
   - `P0`：阻塞合并。涵盖明确的逻辑/并发/安全缺陷、数据一致性风险、违背规范 `[评审红线]`、核心路径缺测试、日志泄露敏感信息。
   - `P1`：建议修复或登记技术债。涵盖次要边界、可维护性改进、非核心性能或监控指标缺口。
   - `P2`：可选优化。局部命名或表达微调，默认不进入自动修复。

### 2.4 审修分离与报告落盘

- **默认只读**：审核阶段禁止直接修改任何业务或测试源码。
- **双通道输出**：
  1. 在对话中直接输出结构化审核报告。
  2. 将完整报告落盘到 `var/review-reports/<YYYYMMDD-HHMMSS>-<branch-safe>.md`（`var/` 已被 `.gitignore` 忽略，不污染 Git 历史）。

报告必备结构：

```markdown
# Code Review 报告

- **审查范围**：`mode=<...>` / `base=<...>` / `branch=<...>`
- **变更统计**：业务文件 N 个 / 增删 M 行 / 触及包 `<...>`
- **路由模式**：`SINGLE_REVIEWER` 或 `MULTI_PERSPECTIVE`（命中原因：`<...>`）
- **确定性门禁**：`gate.sh --fast` [通过 / 失败（附摘要）]

## P0（阻塞合并）
- `[P0 - 维度]` `path/to/File.java:行号` 问题描述。影响与修改建议。

## P1（建议修复或登记技术债）
- ...

## P2（可选优化）
- ...

## 需人工确认项
- 依赖业务需求文档或运行环境才能确认的疑问点。
```

### 2.5 人工确认后的有限修复闭环

1. 报告输出后暂停，等待用户明确确认修复范围（例如“修复全部 P0”或“修复全部 P0 与 P1-1”）。
2. P2 默认不自动修改。
3. 进入修复闭环，**最多循环 2 轮**：
   - **修复**：仅修改用户确认的问题项，不顺手重构无关代码。
   - **验证**：运行 `scripts/review/gate.sh --fast`；涉及业务行为变更时补充运行 `scripts/review/gate.sh --affected-tests --mode <...>`。
   - **增量复审**：在独立上下文中**仅审查本轮修复 Diff**，确认原问题已解决且未引入新 P0。
4. **退出条件**：
   - 确认范围内的 P0 清零且门禁通过 -> 输出闭环结论。
   - 第 2 轮结束后仍有未决 P0 或门禁失败 -> **强制停止自动修改**，完整汇报残留问题、失败输出与可选方案，交由人工裁决。
