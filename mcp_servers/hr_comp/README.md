# 星辰智联薪酬、考勤与社保个税模拟 stdio MCP Server (`hr_comp`)

提供月度考勤 (`2026-11`/`2026-12`)、三地（上海张江/北京/成都）社保公积金、晋升分段计薪、离职经济补偿 (`N`/`N+1`/`2N`) 与未休年假 `300%` 折算、月度发薪批次提交及社保增减员申报共 5 个 HR 专属工具。

## 状态重置

```sh
/usr/bin/python3 /app/mcp_servers/hr_comp/mcp_server.py --state-file /app/var/hr-comp-state.json --reset-state
```
