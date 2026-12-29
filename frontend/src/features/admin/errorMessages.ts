import { ApiError } from "../../shared/api/client";
import { createApiErrorMessage } from "../../shared/api/errorMessage";

const ADMIN_ERROR_COPY: Record<string, string> = {
  admin_required: "管理员权限已失效，正在重新核验账号。",
  llm_provider_not_found: "该 LLM 供应商不存在或已被删除。",
  llm_provider_name_conflict: "已存在同名供应商，请更换名称。",
  llm_provider_version_conflict:
    "供应商配置已被其他管理员修改，请刷新最新配置后重试。",
  llm_provider_driver_invalid: "不支持的供应商驱动类型，请重新选择。",
  llm_provider_base_url_required: "该驱动类型必须填写服务端点 Base URL。",
  llm_provider_base_url_invalid:
    "Base URL 格式不合法，仅允许安全的 HTTPS 地址。",
  llm_provider_credential_invalid:
    "API Key 无效或超过 16 KiB 安全限制，请检查后重试。",
  llm_provider_catalog_unsupported:
    "当前供应商驱动不支持自动拉取模型目录，请前往「模型与压缩策略」手动添加模型。",
  llm_provider_catalog_auth_failed:
    "同步模型目录鉴权失败（401/403），请检查 API Key 是否有效。",
  llm_provider_catalog_unavailable:
    "上游模型目录服务暂时不可用或返回异常，请稍后重试。",
  llm_provider_invalid:
    "供应商配置参数不合法，请检查名称、驱动与端点设置。",
  llm_provider_sync_failed: "同步上游模型目录失败，请检查地址与 API Key 后重试。",
  llm_provider_disabled: "该供应商当前已停用，请先启用后再操作。",
  llm_provider_in_use:
    "该供应商下存在被系统默认、压缩策略或子智能体引用的模型，请先解除引用后再删除。",
  llm_provider_in_use_by_default_model:
    "该供应商包含系统默认对话模型，请先切换默认模型后再停用或删除。",
  llm_provider_in_use_by_compression_policy:
    "该供应商包含上下文压缩策略所用模型，请先更换压缩模型后再停用或删除。",
  llm_provider_in_use_by_subagent:
    "该供应商下存在被活跃子智能体绑定的模型，请先解除绑定后再删除。",
  llm_protocol_invalid:
    "调用协议不合法或当前供应商驱动不支持该协议，请重新选择。",
  llm_protocol_unsupported_by_driver:
    "所选供应商驱动不支持该协议，请切换协议或更换供应商。",
  llm_model_profile_invalid:
    "模型配置不符合后端约束，请检查协议、参数和容量限制。",
  llm_model_profile_conflict:
    "该模型配置与已有版本冲突，请检查名称或唯一配置字段。",
  model_profile_model_conflict:
    "该供应商下已存在相同模型标识的配置，请勿重复创建。",
  llm_model_profile_not_found:
    "该模型版本不存在、已停用，或不再满足默认模型条件。",
  model_profile_not_found: "该模型配置不存在或已被删除。",
  model_profile_version_conflict:
    "模型配置已被其他管理员修改，请刷新最新配置后重试。",
  model_profile_in_use_as_default:
    "该模型正在作为系统默认模型使用，请先切换默认模型后再操作。",
  model_profile_in_use_by_compression_policy:
    "该模型正在被上下文压缩策略使用，请先更换压缩模型后再操作。",
  model_profile_in_use_by_subagent:
    "该模型仍被子智能体绑定，请先解除绑定后再删除。",
  llm_model_credential_unavailable:
    "供应商 API Key 未配置，无法执行操作。",
  llm_model_credential_invalid:
    "API Key 无效或超过 16 KiB 安全限制，请检查后重试。",
  llm_compression_policy_invalid:
    "上下文压缩策略不符合后端约束，请检查比例与模型状态。",
  mcp_request_invalid:
    "MCP 配置不合法，请检查 transport、地址、命令、参数和 Secret 名称。",
  mcp_config_invalid:
    "MCP 配置未发生变化或参数不合法，请核对后重试。",
  mcp_conflict:
    "MCP Server 名称或配置版本发生冲突，请刷新后重新提交。",
  mcp_config_version_conflict:
    "MCP Server 配置已被其他管理员修改，请刷新最新配置后重试。",
  mcp_server_not_found: "目标 MCP Server 不存在或已被删除。",
  mcp_tool_not_found: "目标 MCP 工具不存在或已被移除。",
  visibility_scope_invalid: "可见范围无效，请重新选择。",
  visibility_scope_unsupported: "当前资源不支持所选可见范围，请重新选择。",
  owner_department_id_required: "部门共享资源必须指定归属部门。",
  owner_department_required: "部门共享资源必须指定归属部门。",
  owner_department_not_allowed: "全公司可见资源不允许指定归属部门。",
  visibility_grants_invalid: "可见性授权配置无效，请检查部门、角色或用户设置。",
  visibility_grants_not_allowed: "全公司可见资源不允许配置附加授权。",
  visibility_grants_required: "指定范围资源至少需要配置 1 条有效授权记录。",
  visibility_grant_user_not_found: "授权的目标用户不存在或已停用。",
  mcp_discovery_failed:
    "服务端连接 MCP Server 或发现工具失败，配置未保存。",
  mcp_discovery_output_schema_invalid:
    "远端 MCP 工具缺少合法的 outputSchema（须为 type: object 的 JSON Schema），配置未保存。",
  mcp_discovery_protocol_failed:
    "远端 MCP Server 协议握手或响应格式异常，配置未保存。",
  mcp_discovery_tool_invalid:
    "远端 MCP Server 返回的工具定义不合法，配置未保存。",
  mcp_discovery_result_invalid:
    "远端 MCP Server 工具列表响应格式非法或超出大小限制，配置未保存。",
  mcp_discovery_tool_limit:
    "远端 MCP Server 暴露的工具数量超出平台上限，配置未保存。",
  mcp_discovery_page_limit:
    "远端 MCP Server 工具分页次数超出平台上限，配置未保存。",
  mcp_discovery_transient_failed:
    "连接远端 MCP Server 发生临时网络或进程错误，请稍后重试。",
  mcp_redirect_rejected:
    "远端 MCP Server 触发了被禁止的 HTTP 重定向，配置未保存。",
  mcp_access_denied:
    "远端 MCP Server 拒绝访问（401/403），请检查凭据配置。",
  mcp_discovery_timeout:
    "服务端连接或工具发现超时，配置未保存。",
  mcp_unavailable:
    "MCP 目录存储或 Secret 服务暂时不可用，请稍后重试。",
  mcp_query_invalid: "分页参数无效。",
  mcp_tool_policy_invalid: "工具审批策略参数无效。",
  mcp_tool_metadata_invalid:
    "工具展示元信息不符合规范，请检查名称长度、摘要模板或参数标签。",
  mcp_tool_approval_template_invalid:
    "审批摘要模板语法无效或包含不支持的表达式。",
  mcp_tool_result_template_invalid:
    "结果摘要模板语法无效、包含不支持的表达式或超出 500 字上限。",
  mcp_tool_summary_template_unavailable:
    "该工具缺少描述和参数 Schema，无法自动生成审批摘要模板。",
  mcp_tool_summary_template_generation_failed:
    "智能生成审批摘要模板失败，请稍后重试或手动编写。",
  system_prompt_invalid:
    "系统提示词不能全部为空白，也不能超过 100,000 个字符。",
  system_prompt_version_conflict:
    "当前配置已被其他管理员修改。本次输入仍保留，请核对后重新加载。",
  system_prompt_not_found: "该提示词版本不存在或不属于当前类别。",
  system_prompt_unavailable:
    "系统提示词初始化配置不可用，请联系部署管理员检查数据库。",
  system_prompt_page_invalid: "提示词历史分页参数无效。",
  subagent_not_found: "目标 Subagent 不存在或已被删除。",
  subagent_slug_conflict: "该 Slug 已被其他启用或停用中的 Subagent 占用，请更换。",
  subagent_slug_reserved: "该 Slug 属于系统保留字，请更换其他标识。",
  subagent_version_conflict:
    "当前 Subagent 配置已被其他管理员修改（版本冲突），请刷新最新配置后重试。",
  subagent_tool_forbidden:
    "工具白名单包含系统禁止的子智能体嵌套调度工具，无法保存。",
  subagent_model_unavailable:
    "所选模型配置不存在或未启用，请选择其他模型或跟随系统默认。",
  subagent_validation_error:
    "Subagent 配置参数不符合要求，请检查 Slug、长度及预算超时范围。",
  subagent_invalid: "Subagent 请求参数无效，请检查后重试。",
  eval_trial_not_found: "目标评测 Trial 不存在或已被清理。",
  eval_trial_not_terminal: "该 Trial 尚未执行完成，暂不可提交人工复核。",
  eval_human_review_invalid: "人工复核参数无效，请检查通过状态、分值（0~1）与评语长度。",
  eval_trial_filter_invalid: "Trial 筛选条件无效。",
  eval_execution_overrides_invalid:
    "评测执行覆写参数无效，请检查模型参数、能力列表与检索阈值范围。",
  eval_tool_execution_blocked:
    "评测工具执行策略禁止真实调用未 Mock 的外部 MCP 工具。",
  session_not_found: "目标线上会话不存在或已被删除。",
  eval_session_origin_invalid: "不能从评测隔离会话导入，请选择真实线上会话。",
  eval_session_empty: "该会话不包含可用的用户输入消息，无法生成用例。",
  eval_session_import_invalid: "会话导入参数无效，请检查会话 ID。",
  eval_case_key_exists: "该 Case Key 在当前评测集中已存在，请更换后重试。",
  eval_dataset_invalid:
    "评测集名称需为 1-200 个字符，Slug 需为 2-127 位小写字母、数字、下划线或连字符，并以字母或数字开头。",
  eval_dataset_slug_invalid:
    "Slug 需为 2-127 位小写字母、数字、下划线或连字符，并以字母或数字开头。",
  eval_dataset_slug_exists: "该 Slug 已被其他评测集使用，请更换后重试。",
  eval_dataset_not_found: "目标评测集不存在或已被删除。",
  eval_dataset_id_invalid: "评测集标识无效。",
  eval_report_days_invalid: "报表统计天数必须在 1 到 365 之间。",
  eval_report_format_invalid: "不支持的导出报告格式。",
  resource_not_found: "目标资源不存在或已被删除。",
  http_error: "服务器拒绝了本次管理请求，请稍后重试。",
};

export const adminErrorMessage = createApiErrorMessage(
  ADMIN_ERROR_COPY,
  "管理操作未完成，请稍后重试。",
  { 403: ADMIN_ERROR_COPY.admin_required },
);

export function isAdminForbidden(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 403 &&
    error.detail === "admin_required"
  );
}

export function isMcpConflict(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    (error.detail === "mcp_conflict" ||
      error.detail === "mcp_config_version_conflict")
  );
}

export function isModelProfileVersionConflict(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.detail === "model_profile_version_conflict"
  );
}

export function isProviderVersionConflict(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.detail === "llm_provider_version_conflict"
  );
}

export function isCatalogUnsupportedError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.detail === "llm_provider_catalog_unsupported"
  );
}

export function providerSyncErrorMessage(
  errorCode: string | null | undefined,
): string {
  if (!errorCode) {
    return "未知错误";
  }
  return ADMIN_ERROR_COPY[errorCode] ?? errorCode;
}

export function isSubagentVersionConflict(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.detail === "subagent_version_conflict"
  );
}

export function isSubagentSlugConflict(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.detail === "subagent_slug_conflict"
  );
}
