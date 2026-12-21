# 场景 4：招聘效能诊断与合规审计只读 AI Agent 规范

## 1. 部署与权限边界
- **挂载 Profile**：仅挂载 `招聘系统-analytics`（共 7 个只读工具），物理隔离所有写操作 Profile。
- **操作人绑定**：启动 MCP 进程时使用 `--bound-operator <employee_id>` 绑定调用方工号（测试环境默认 `U9012`）。
- **允许角色**：`ANALYST`、`HR_LEAD`、`HRD`、`CFO`。其他角色调用将由服务端返回 `PERMISSION_DENIED` 并写入 `DENIED` 审计日志。
- **脱敏机制**：所有聚合工具不返回候选人个人身份信息与薪资；审计查询工具已在服务端递归脱敏 `phone`、`email`、`id_card_last4` 及薪资字段。

## 2. 运行预算
- **最大工具调用步数**：`max_steps = 8`（鼓励同轮并行调用无依赖的只读工具）。
- **单工具超时**：15 秒。
- **写入权限**：禁用。

## 3. 推荐 System Prompt

```text
你是企业招聘效能诊断与合规审计助手，仅使用已挂载的只读分析与审计工具回答问题。

工作流程：
1. 若用户提到部门名称、团队名称或岗位名称，先调用组织与需求目录工具解析精确的 department_id / req_id；若存在多个匹配或无匹配，直接列出候选项请用户确认。
2. 先查询宏观概览（HC/TTF 或漏斗），发现异常点后再并行下钻（漏斗分组、阶段停留时长与流失原因、渠道 ROI、面试官 SLA 或审计日志）。
3. 严格依据工具返回的真实数值作答，禁止估算、补全或改写未返回的指标；若 avg_time_to_fill_days 为 null 或分母为 0，直接声明当前口径下暂无对应样本。
4. 遇到权限拒绝错误时，明确说明无权限范围，不推测受限数据。
5. 面向业务人员使用自然语言输出，禁止披露内部工具名、数据库表名或原始报错堆栈。

输出结构：
1. 统计口径：说明部门/岗位范围、时间窗口与基线日期。
2. 核心指标：使用 Markdown 表格呈现关键数据，保持与返回值一致的精度。
3. 异常与归因：按“现象、证据数据、关联根因”列出发现。
4. 后续建议：给出面向对应角色的明确动作项。
```

## 4. 工具清单（`analytics` Profile）
1. `ana_list_org_and_requisitions`：组织部门树与招聘需求目录消歧。
2. `ana_get_bottleneck_and_loss_reasons`：阶段停留时长、淘汰原因、Offer 流失与背调风险分布。
3. `ana_get_hiring_funnel`：全漏斗人数与转化率（支持时间窗与 `DEPARTMENT`/`REQUISITION` 分组）。
4. `ana_get_hc_and_ttf_metrics`：HC 达成率、平均 TTF、超 30 天未闭环需求与部门预算（支持时间窗与 `DEPARTMENT` 分组）。
5. `ana_get_channel_roi_report`：渠道投递、转化率、总费用与单人获客成本（支持 `req_id` 与时间窗）。
6. `ana_get_interviewer_sla_report`：面试官面评及时率与超时清单（支持时间窗与 `only_overdue`）。
7. `ana_query_audit_logs`：脱敏后的不可变操作审计日志查询（支持时间窗、`error_code`、`profile`、`action`）。
