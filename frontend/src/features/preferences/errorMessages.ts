import { ApiError } from "../../shared/api/client";
import { createApiErrorMessage } from "../../shared/api/errorMessage";

const PREFERENCE_ERROR_COPY: Record<string, string> = {
  custom_instructions_invalid:
    "长期工作指令最多 4,000 个字符，且不能包含不支持的控制字符。",
  user_memory_content_invalid:
    "备忘内容需为 1–500 个字符，且不能包含不支持的控制字符。",
  user_memory_limit_reached:
    "记忆数量已达上限（500 条），请先清理旧记忆后再添加。",
  memory_pinned_limit_reached:
    "当前作用域常驻记忆已达上限（20 条），请先取消部分常驻或以普通记忆保存。",
  project_not_found: "关联项目不存在或已被删除。",
  user_memory_not_found: "该条备忘不存在或已被删除。",
};

export const preferenceErrorMessage = createApiErrorMessage(
  PREFERENCE_ERROR_COPY,
  "操作未完成，请稍后重试。",
);

export function isMemoryLimitReachedError(error: unknown): boolean {
  return (
    error instanceof ApiError &&
    error.status === 409 &&
    error.detail === "user_memory_limit_reached"
  );
}
