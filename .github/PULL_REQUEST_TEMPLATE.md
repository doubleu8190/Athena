## 变更目标与背景

- 关联 Issue / 设计文档：
- 改动摘要：

## 风险等级与审核路由

- [ ] `SINGLE_REVIEWER`（常规改动：业务增删 ≤ 300 行、触及 < 3 个顶层包且未命中高风险路径）
- [ ] `MULTI_PERSPECTIVE`（大/高风险改动，命中原因：________________）

## 本地门禁与测试结果

- [ ] `scripts/review/gate.sh --fast` 通过（Checkstyle + ArchUnit）
- [ ] `scripts/review/gate.sh --affected-tests` 通过（或说明仅在 CI 执行的原因）
- [ ] 涉及核心主流程 / 权限边界 / 契约变更时，已附 E2E 验证记录
- [ ] 未新增 Checkstyle 豁免、ArchUnit Baseline 或测试专用生产代码

## AI 审核结论

- 本地报告路径（可选，不入库）：`var/review-reports/...`
- [ ] P0 问题已清零（或已完成复审）
- 暂缓处理的 P1 / 技术债（无则填“无”）：
  - 

## 数据库迁移与回滚说明

- 是否包含 Flyway 迁移脚本：否 / 是（脚本名：`V__...sql`）
- 滚动发布兼容性与回滚方案（无则填“无”）：
