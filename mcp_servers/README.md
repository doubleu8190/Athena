# 本地 stdio MCP Server

此目录用于存放本地联调与测试/演示用的管理员维护 stdio MCP Server 源码（例如 `payroll/` 薪资闭环示例与 `hroa/` 企业 HR/OA 联调 Server）。后端生产镜像默认**不打包**本目录，以保持镜像干净最小化。删除或修改文件前应先核对环境中已注册的 MCP 配置。

## 约定

- 实现仅使用 Python，入口由镜像内的绝对 Python 解释器 `/usr/local/bin/python` 启动。
- 不安装或引入额外依赖，只使用镜像中已安装的 Python 依赖和系统能力。启动时不得调用 `pip`、`uv`、`npx` 或从网络下载代码。
- 每个 Server 建议使用独立子目录，例如 `mcp_servers/example/server.py`。在测试栈只读挂载后对应容器路径为 `/app/mcp_servers/example/server.py`。
- `mcp_servers/payroll/` 保留为本地和隔离环境的测试示例；对应测试与 Skill 源码仍位于 `backend/tests/payroll/`。
- Server 必须使用 stdin/stdout 传输 MCP 协议消息，并把诊断日志写到 stderr。stdout 不能输出日志或其他非协议内容。
- 不要把密码、Token 等秘密写入源码、命令或参数。stdio Server 的环境秘密通过管理 API 的 `secrets` 映射配置。

## 容器内注册

管理员注册 stdio Server 时，`command` 和可选的 `cwd` 必须是绝对路径。以 `example/server.py` 为例，管理 API 的连接配置应为：

```json
{
  "name": "example",
  "transport": "stdio",
  "command": "/usr/local/bin/python",
  "args": ["/app/mcp_servers/example/server.py"],
  "cwd": "/app/mcp_servers/example",
  "secrets": {}
}
```

脚本依赖同一目录中的模块时，建议设置绝对 `cwd`，或由 Server 自行基于 `__file__` 解析资源路径。Athena 不会通过 shell 展开变量、执行管道或拼接命令。

## 容器内挂载与部署

`backend/Dockerfile` **不再将** `mcp_servers/` 打包进后端镜像。启动容器前，请先确保外部基础设施已启动：

```sh
cd infra && ./scripts/infra.sh up
```

随后在 `backend/` 目录执行 `docker compose up -d --build`（默认复用 `application.yml` 中的测试环境配置）。若需在容器内运行 `mcp_servers/` 中的 stdio Server，请在独立部署配置中以只读卷挂载 `./mcp_servers:/app/mcp_servers:ro`，或在企业定制镜像中显式拷贝经审核的 Server 文件；完成后通过管理 API 注册并确认 `tools/list` 发现成功。

## 测试环境招聘 MCP 联动

根目录 `compose.yml` 将 `./mcp_servers` 只读挂载到后端容器的 `/app/mcp_servers`，并创建 `athena-recruitment-state` 命名卷挂载到 `/app/recruitment-state`，保存招聘 SQLite 状态。

`start.sh` 在 `ATHENA_AUTH_MOCK_ENABLED=true` 的非生产环境中完成以下初始化：

1. 在后端容器内执行 `--provision-role-accounts`，为招聘系统 14 个 RBAC 角色补齐 MCP 操作账号。
2. 执行 `mcp_servers/enterprise_recruitment/athena_integration.py`，以测试超级管理员登录 Athena，并通过管理接口幂等注册 8 个 STDIO MCP Server：`招聘系统-recruiter`、`招聘系统-hiring_manager`、`招聘系统-interviewer`、`招聘系统-approver`、`招聘系统-vendor_ops`、`招聘系统-campus_ops`、`招聘系统-analytics`、`招聘系统-sim_admin`。

注册后可发现 53 个招聘工具。Server 使用全公司可见，不绑定 `operator_id`；Athena 通过 `athena.security.identity-bound-params.operator_id=employee_no` 将当前登录用户的 `employee_no` 自动写入招聘工具的 `operator_id`。MockOrgSeeder 同时预置 `U9001` 至 `U9014` 这 14 个 Athena 登录账号（显示名即招聘角色），在 `/select-account` 选择对应账号登录即可按该角色操作招聘系统。直接调用 MCP 时由调用方显式传入 `operator_id`。

手动重新执行联动脚本：

```bash
python3 mcp_servers/enterprise_recruitment/athena_integration.py \
  --athena-url http://127.0.0.1:8000
```

脚本可重复执行，已存在的同名 Server 会跳过并重新核对各 Profile 的工具数量。需要将每个 Profile 绑定到代表性角色账号时，可追加 `--bind-operator`。
