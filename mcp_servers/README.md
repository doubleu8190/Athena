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
