# 星辰智联招聘、背调与 Offer 审批模拟 stdio MCP Server (`hr_ats`)

覆盖岗位编制 HC、候选人面试评价、第三方背调授权与红灯拦截、职级薪资带宽校验与正式 Offer 签发。

| Profile | 建议注册名称 | 权限层级 | 暴露工具 |
| --- | --- | --- | --- |
| `hiring` | `hr_ats_hiring` | 部门级 (`dept_mock_hr` + 授权 `dept_mock_rd`) | `ats_list_open_requisitions`、`ats_list_candidates`、`ats_get_candidate_detail` |
| `ops` | `hr_ats_ops` | 部门级 (`dept_mock_hr`) | `ats_trigger_background_check`、`ats_issue_offer` |

## 状态重置

```sh
/usr/bin/python3 /app/mcp_servers/hr_ats/mcp_server.py --state-file /app/var/hr-ats-state.json --reset-state
```
