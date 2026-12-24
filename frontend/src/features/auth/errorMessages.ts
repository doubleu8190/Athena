import { createApiErrorMessage } from "../../shared/api/errorMessage";

const AUTH_ERROR_COPY: Record<string, string> = {
  invalid_credentials: "邮箱或密码不正确。",
  email_exists: "该邮箱已注册，请直接登录。",
  password_invalid: "密码需为 12–128 个字符。",
  current_password_invalid: "当前密码不正确。",
  password_change_not_supported:
    "当前账号类型不支持在此修改本地密码。",
  invalid_email: "请输入有效的邮箱地址。",
  display_name_invalid: "显示名最多 80 个字符，且不能包含换行等控制字符。",
  rate_limited: "尝试次数过多，请稍后再试。",
  rate_limit_unavailable: "安全限流服务暂不可用，请稍后再试。",
  origin_not_allowed: "当前页面来源不允许提交请求，请确认前后端同源访问。",
  user_disabled: "该账号已被停用或已离职，无法登录。",
  mock_user_not_found: "所选体验账号不存在或已不可用。",
  auth_mock_not_enabled: "当前环境未启用本地快捷登录模式。",
  network_error: "无法连接服务器，请确认后端已启动后重试。",
};

export const authErrorMessage = createApiErrorMessage(
  {
    ...AUTH_ERROR_COPY,
    // 认证接口对未区分具体业务码的 5xx/非 JSON 响应维持既有通用提示文案。
    http_error: "请求未完成，请稍后再试。",
  },
  "请求未完成，请稍后再试。",
);
