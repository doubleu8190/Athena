# 用户输入与工具审批统一交互端到端测试报告

## 1. 测试结论

测试日期：2026-12-24 21:41 至 22:00（Asia/Shanghai）。

测试基线：工作区当前未提交改动，基于 `4a33d5eb`。本轮未修改任何业务源码或自动化测试代码，测试辅助脚本与原始日志保存在 `var/e2e/run-20261224-214149/`。

**修复复验（2026-12-24 22:18 至 22:31）**

用户确认“主对话需要直接承载审批与输入，统一使用 snake_case”后，D1、D2 已修复。使用最终编译产物、独立数据库 `athena_uui_e2e_fix_20261224`（Flyway 至 V22）和真实浏览器完成复验：

- UUI-45 主对话直接混合批次通过：主 Agent 模型请求已暴露 `sandbox_execute`、`request_user_input`；主 Run 挂起为 `waiting_for_user_action`，主对话停靠卡片完成批准与单选，单次提交后真实沙盒执行并完成。证据：`var/e2e/run-20261224-2225-fix/uui45-browser-report.json`、`screenshots/uui45-waiting.png`、`screenshots/uui45-final.png`。
- OpenAPI 属性、必填列表与判别器统一为 snake_case：运行时 `/v3/api-docs` 递归扫描 `properties` 中 camelCase 数量为 0，重新生成的 `openapi-generated-schema.d.ts` 中 `ToolApprovalDecisionItem` 为 `call_id`、`decision`、`expected_script_sha256` 等字段。证据：`openapi.json`、`openapi-generated-schema.d.ts`、`openapi-generate.log`。
- UUI-46、UUI-47、UUI-48 在最终后端上回归全部通过，真实浏览器请求数依次为 1、1、2，console error 与 page error 均为 0。
- 定向自动化回归通过：工具策略、OpenAPI 自定义器、工具桥、沙盒/技能提供者 30 项；统一交互接口、主任务直接混合集成、执行器 32 项。全部 `BUILD SUCCESS`。日志：`backend/final-tool-policy-tests.log`、`backend/final-interaction-tests.log`。
- 真实 HTTP/数据库验收 33 项检查中 31 项通过；D4 未知字段宽容行为保持不变。D3 与第 7 节的既有无头失败本轮未修复。

以下第 1 至第 10 节保留初始端到端测试记录，D1、D2 的当前状态见第 11 节。

**最终修复复验（2026-12-24 22:32 至 23:40）**

- UUI-45、UUI-46、UUI-47、UUI-48 在最终编译版本、最终前端与真实沙盒网关上全部通过，四份浏览器报告均为 `PASS`、0 条 console error、0 条 page error。此前 `.env` 指向宿主机不可达的 `host.docker.internal:8090` 造成的首轮 `sandbox_unavailable` 属于复验启动参数问题，改用 `127.0.0.1:8090` 后消失。
- 真实 HTTP/数据库验收 33/33 通过；未知根字段与未知嵌套字段返回 422，严格 snake_case 契约、权限、幂等与整批回滚全部通过。
- 真实并发验收发现并修复执行消息写入的死锁：UUI-48 并发恢复两个子任务时，统一先取得会话行锁再取得执行序列咨询锁；修复后 UUI-48 连续三次真实复验与最终全链路均通过，后端日志无死锁或执行器异常。
- 前端 Vitest 63 文件 670 项全部通过；Playwright 路由夹具 31 项全部通过；TypeScript 通过，ESLint 0 error。后端全量仅剩既有架构门禁 1 项，详见第 12 节。
- D3 过期夹具已修复；D4 已收紧为严格拒绝未知字段。第 7 节与第 9 节保留初始失败和缺口记录，当前状态以第 12 节为准。

**核心真实链路结论**

- 真实前端、真实待测后端、真实 PostgreSQL/Redis、真实沙盒网关与本地可控模型组成的混合交互链路可用。
- UUI-46 子任务混合批次、UUI-47 页面刷新恢复、UUI-48 双子任务并发等待与独立提交均通过真实浏览器验收。
- 依据测试用例设计的接口验收脚本共 33 项检查，31 项通过，2 项与预期不一致，集中在未知 JSON 字段的容忍行为。
- 发现 1 个阻断用例的高优先级需求冲突：主 Agent 的工具边界禁止直接调用 `sandbox_execute` 与 `request_user_input`，UUI-45 无法按设计在主对话直接产生混合批次。
- 发现 1 个接口文档契约问题：运行时 `/v3/api-docs` 的模型字段使用 camelCase，实际 HTTP 与手写前端类型使用 snake_case。
- 自动化基线存在范围外失败：前端 Vitest 4 个文件 8 项失败，路由夹具 Playwright 8 项失败，后端全量测试 19 个失败、33 个错误。相关结果已分别列出，本轮未修复。

**按 49 条用例的覆盖统计**

| 状态 | 数量 | 说明 |
| --- | --- | --- |
| 通过 | 27 | 主要验收路径有真实服务、真实浏览器或通过的定向自动化证据 |
| 部分通过 | 14 | 核心路径通过，仍有子场景或因外部失败未执行 |
| 失败或阻塞 | 2 | UUI-17 未知字段预期差异；UUI-45 主 Agent 工具边界阻断 |
| 未执行 | 6 | 迁移升级、取消、延后委派、IME、memo 隔离、评测清理 |

## 2. 测试环境与执行方法

### 2.1 待测版本运行拓扑

宿主机 Docker 中 `athena-backend:latest`、`athena-frontend:latest` 构建于 24 小时前，旧后端 `/v3/api-docs` 不存在统一提交端点，未作为待测版本。

本轮从当前工作区启动待测版本：

| 组件 | 配置 |
| --- | --- |
| 待测后端 | `backend/target/classes` 当前编译结果，监听 `127.0.0.1:18000` |
| 测试数据库 | PostgreSQL 独立库 `athena_uui_e2e_20261224`，Flyway 执行至 V21，24 个测试账号已初始化 |
| Redis | 独立逻辑库 `127.0.0.1:6379/1` |
| 前端 | Vite 开发服务 `127.0.0.1:14173`，`VITE_API_PROXY_TARGET=http://127.0.0.1:18000` |
| 模型服务 | 本地 OpenAI 兼容辅助服务 `127.0.0.1:18999`，按队列返回确定的文本或工具调用，记录全部出站请求 |
| 工具服务 | 真实远程沙盒网关 `127.0.0.1:8090`；`sandbox_execute` 真实执行并返回结果 |
| 测试账号 | `mock_rd_member`（普通研发员工）、`mock_fin_member`（非归属用户）、`mock_super_admin`（仅用于初始化模型与子智能体配置） |
| 浏览器 | Playwright Chromium headless，主批次视口 1440×1000，双任务视口 1440×1100 |
| 关闭的后台任务 | 知识库、维护、评测后台任务；Run Worker 保持启用，并发 4 |

测试模型配置：通过超管接口创建 `standard_openai` 供应商与 `UUI E2E Model`，设置默认模型后将数据库中的供应商与模型端点指向本地辅助服务。创建两个启用状态的公司级子智能体：`调研助手`（slug `research`）与 `财务助手`（slug `finance`），均使用默认子任务工具集、最大模型请求数 10、超时 120 秒。

### 2.2 证据目录

所有原始输出位于 `var/e2e/run-20261224-214149/`：

| 路径 | 内容 |
| --- | --- |
| `frontend/vitest.log` | 前端全量 Vitest |
| `frontend/vitest-targeted-unified.log` | 统一交互相关 5 个测试文件、46 项测试 |
| `frontend/typecheck.log`、`frontend/lint.log` | 类型检查与静态检查 |
| `frontend/playwright-mock-e2e.log` | 路由夹具 Playwright 首轮全量结果 |
| `frontend/playwright-admin-rerun.log` | 管理端失败项串行复跑结果 |
| `backend/targeted-mvn.log` | 统一交互相关 4 个测试类定向结果 |
| `backend/full-mvn.log` | 后端全量 Maven 测试 |
| `backend/config-binding-isolated.log` | 无环境变量覆盖的配置绑定复测 |
| `uui-api-suite-report.json`、`uui-api-suite.out` | 真实 HTTP + PostgreSQL 验收脚本结果 |
| `probe-main-policy.json` | 主 Agent 直接工具调用边界探针 |
| `uui46-browser-report.json`、`uui47-browser-report.json`、`uui48-browser-report.json` | 真实浏览器全链路步骤、请求、最终数据库状态 |
| `screenshots/uui46-waiting.png`、`uui47-after-reload.png`、`uui48-waiting.png`、`uui48-final.png` 等 | 浏览器证据截图 |
| `openapi.json` | 待测后端运行时 `/v3/api-docs` |
| `llm-audit.json` | 模型辅助服务收到的请求与消费队列状态 |

辅助脚本：`llm-stub.py`、`uui46_browser.cjs`、`uui47_browser.cjs`、`uui48_browser.cjs`、`uui_api_suite.py`、`probe_main_policy.py`、`probe_subagent.py`。脚本位于被 Git 忽略的 `var/` 下。

## 3. 自动化执行结果

| 层次 | 执行结果 | 说明 |
| --- | --- | --- |
| 后端定向集成 | 15 项：14 通过，1 错误 | `RunInteractionsBatchPgIntegrationTest` 2/2；`SubagentUserInputPgIntegrationTest` 5/5；`RunControllerTest` 2/2；`RunServiceTest` 5/6，失败为测试夹具 SQL |
| 后端全量 | 876 项：19 失败，33 错误，119 跳过，705 通过 | 多类失败来自过期数据库夹具、配置环境变量覆盖及运行/流式/子智能体测试；详见第 7 节 |
| 前端统一交互定向 | 5 个文件、46 项全部通过 | `InteractionDockCard` 9/9；`useSessionChatCommands` 6/6；`sessionStreamIsolation` 2/2；`skillsFilesChat`、`sessionWorkbenchM25` 相关用例通过 |
| 前端全量 | 63 个文件：59 通过，4 失败；667 项：659 通过，8 失败 | 失败分布见第 7 节 |
| 前端类型检查 | 通过，0 错误 | `npm run typecheck` |
| 前端静态检查 | 通过，0 错误，1 告警 | `ExecutionProgressAccordion.tsx:261` 既有 Hook 依赖告警 |
| 路由夹具 Playwright | 首轮 31 项：23 通过，8 失败 | 统一交互 `mixedInteractions` 2/2、`subagentUserInput` 2/2 通过；失败集中在管理端及工作台场景 7 |
| 真实浏览器全链路 | 3 条通过，1 条阻塞 | UUI-46、UUI-47、UUI-48 通过；UUI-45 被主 Agent 工具边界阻断 |
| 真实 HTTP/数据库契约与并发 | 33 项检查：31 通过，2 项预期差异 | 缺少项、重复项、非法字段、权限、回滚、幂等、并发同键与并发异键通过；未知字段容忍行为与用例预期不一致 |

## 4. 缺陷与问题记录

### D1 主 Agent 无法直接产生审批与用户输入批次，UUI-45 阻塞

- **严重程度**：高，阻断用例
- **类别**：需求与实现边界冲突
- **关联用例**：UUI-45；同时影响设计文档中主对话直接展示审批与输入混合批次的场景
- **代码位置**：`backend/src/main/java/com/athena/tool/runtime/MainAgentToolPolicy.java:8-34`、`backend/src/main/java/com/athena/tool/runtime/AthenaToolExecutionBridge.java:77-86`
- **复现步骤**：
  1. 使用 `mock_rd_member` 创建会话与 Run，提示主 Agent 调用脚本并向用户询问发布环境。
  2. 本地模型返回两个工具调用：`sandbox_execute` 与 `request_user_input`。
  3. 检查模型收到的 `tools` 列表、Run 详情与工具调用记录。
- **实际结果**：
  1. 主 Agent 出站请求只暴露 9 个工具：`memory_search`、`memory_save`、`memory_update`、`memory_delete`、`list_session_files`、`read_session_file`、`search_session_history`、`get_tool_call_result`、`dispatch_subagents`。`sandbox_execute` 与 `request_user_input` 未暴露。
  2. 强行返回这两个调用时，记录为 `sandbox_execute = failed`、`request_user_input = failed`，错误码均为 `main_agent_business_tool_forbidden`。
  3. Run 直接进入后续模型请求并最终 `completed`，没有 `waiting_for_user_action`，`pending_interactions = []`，浏览器不会出现主任务停靠卡片。
- **证据**：`probe-main-policy.json`、`probe_main_policy.py`。
- **影响**：真实全链路只能通过子智能体触发审批与用户输入。UUI-45 按当前用例步骤无法执行；组件层对主任务停靠卡片的测试通过，产品主对话路径缺少对应能力。
- **处理状态**：仅记录，未修改。

### D2 运行时 OpenAPI 文档字段名为 camelCase，与实际 HTTP snake_case 不一致

- **严重程度**：中
- **类别**：接口文档与代码生成契约
- **关联用例**：UUI-04、UUI-05
- **证据**：`openapi.json`，由 `GET http://127.0.0.1:18000/v3/api-docs` 保存。
- **实际结果**：
  - `/v3/api-docs` 中 `ToolApprovalDecisionItem` 属性为 `callId`、`decision`、`expectedScriptSha256`；`UserInputAnswerItem` 为 `inputRequestId`、`text`；`RunInteractionsSubmitRequest` 为 `requestId`、`approvals`、`inputs`；`RunPendingInteractionResponse` 为 `id`、`type`、`protocolToolCallId`、`toolName`、`approvalPayload`、`inputPayload`。
  - 实际登录响应、提交请求和响应字段为 snake_case；例如前端发送的 `request_id`、`call_id`、`input_request_id` 被正确接收，响应返回 `pending_interactions`。
  - 前端手写生成的 `schema.d.ts` 与运行中后端文档的字段命名不一致；直接从 `/v3/api-docs` 生成客户端会得到错误命名。
  - `/openapi.json` 返回 404，实际可用文档路径为 `/v3/api-docs`。
- **影响**：接口文档、自动生成类型与运行时契约无法互相对照；UUI-04、UUI-05 对 OpenAPI 字段的断言失败。
- **处理状态**：已修复并完成真实浏览器复验，见第 11 节。

### D3 后端审批卡片测试夹具使用已删除列，`RunServiceTest` 有一条错误

- **严重程度**：中
- **类别**：自动化测试维护
- **关联用例**：UUI-07、UUI-20、UUI-32 的后端审批卡片验证
- **代码位置**：`backend/src/test/java/com/athena/run/service/RunServiceTest.java:234-248`；`backend/src/main/resources/db/migration/V17__drop_mcp_tool_labels.sql`
- **复现**：执行 `mvn -f backend/pom.xml -Dtest=RunServiceTest test`，环境指向可用的本地 PostgreSQL 与 Redis。
- **实际结果**：`approvalCardAndToolCallDetailAndRejectOutcome` 在插入 `mcp_tools` 时使用 `parameter_labels`、`result_labels` 两列，PostgreSQL 返回 `column "parameter_labels" of relation "mcp_tools" does not exist`；实际表结构已由 V17 删除这两列。
- **证据**：`backend/targeted-mvn.log:333-355`、`backend/full-mvn.log`、`backend/targeted-mvn.exit`。
- **影响**：该测试无法执行到审批卡片投影与拒绝结果断言。真实浏览器与 HTTP 链路的沙盒审批投影、批准和拒绝均已通过，产品运行路径有独立证据。
- **处理状态**：仅记录，未修改测试。

### D4 真实 HTTP 忽略未知字段，与 UUI-17 的 422 预期不一致

- **严重程度**：低，契约预期与用例不一致
- **类别**：请求校验宽容度
- **关联用例**：UUI-17
- **证据**：`uui-api-suite-report.json` 中 `UUI-17 unknown input_file_ids rejected`、`UUI-17 unknown root field rejected`。
- **复现**：
  1. 在等待态子 Run 的合法批量请求中为输入项附加 `input_file_ids: []`。
  2. 在合法请求根对象附加 `extra: 1`。
- **实际结果**：两种请求均返回 HTTP 200，`status = queued`、`replayed = false`，未知字段被忽略，合法字段正确落库。独立对象映射器探针会对未知输入字段抛出 `UnrecognizedPropertyException`，Spring Boot 运行配置实际将其忽略。
- **影响**：当前前端已不发送 `input_file_ids`，真实浏览器链路通过。用例对未知字段要求 422；实际服务采用宽容兼容策略。该项属于需要产品确认的预期差异。
- **处理状态**：已修复并完成运行时文档与重新生成类型复验，见第 11 节。

### O1 多个协作任务的卡片顺序与停靠卡片序号顺序不一致

- **严重程度**：观察项，无明确用例约束
- **复现**：UUI-48 同轮并发派发两个子任务，待二者同时等待时检查父 Run 与页面。
- **实际结果**：父 Run 的 `subagent_tasks` 返回顺序为 `(task_index=2, 财务助手)`、`(task_index=1, 调研助手)`；页面协作任务列表先显示 `#2 财务助手` 再显示 `#1 调研助手`。停靠卡片按 `task_index` 升序展示，首个来源徽标为 `来自：#1 调研助手`，分页遍历覆盖 4 项且两项无混入。
- **证据**：`uui48-browser-report.json`、`screenshots/uui48-waiting.png`。
- **处理状态**：仅记录。不影响 UUI-48 的草稿隔离与独立提交结论。

## 5. 真实浏览器验收详情

### 5.1 UUI-46 子任务混合批次全链路：通过

- 会话：`sess_d10869c2024245128da5910c3aef5291`；子 Run：`run_24b3cf3fc9904723984decb5de43a2d4`。
- 子任务挂起后 `pending_interactions` 两项：`call_browser_sbx_1`（沙盒审批，`can_approve = true`，哈希 `ebb5f628…`）与 `inpreq_d4ad496176d14dafa74d44c4ec7bfc2f`（发布环境选择）。
- 页面 `#interaction-dock-card` 可见，`aria-label = 待处理交互`；来源为“来自：#1 调研助手”，分页 `1 / 2`，进度 `0 / 2`，底部提交禁用。输入器显示“请先完成待处理项”禁用、附件禁用、“停止任务”可用。
- 点击“收起待处理卡片”后显示单行摘要“共 2 项待处理：沙盒执行脚本 来自：#1 调研助手 1 / 2”；点击协作任务的“前往处理”后卡片自动展开，捕获 `scrollIntoView({ behavior: "smooth", block: "center" })`。
- 选择确认执行后进度 `1 / 2`，主按钮变为可用的“下一项”；点击后进入第 2 项，选择生产环境，进度 `2 / 2`，主按钮变为“提交”。完整选择前浏览器发出的交互提交请求数为 0。
- 点击提交仅产生一次 `POST /api/v1/sessions/{sid}/runs/{childId}/interactions/submit`，HTTP 200，`status = queued`、`replayed = false`、`pending_interactions = []`。请求体：
  - `request_id = 4199aa08-5f7c-480c-966a-9bac753b4372`
  - `approvals = [{ call_id: call_browser_sbx_1, decision: approve, expected_script_sha256: ebb5f628… }]`
  - `inputs = [{ input_request_id: inpreq_d4ad…, text: 生产环境 }]`
- 子 Run 与父 Run 最终均 `completed`；子任务两项工具均 `completed`，沙盒真实执行成功；主对话最终回复“最终报告：浏览器端到端混合交互验证通过。”；停靠卡片隐藏，输入普通文本后发送按钮恢复可用。浏览器无 console error、无 page error。
- 等待 5 秒后“正在生成”徽标数量为 0，完成态稳定。
- 证据：`uui46-browser-report.json`、`screenshots/uui46-waiting.png`、`screenshots/uui46-final.png`。

### 5.2 UUI-47 页面刷新恢复：通过

- 会话：`sess_4247d4814ebf4861b27f33cc5c20c26d`。
- 挂起后详情待办集合为 `tool_approval:call_refresh_sbx`、`user_input:inpreq_8d6245f4a97246ea91ff3ad25db45050`。
- 浏览器刷新前与刷新后停靠卡片均显示“来自：#1 调研助手”、`1 / 2`、`0 / 2`、沙盒脚本与哈希前缀 `bb7dbb33c3bc`；刷新后 API 待办 ID 集合、类型与刷新前完全一致，输入器维持待办锁定，刷新过程无提交请求。
- 刷新后重新选择确认执行、下一项、生产环境并提交，仅一次请求；审批哈希 `bb7dbb33…` 与回答正确落库。子 Run 与父 Run 最终 `completed`，最终回复可见。
- 证据：`uui47-browser-report.json`、`screenshots/uui47-before-reload.png`、`screenshots/uui47-after-reload.png`、`screenshots/uui47-final.png`。

### 5.3 UUI-48 双子任务并发等待与独立提交：通过

- 会话：`sess_050eae0290484cbeb9487db20d1a9257`；调研助手子 Run：`run_b51f3a58532847cb866e7a00e0f17ea5`；财务助手子 Run：`run_29b0b87be75e4a84ae1a0f325618e9fc`。
- 两个子 Run 同时为 `waiting_for_user_action`，各自待办两项；两侧使用相同协议审批调用 ID `call_multi_sbx`，输入请求 ID 不同。
- 停靠卡片总页数 `1 / 4`，首项来源“来自：#1 调研助手”，提交禁用；选中 A 的确认执行后进入 A 输入页，再通过顶部分页到 `3 / 4`、`4 / 4` 处理 B，来源变为“来自：#2 财务助手”，进度与已选状态独立。
- 返回 `2 / 4` 时 A 的批准选择保留、输入仍未作答、提交禁用；补选生产环境后 A 组 `2 / 2`、提交启用。全过程请求数为 0。
- 提交 A：仅一次请求到 A 的 Run ID，HTTP 200，`status = queued`；载荷 `approvals = [{ call_id: call_multi_sbx, decision: approve, expected_script_sha256: f9fa5e73… }]`，`inputs = [{ input_request_id: inpreq_26fb…, text: 生产环境 }]`。
- A 提交后卡片自动定位至“来自：#2 财务助手”，分页变为 `1 / 2`，该组进度直接为 `2 / 2`、拒绝执行与测试环境草稿保留、提交按钮可用；输入器仍显示“请先完成待处理项”禁用。该请求体与 A 的请求体、Run ID、`request_id` 和输入请求 ID 均不同。
- 提交 B：仅一次请求到 B 的 Run ID，HTTP 200，`status = queued`；载荷 `approvals = [{ call_id: call_multi_sbx, decision: reject }]`（拒绝不带哈希），`inputs = [{ input_request_id: inpreq_b2d5…, text: 测试环境 }]`。B 的请求体不包含 A 的 Run ID 或输入请求 ID。
- 最终结果：A 子 Run `completed`，沙盒工具 `completed`；B 子 Run `completed`，沙盒工具 `cancelled`、`error_code = tool_approval_rejected`，其输入工具 `completed`；父 Run `completed`，主对话最终回复“最终报告：调研与财务两个子任务均已独立完成。”。两个子 Run 各只有一次 `run_waiting_for_user_action`。停靠卡片隐藏，界面无 console/page error。
- 证据：`uui48-browser-report.json`、`screenshots/uui48-waiting.png`、`screenshots/uui48-after-a.png`、`screenshots/uui48-final.png`。

### 5.4 UUI-45 主对话混合批次：阻塞

按 UUI-45 步骤发送提示并由模型返回主任务直接工具批次后，主 Run 直接尝试执行并因 D1 失败，没有 `waiting_for_user_action` 或停靠卡片。用例无法继续到选择与提交步骤。证据见第 4 节 D1。

## 6. 真实 HTTP、事务与并发验收

`uui-api-suite.py` 通过真实后端 HTTP、PostgreSQL、Redis、Run Worker 与本地模型辅助服务执行，以下检查通过：

- 旧单条端点 `POST .../input-requests/{id}/answer` 与 `POST .../tool-calls/{id}/approval` 返回 404，挂起 Run 的待办保持不变。
- 非法请求：缺失或空白 `request_id`、129 字符 `request_id`、空审批与空输入、缺少输入项、缺少审批项、未知审批 ID、重复审批 ID、纯空白回答、32001 字符回答均返回预期 400 及错误码；非法决策枚举返回 422 `request_invalid`。这些失败请求共用一个待办 Run 后仍保持 `waiting_for_user_action`、2 项待办，幂等记录数为 0。
- 未认证提交返回 401；另一普通用户向该会话提交返回 404 `session_not_found`，状态无变化。
- 正常提交返回 200、`status = queued`、`replayed = false`；立即重放返回 200、`replayed = true`；Run 完成后重放返回 200、`status = completed`、`replayed = true`。事件统计保持 `run_queued = 2`（首次自动入队一次、提交后恢复入队一次）、审批决策事件 1、输入回答事件 1、`run_requests = 1`。
- 同一 `request_id` 修改决策返回 409 `run_request_conflict`；在已完成 Run 使用新键返回 409 `run_not_waiting_for_user_action`。
- 两个沙盒审批中第一项哈希正确、第二项哈希错误时返回 409 `sandbox_approval_hash_mismatch`；Run 保持等待态、待办仍为 3、事件序号 3 不变、回滚后新增决策/入队事件为 0、当前 Run 幂等记录为 0。使用同一 `request_id` 修正为两个正确哈希加输入回答后提交成功，两个沙盒工具与输入工具最终全部 `completed`。
- 两个线程并发提交相同 `request_id` 与相同载荷：两个 HTTP 200，`replayed` 分别 `false`、`true`；真实数据库仅 1 条幂等记录、1 条审批决策事件、2 条 `run_queued`（初始与恢复），恢复执行只应用一次。
- 两个线程并发使用不同 `request_id` 操作同一等待 Run：返回 200 与 409 各一个；胜出请求的决定、回答与恢复执行一致，未出现混合载荷，真实数据库只有胜出键的 1 条幂等记录。
- 两条未知字段检查与 UUI-17 预期不一致，详见 D4。

证据：`uui-api-suite-report.json`、`uui-api-suite.out`。

## 7. 范围外或既有失败

以下失败在本轮执行中真实复现，与统一交互核心通过结论分开记录。用户已说明其中部分为既有失败；本轮仅记录日志，未修复。

### 7.1 前端 Vitest 8 项失败

| 文件 | 失败数 | 现象 |
| --- | --- | --- |
| `src/features/chat/subagentChat.test.tsx` | 5 | 查询 `role="dialog"`、名称“协作任务详情”超时；影响子任务详情抽屉的“前往补充/前往处理”自动化验证 |
| `src/features/chat/runStream.test.tsx` | 1 | `subagent_status_changed` 的 `sub_run_id` 为三个空格时，透传 `subRunId: "   "`，断言期望省略 |
| `src/features/skills/adminSkillDualMode.test.tsx` | 1 | 授权编辑器仍出现“附加授权类型”下拉，断言其不存在失败 |
| `src/shared/ui/MarkdownContent.parity.test.tsx` | 1 | 固定随机样本分块渲染与整篇渲染差异，样本为引用定义换行文本 |

日志：`frontend/vitest.log`。统一交互相关定向 5 个文件、46 项全部通过，详见 `frontend/vitest-targeted-unified.log`。

### 7.2 路由夹具 Playwright 8 项失败

首轮全量 31 项中 23 项通过。统一交互相关 `mixedInteractions.spec.ts` 2/2、`subagentUserInput.spec.ts` 2/2 通过，主工作台相关场景通过。

失败集中在：

- `admin.spec.ts` 7 项：模型创建、工具筛选、审批摘要模板编辑、智能生成及失败回退、管理端版式与弹窗规格；多项以 30 秒定位或请求等待超时结束。
- `workbench.spec.ts` 场景 7：部门管理员在线发布 Markdown 模板技能并推荐首页。

管理端以 `--workers=1` 串行复跑 13 项：6 项通过、7 项失败，与首轮管理端失败集合一致，失败不依赖并行负载。复跑日志为 `frontend/playwright-admin-rerun.log`，首轮完整日志为 `frontend/playwright-mock-e2e.log`。

### 7.3 后端全量 52 项失败或错误

`mvn -f backend/pom.xml test` 在导出测试数据库与 Redis 环境后执行，共 876 项，19 失败、33 错误、119 跳过。结果分为：

- **可确认的环境因素**：`ApplicationConfigBindingTest` 3 项在带有 `ATHENA_*` 覆盖变量时失败；清除这些环境变量单独重跑 3/3 通过，日志为 `backend/config-binding-isolated.log`。该 3 项不计入产品缺陷。
- **过期的测试数据库夹具**：多个测试仍向已由迁移删除或重构的列插入数据，例如 `mcp_tools.parameter_labels`、`mcp_tools.result_labels`，或旧版 `llm_model_profile_versions.api_key_ciphertext` 等。涉及 `RunServiceTest`、`SubagentRoundPgIntegrationTest`、`SessionControllerTest`、`SessionServiceTest`、`SessionPurgeServiceTest`、`MessageControllerTest`、`MessageServiceTest`、`ProjectServiceExtendedTest`、`SubagentServiceExtendedTest` 等；另有测试仍使用已失效的模型驱动键，如 `ApprovalSummaryTemplateGenerationTest` 的 `llm_provider_driver_invalid`。
- **其他运行模块失败**：流式与调度相关测试出现断言差异或重复键错误，包括 `RunStreamServiceTest`、`RunStreamOptimizationIntegrationTest`、`RunStreamEpochRedisIntegrationTest`、`RunEventPublisherTest`、`RunWorkerSchedulerTest`、`ContextEpisodeEngineIntegrationTest`；另有 `ArchitectureGuardrailTest` 报告 84 条新增顶层包循环依赖边，`EvalTrialRunnerSubagentTest` 截止时间断言不符。

统一交互定向测试中：`RunInteractionsBatchPgIntegrationTest` 2/2、`SubagentUserInputPgIntegrationTest` 5/5、`RunControllerTest` 2/2、`RunServiceTest` 5/6。全量日志：`backend/full-mvn.log`；定向日志：`backend/targeted-mvn.log`。

## 8. 用例执行状态明细

| 用例 | 状态 | 证据或未覆盖部分 |
| --- | --- | --- |
| UUI-01 | 未执行 | 未构造 V20 存量数据升级夹具；仅验证新库应用至 V21 |
| UUI-02 | 部分通过 | 新库约束、操作枚举、活跃索引实际定义符合；存量升级路径未执行 |
| UUI-03 | 通过 | 真实 API/浏览器观察到两类待处理项字段、ID 与投影 |
| UUI-04 | 部分通过 | 旧单条端点 404；统一枚举有效；OpenAPI 字段命名失败见 D2 |
| UUI-05 | 部分通过 | 真实 HTTP 有效载荷与前端请求体通过；OpenAPI 文档命名见 D2 |
| UUI-06 | 通过 | 子 Run 单次统一挂起；审批、回答、入队事件计数核对 |
| UUI-07 | 部分通过 | 双沙盒批准恢复、单批准与单拒绝；全拒绝子场景未执行 |
| UUI-08 | 部分通过 | 混合内输入回答、工具结果与恢复通过；纯输入独立批次未单独执行 |
| UUI-09 | 通过 | 子任务混合批次单次挂起，待办行与事件核对 |
| UUI-10 | 通过 | 浏览器提交、真实恢复、审批与输入工具结果、最终完成 |
| UUI-11 | 通过 | 真实纯文本聊天冒烟完成，无等待态 |
| UUI-12 | 未执行 | 未执行等待态取消与迟到提交 |
| UUI-13 | 未执行 | 未执行混合批次同轮携委派的延后派发展示 |
| UUI-14 | 通过 | 缺少审批项的请求 400，状态无变化 |
| UUI-15 | 通过 | 缺少输入项的请求 400，状态无变化 |
| UUI-16 | 部分通过 | 缺少项、未知审批、重复审批、空批次通过；未知输入/跨 Run/重复输入未逐一执行 |
| UUI-17 | 失败 | 字段缺失、空白、超长、枚举非法通过；未知 `input_file_ids` 与未知根字段返回 200，预期 422，见 D4 |
| UUI-18 | 部分通过 | 终态新键 409；其余非等待状态未逐一执行 |
| UUI-19 | 通过 | 未认证 401、跨用户 404、无状态变化 |
| UUI-20 | 通过 | 沙盒正确哈希批准执行成功；拒绝不带哈希并保持取消状态 |
| UUI-21 | 通过 | 后项哈希失配整批回滚，修正同键重试成功 |
| UUI-22 | 通过 | 立即重放、完成态延迟重放、无重复写入 |
| UUI-23 | 部分通过 | 同键改决策冲突通过；改回答/跨 Run 子场景未执行 |
| UUI-24 | 通过 | 真实并发同键：一主一重放，一条幂等记录 |
| UUI-25 | 通过 | 真实并发异键：一成功一冲突，无混合决策 |
| UUI-26 | 通过 | 父投影包含子 Run 审批与输入，主待办为空，主消息未混入子提问 |
| UUI-27 | 通过 | 子提交后父通知、子完成、父汇聚完成与子工具结果均核对 |
| UUI-28 | 通过 | UUI-48 双等待子 Run 独立草稿与提交 |
| UUI-29 | 部分通过 | 定向组件/状态测试通过；全量 `runStream` 1 条空格子 Run ID 失败见 7.1 |
| UUI-30 | 通过 | 真实事件刷新、刷新恢复与终态面板消失 |
| UUI-31 | 通过 | 真实卡片挂载位置、单卡分页、空态隐藏；组件覆盖单/空态 |
| UUI-32 | 部分通过 | 组件技能阻断、沙盒哈希与浏览器安全投影通过；>4 项折叠和隐藏参数提示未逐一独立验证 |
| UUI-33 | 通过 | `InteractionDockCard` 单选、多选、其他自由输入定向测试通过 |
| UUI-34 | 通过 | 组件门禁与浏览器“下一项/提交”流程通过 |
| UUI-35 | 通过 | 组件跳过默认文案、即时提交、焦点跳过通过 |
| UUI-36 | 通过 | 真实浏览器单请求全量载荷；组件提交锁与单项先选后提交通过 |
| UUI-37 | 部分通过 | Hook 层失败重试、幂等键复用通过；真实浏览器故障注入与 409 过期草稿未执行 |
| UUI-38 | 部分通过 | 组件数字键、Enter、Esc、焦点隔离与浏览器折叠展开通过；未穷举全部修饰键与输入类型 |
| UUI-39 | 未执行 | 现有统一交互定向测试未包含 Shift+Enter 与 IME 组合态断言 |
| UUI-40 | 部分通过 | 浏览器来源徽标、去重分页、折叠后跳转展开与滚动通过；详情抽屉跳转缺通过证据 |
| UUI-41 | 部分通过 | 浏览器多组分页、草稿隔离、逐组提交通过；真正同时在途的双组提交未执行，Hook 层并发子任务测试通过 |
| UUI-42 | 通过 | `useSessionChatCommands` 子任务成功缓存与 `input_interactions` 乐观补齐定向测试通过 |
| UUI-43 | 未执行 | 未测量停靠卡片在高频流式文本下的渲染次数 |
| UUI-44 | 通过 | 真实浏览器主/子待办锁定发送与附件、停止按钮可用、清除后恢复 |
| UUI-45 | 失败或阻塞 | 主 Agent 工具边界阻断，见 D1 |
| UUI-46 | 通过 | 真实浏览器全链路，证据见 5.1 |
| UUI-47 | 通过 | 真实浏览器刷新、恢复、提交，证据见 5.2 |
| UUI-48 | 通过 | 真实浏览器双子任务独立提交，证据见 5.3 |
| UUI-49 | 未执行 | 未执行评测清理与旧状态负样本回归 |

## 9. 测试缺口

以下内容位于测试用例设计中，本轮没有有效执行证据，不计入通过：

- V20 存量等待状态、历史事件、历史操作迁移与约束重建的升级路径。
- 等待态取消、取消与提交竞争、纯输入独立批次、纯审批全部拒绝。
- 混合批次同轮延期委派子智能体、未知输入项/跨 Run 项/重复输入项、其他非等待状态逐项校验。
- 自由输入框 `Shift + Enter`、`Alt + Enter` 与 `isComposing`、`keyCode = 229` 的 IME 组合态。
- 真实浏览器故障注入：网络响应丢失后的相同键重试、409 后草稿清理。
- 子任务详情抽屉中的统一跳转真实浏览器验证；该路径的现有 Vitest 抽屉用例失败。
- 停靠卡片的流式重渲染次数、评测活跃状态清理。

## 10. 后续建议

1. D1 已按“主对话直接承载审批与输入”完成修复与复验，见第 11 节。
2. D2 已按 snake_case 统一运行时 OpenAPI、生成类型和 HTTP 契约，见第 11 节。
3. 修复 D3 等过期测试夹具，使后端定向与全量门禁可执行；测试代码修复属于后续独立变更。
4. 确认 D4 未知字段策略，并同步用例预期。
5. 为第 9 节缺口补充自动化，特别是 IME、故障恢复与抽屉跳转。

## 11. D1、D2 修复内容与最终复验

修复日期：2026-12-24 22:18 至 22:31（Asia/Shanghai）。最终证据目录：`var/e2e/run-20261224-2225-fix/`。

### 11.1 主对话直接承载审批与输入

- **工具边界**：`MainAgentToolPolicy` 继续保留记忆、会话上下文与子智能体调度能力，新增 `request_user_input`；`ToolDescriptor` 增加 `requiresApproval` 与 `approvalWorkflowAccess`，主对话可获取需要人工审批的工具。
- **MCP**：`McpToolProvider` 对主对话仅暴露 `requires_approval = true` 的 MCP 工具；无需审批的 MCP 工具继续仅由子智能体使用，主对话调用仍返回 `main_agent_business_tool_forbidden`。
- **沙盒**：`SandboxToolProvider` 在 `tool_requires_approval = true` 时向主对话暴露 `sandbox_execute`；关闭审批要求时不暴露给主对话。子智能体默认开放规则保持不变。
- **技能**：存在需要审批的技能脚本时，主对话可获取 `skill_load`、`skill_read_resource`、`skill_execute`；主对话执行技能脚本仅在所选技能的 `scriptRequiresApproval = true` 时放行，无审批要求的技能执行仍由子智能体承担。
- **用户输入**：`BuiltinCoreToolProvider` 与 `ToolRoundCoordinator` 移除主对话调用 `request_user_input` 的拒绝分支；主任务可使用现有统一停靠卡片、批量提交、上下文截止序号与消息落库链路。
- **底层兼容**：仅对已解析到 Run 的调用执行主/子智能体边界；工具桥的无 Run 底层调用继续按原语义工作。
- **提示词**：新增 `V22__enable_main_agent_direct_approval_and_input.sql`，写入 `sysprompt_main_v4`，明确审批工具与 `request_user_input` 可直连，无需审批的普通业务工具继续委派子智能体；仅当当前主提示词仍为 `sysprompt_main_v3` 时切换指针。
- **新增回归**：`MainAgentToolPolicyTest`、`AthenaToolExecutionBridgeTest` 增补主任务沙盒、MCP 审批、技能审批与用户输入可见性/准备断言；`SubagentUserInputPgIntegrationTest` 新增 `mainRunDirectMixedInteractionSuspendsAndResumesAtomically`，在真实 PostgreSQL/Redis 中验证主 Run 单次挂起、混合提交、回答消息、工具恢复与最终完成。

最终数据库迁移与真实浏览器结果：

- 新库 Flyway 最新版本 22，主提示词当前指针 `sysprompt_main_v4`。
- UUI-45 模型出站工具列表：`memory_search`、`memory_save`、`memory_update`、`memory_delete`、`list_session_files`、`read_session_file`、`search_session_history`、`get_tool_call_result`、`request_user_input`、`sandbox_execute`、`dispatch_subagents`。
- 主 Run 状态链：`queued → running → waiting_for_user_action → queued → running → completed`。挂起后 `pending_interactions` 同时包含 `sandbox_execute` 的审批项与 `request_user_input` 的输入项；浏览器停靠卡片无子智能体来源徽标。
- 浏览器仅发送一次 `POST /api/v1/sessions/{sid}/runs/{mainRunId}/interactions/submit`；载荷含批准哈希 `19d8625c…` 与回答 `生产环境`。真实沙盒执行成功，`request_user_input` 工具由回答闭合为 `completed`。
- 主对话消息顺序为：用户原始请求、助手问题“请选择发布环境”、用户回答“生产环境”、助手最终报告。停靠卡片隐藏，输入器解锁，最终 `generating_badge_count = 0`。
- UUI-45 最终报告：`uui45-browser-report.json`，`result = PASS`，`console_errors = []`、`page_errors = []`；会话 `sess_1733c92863344dc88603ef682d469912`，Run `run_694e0e06a66a45e58ef205dcfb43acf1`。
- 同库最终回归：UUI-46 `PASS`（`sess_41100bebf61f400b8a5b91df9e96f3a0`，1 次请求）、UUI-47 `PASS`（`sess_6b2b9035e8a149348a6749c3714253fc`，1 次请求）、UUI-48 `PASS`（`sess_553b98ac89a744ec858641058dd3e159`，2 次请求）。

最终自动化结果：

```text
OpenApiSnakeCaseCustomizerTest          1/1
MainAgentToolPolicyTest                 2/2
AthenaToolExecutionBridgeTest          22/22
SandboxToolProviderTest                 3/3
SkillToolProviderTest                   2/2
RunInteractionsBatchPgIntegrationTest   2/2
SubagentUserInputPgIntegrationTest      6/6
RunControllerTest                       2/2
RunExecutorTest                        22/22
```

### 11.2 OpenAPI 统一 snake_case

- 新增 `OpenApiSnakeCaseCustomizer`，在 Springdoc 生成文档后统一转换组件与内联 Schema 的 `properties`、`required`、`discriminator.propertyName` 及数组、组合、`not`、附件属性等嵌套 Schema。
- 运行时 `/v3/api-docs` 中 `ToolApprovalDecisionItem` 字段为 `call_id`、`decision`、`expected_script_sha256`；`UserInputAnswerItem` 为 `input_request_id`、`text`；`RunInteractionsSubmitRequest` 为 `request_id`、`approvals`、`inputs`；`RunPendingInteractionResponse` 与 `RunPendingToolApprovalResponse` 全部为 snake_case。
- 递归扫描运行时 OpenAPI 全部 `properties` 映射，含大写字母的属性名数量为 0。
- 使用 `openapi-typescript 7.13.0` 从修复后的 `/v3/api-docs` 重新生成类型到 `openapi-generated-schema.d.ts`，批量审批与待处理交互字段全部为 snake_case；前端现有代码类型检查保持通过。
- 单元测试 `OpenApiSnakeCaseCustomizerTest` 验证 camelCase 属性、必填列表、已 snake_case 属性、数组嵌套对象及判别器字段的转换。

### 11.3 本轮未处理事项

- D3：过期 `RunServiceTest` 测试夹具仍未修改。
- D4：未知字段宽容行为保持不变，接口验收仍为 31/33。
- 第 7 节既有前端、路由夹具 Playwright 与后端全量基线失败未处理。
- 第 9 节测试缺口未新增实现；本轮只补充了主任务审批/输入与 OpenAPI 命名相关回归。

## 12. 剩余缺陷修复、严格契约与最终验证

最终修复与复验日期：2026-12-24 22:32 至 23:40（Asia/Shanghai）。此前第 1 至 11 节保留原始记录；本节记录其后的修复与当前结果。

### 12.1 真实链路发现并修复的并发缺陷

- 现象：UUI-48 两个子任务各自提交后并发恢复，其中一个 `sandbox_execute` 已批准并真实执行，落库工具结果时后端报 `DeadlockLoserDataAccessException`，子 Run 以 `run_execution_unexpected_error` 失败；浏览器观察到 `child_a = failed`，工具停在 `executing`。
- 根因：`ExecutionMessageWriter` 在事务内先取得会话级执行序列咨询锁，再由 `execution_messages.session_id` 外键取得 `sessions` 的键共享锁；并发挂起/恢复事务先持有 `sessions FOR UPDATE` 再进入消息写入，形成 advisory lock 与行锁的反向获取。
- 修复：`ExecutionMessageMapper.lockSessionForExecutionSequence` 在取得咨询锁之前先对同一会话行取得 `FOR KEY SHARE`，所有执行消息写入统一按“会话行锁 → 序列咨询锁 → 写入”排序。`ExecutionMessageWriterLockOrderIntegrationTest` 在真实 PostgreSQL 上用两个并发事务固定该锁顺序并验证两条执行消息均落库且序号为 1、2。
- 复验：最终编译版本上 UUI-48 连续三次真实浏览器复验均通过，两个子任务的沙盒批准执行成功、拒绝项保持取消、输入均完成、父任务完成；最终后端日志 `run_execution_unexpected_error`、`deadlock detected` 与 `ERROR` 条数均为 0。包含该修复的最终四条真实链路另在第 12.4 节列出。

### 12.2 其余产品修复

- **回收代次不再允许旧执行者继续写流**：`RunEventPublisher.applyTerminalRetention(runId, reclaimedEpoch)` 在代次匹配时把元数据标记为 `incomplete / epoch_reclaimed` 再设置终态 TTL，旧代次的增量写入返回拒绝，已写入的流历史保留；不匹配的回收请求不改元数据。`RunStreamEpochRedisIntegrationTest` 全部通过。
- **历史快照可读**：`RunContextSnapshotStore` 使用独立的兼容读取映射器忽略旧载荷中的未知字段，v1 `content` 快照重新可读取并由 `schemaVersion` 识别为失效缓存；当前写入仍只产生 v2 `parts` 结构。`RunContextSnapshotStoreTest` 全部通过。
- **严格 HTTP 未知字段**：Spring MVC 的 `Jackson2ObjectMapperBuilderCustomizer` 开启 `FAIL_ON_UNKNOWN_PROPERTIES`；请求体未知根字段与嵌套未知字段由真实 HTTP 返回 422 `request_invalid`，内部 Redis/JSONB/LLM 载荷不沿用该严格策略。真实接口套件由 31/33 提升为 33/33。
- **主任务与子任务交互**：保持第 11 节的主 Agent 直接审批/输入与 OpenAPI snake_case 修复；`SubagentProjectionService` 对任务、待输入、待审批按 `task_index`、创建时间、稳定 ID 排序，`AutoTitleAndProjectionTest` 通过真实行数据验证任务 ID 序与 `task_index = 1/2/3` 一致。
- **流式 Markdown**：引用式链接定义在末尾未以换行结束时仍按定义识别并前置到引用块，移除定义块及块尾空白，修复有序列表后的定义导致的 DOM 换行差异；2,000 组固定伪随机输入分块与整篇渲染完全一致。

### 12.3 前端修复与自动化基线

- `useRunStream`：空白 `sub_run_id` 归一化为无子 Run，不再建立错误流；`runStream.test.tsx` 通过。
- `SubagentDetailDrawer`：移除覆盖可访问标题的 `aria-label`，保留“协作任务详情”可访问名称前缀；同步父投影时忽略非终态同状态的运行中详情，避免无效缓存写回循环；子任务回归用例全部通过。
- `VisibilityGrantsEditor`：新增 `allowUserTarget`，部门管理员在通用知识库编辑中仍可选择“指定用户/指定部门”且不显示角色项，在线模板技能场景只保留部门并隐藏单选项的授权类型下拉；对应三组 Vitest 与工作台场景 7 通过。
- 管理端路由夹具补齐供应商驱动与列表响应，按当前模型“所属供应商/协议”契约创建模型；工具展示用例迁移到参数摘要模板、结果摘要模板、必填校验与真实生成端点；工具筛选清空使用缓存时不再等待不会发生的重复网络请求。Playwright 管理端 13 项与工作台场景 7 均通过。
- `InteractionDockCard.test.tsx` 新增自由输入 `isComposing`、`keyCode = 229`、`Shift+Enter`、`Alt+Enter` 不提交且保留文本，普通 Enter 仅提交一次的断言。
- 负载敏感的两项前端测试显式提高超时：Markdown 2,000 组随机回归 20 秒，子任务等待输入全流程 15 秒；断言未放宽。

### 12.4 最终真实端到端结果

环境：当前工作区最终编译类启动的 `127.0.0.1:18000`，独立 PostgreSQL 库 `athena_uui_e2e_fix_20261224`（V22），Redis 逻辑库 1，Vite `127.0.0.1:14173`，可控模型辅助服务 `127.0.0.1:18999`，真实沙盒网关 `127.0.0.1:8090`。首次复验因沿用 `.env` 的 `host.docker.internal:8090` 在宿主机不可达而返回 `sandbox_unavailable`；改用宿主机可达的 `127.0.0.1:8090` 后全部真实沙盒执行完成，该环境地址不属于产品缺陷。

| 验收 | 最终结果 | 关键证据 |
| --- | --- | --- |
| UUI-45 主对话直接混合审批与输入 | 通过 | 真实 `sandbox_execute` 与 `request_user_input` 均 `completed`；单次批量提交；无控制台或页面错误 |
| UUI-46 子任务混合批次 | 通过 | 单次提交；子任务与父任务 `completed`；沙盒与输入工具均 `completed` |
| UUI-47 刷新恢复 | 通过 | 刷新前后停靠卡片保持审批、输入和草稿；提交后父子任务完成且最终消息可见 |
| UUI-48 双子任务独立提交 | 通过 | 两组草稿隔离、两次独立提交、调研沙盒 `completed`、财务拒绝 `cancelled/tool_approval_rejected`、父子均 `completed`；锁修复后另连续三次通过 |
| 真实 HTTP/数据库接口套件 | 33/33 通过 | 旧端点 404、无权 401/404、漏项/重复项/非法文本、未知字段 422、同键重放、异键冲突、并发同键与异键、后项哈希失败整批回滚、修正后复用键执行成功 |

最终真实浏览器证据更新于 `var/e2e/run-20261224-2225-fix/`：UUI-45 会话 `sess_6a5a8250744b4bceb7ffe95b5532cb45`，UUI-46 `sess_5cf0a1b3011c4bb2add94fa14c307174`，UUI-47 `sess_331fdda9068249efbb0d0846e99d7c8f`，UUI-48 `sess_c944f88a589e4b8cb4c7d1d607c57762`。四份浏览器报告均为 `result = PASS`、`console_errors = []`、`page_errors = []`；接口报告为 `passed = 33, failed = 0`。最终日志副本位于 `var/e2e/run-20261224-2225-fix/automated/`。

### 12.5 最终自动化门禁

| 门禁 | 结果 | 说明 |
| --- | --- | --- |
| 前端 Vitest | 63 文件、670 项全部通过 | 较初始 667 项新增 3 项（输入法/组合键覆盖及相关迁移） |
| 前端 TypeScript / ESLint | 通过 | `tsc --noEmit` 退出 0；ESLint 0 error、1 条既有 `ExecutionProgressAccordion` Hook 依赖 warning |
| Playwright 路由夹具 | 31/31 通过 | 管理端 13 项、其余个人技能/子智能体/工作台场景全部通过；属于确定性 HTTP 夹具，真实后端证据见 12.4 |
| 后端 Maven 全量 | 最终统计见下段 | 真实 PostgreSQL/Redis；架构门禁剩余项见 12.6 |

后端全量复验中，过期夹具已迁移到当前 V18 模型配置（供应商必填、旧密钥列已删除）与 V17 MCP 工具契约（移除标签列、摘要模板必填、真实 PDF/OCR 等生成使用 `standard_openai`），系统提示词当前版本断言更新为 `sysprompt_main_v4` 及 4 个迁移版本。流式事件用例改为当前契约：业务事件持久化到数据库并通过 Pub/Sub 唤醒后按游标从数据库重放，Redis Stream 仅承载当前代次增量；子任务读取最终输出、投影稳定排序、工具元数据必填模板拒绝清空、评测截止时间按数据库 `execution_started_at` 计算相对时长、知识任务在 JVM 与数据库时钟存在毫秒偏差时按计划时间重试认领、配置测试隔离宿主环境变量等均用真实数据库验证。

- 并发锁顺序回归新增前的全量结果：879 项中当时为 878 项，`Failures: 1, Errors: 0, Skipped: 50`，失败仅为架构门禁，827 项通过。
- 加入锁顺序回归后的最终全量：879 项，`Failures: 2, Errors: 0, Skipped: 50`，其中一项为架构门禁，另一项 `SkillControllerExtendedTest.exercisesAll21SkillEndpointsAgainstRealPgAndMinio` 在实际技能脚本输出处得到空字符串。该次全量与 Docker 镜像构建并行，构建进程因内存不足被系统终止；随后停止构建负载，单独连续重跑该技能测试两次均通过（每次 1/1）。该项属于资源竞争下的测试稳定性问题，未确认为业务逻辑回归，也不计为稳定通过。
- 测试日志：`automated/backend-full-iter2.log`（锁顺序回归前完整通过除架构项外全部）、`automated/backend-full-final.log`（含新回归的最终全量）、`automated/backend-lock-order-and-knowledge.log`（新增锁回归与知识调度通过）、`automated/backend-skill-isolated-1.log`、`automated/backend-skill-isolated-2.log`。
- 后续新增 `UnifiedInteractionMigrationPgTest`，在真实 PostgreSQL 独立 schema 先用 Flyway 精确迁至 V20，写入旧 `waiting_for_input`、`waiting_for_approval` Run、旧 `run_waiting_for_input`、`run_waiting_for_approval` 事件以及 `answer`、`decide_tool_approval` 历史幂等记录，再升级至最新 V22。断言两类旧状态转换为 `waiting_for_user_action`、终态保持不变，两类旧事件转换为 `run_waiting_for_user_action`、普通事件不变，历史操作保留且允许新 `submit_interactions`，非法操作和旧状态被新约束拒绝，新统一状态主 Run 唯一索引阻止同会话第二个等待 Run，当前提示词切换为 `sysprompt_main_v4`。该测试单独运行 `Tests run: 1, Failures: 0, Errors: 0`；日志 `automated/backend-migration-upgrade.log`。

### 12.6 剩余问题与未补齐验证

- **架构门禁仍失败 1 项**：`ArchitectureGuardrailTest.no_new_top_level_package_cycles` 报告 84 条顶层包循环依赖边，基线文件为空，本次未通过修改基线或放宽规则规避。其余后端全量失败与错误为 0。该问题涉及多个既有业务包的依赖重构，未在本轮交互修复中完成。
- V20 到 V22 存量等待状态、历史事件、历史幂等记录与约束重建已由 `UnifiedInteractionMigrationPgTest` 在真实独立 schema 上逐项断言；实际开发库也已完成 V20 到 V22 升级。该迁移测试未包含开发库中所有业务表的逐行快照比对。
- 真实浏览器网络响应丢失后的同键恢复、409 后过期草稿清理、结束态取消与提交同时到达的竞争、停靠卡片流式重渲染计数与评测清理未新增独立端到端用例；已有真实接口并发同键/异键、整批回滚与普通终态拒绝作为相应边界证据。

### 12.7 容器镜像重建与实际开发库升级

- 使用 `docker compose -f compose.yml build backend frontend` 重建 `athena-backend:latest` 与 `athena-frontend:latest`，两次镜像均从当前工作区成功产出；第一次与后端全量测试并行时 Docker 构建进程因系统内存不足被终止，停止并行负载后重建成功。
- 重建后的后端监听宿主机 `127.0.0.1:8000`，认证能力端点 `/api/v1/auth/providers` 返回 HTTP 200，容器状态 `healthy`；重建后的前端监听宿主机 `127.0.0.1:8081`，首页返回 HTTP 200，容器状态 `running`。
- 原开发数据库 `athena_java` 的迁移历史止于 V20，旧镜像内 V1 的校验和与当前仓库不同，直接启动新镜像触发 Flyway 校验失败。执行 Flyway `repair` 只对齐已应用迁移的校验和（`aligned=1, removed=0`）后，新容器自动执行 V21、V22，查询 `flyway_schema_history` 得到 `21|true`、`22|true`，服务启动并健康。
- 上述实际升级验证了旧库到 V22 的约束重建、状态转换和提示词切换可执行；未对开发库中历史业务行做额外修改，也未将其表述为完整的存量转换逐行测试。

## 13. 架构门禁循环依赖修复（2026-12-25）

最终结果：`ArchitectureGuardrailTest` **2/2 通过**，84 条新增顶层包循环依赖边清零；`legacy-cycle-edges-baseline.txt` 保持为空，未排除包、未改变门禁粒度、未放宽规则。此前第 12.6、12.7 节关于架构未解决的描述为历史状态，以本节为准。

根因拆分为两个独立耦合点：

- **配置装配层跨业务域**：`MetricsConfig` 直接读取 `AccessPolicyService` 与 `MemoryIndexService`，`RedisStreamConfig` 同时组装访问策略、Run 通知中心和执行控制注册表。其他业务包依赖 `config` 形成反向路径，使 `config -> access/memory/run` 把其余包连成 20 包强连通分量。将指标绑定迁至 `com.athena.observability.MetricsConfig`，将共享 Redis Pub/Sub 适配器迁至 `com.athena.pubsub.RedisStreamConfig`，配置层不再引用业务实现。该步后剩余环路仅为 `access <-> org` 两条边。
- **组织服务直接失效授权缓存**：`OrgService` 直接依赖 `AccessPolicyService.evictUserSnapshotAfterCommit`，与授权策略读取组织用户、部门、管辖范围的依赖构成双向环。新增组织领域事件 `com.athena.org.event.UserAccessChangedEvent`；`OrgService` 仅发布事件，`com.athena.access.service.OrgUserAccessCacheInvalidator` 监听事件并沿用原事务提交后缓存失效与 Redis 广播语义。授权模块继续单向读取组织数据，组织模块不再依赖授权服务。

验证证据：

- 定向回归 8 个测试类、**45 项全部通过**：架构门禁 2、Redis 配置 4、配置绑定 4、授权缓存 6、授权服务 9、授权扩展 3、组织服务 14、Mock 组织初始化 3；日志 `automated/architecture-stage-targeted.log`。
- 后端全量 `mvn test`：**880 项，Failures 0，Skipped 50，Errors 1**；唯一 Error 是既有 `McpTransportClientConcurrencyStressTest` 并发压力场景返回 `mcp_tool_protocol_failed`，与配置类移动及组织事件无调用关系。单独连续隔离重跑两次均为 4/4 通过，日志 `automated/mcp-stress-isolated-1.log`，确认属于压力测试波动。
- 重建后端 Docker 镜像并重启容器，随后核对 `/api/v1/auth/providers` 与前端首页状态。
