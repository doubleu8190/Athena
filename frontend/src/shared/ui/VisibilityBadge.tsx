import { Building2, ShieldAlert, User, Users } from "lucide-react";
import * as React from "react";

import { cn } from "./utils";

export type VisibilityScope =
  | "company"
  | "department"
  | "personal"
  | "restricted";

export interface VisibilityBadgeProps
  extends React.HTMLAttributes<HTMLSpanElement> {
  /** 可见性范围：全公司 / 部门共享 / 指定范围 / 个人。 */
  scope: VisibilityScope;
  /** 当 scope 为 department 时可选展示具体部门名称；为空时回退展示“部门共享”。 */
  departmentName?: string | null;
}

const scopeStyles: Record<VisibilityScope, string> = {
  company:
    "border-scope-company-border bg-scope-company-bg text-scope-company-fg",
  department:
    "border-scope-department-border bg-scope-department-bg text-scope-department-fg",
  personal:
    "border-scope-personal-border bg-scope-personal-bg text-scope-personal-fg",
  restricted:
    "border-warning-border bg-warning-bg text-warning",
};

/**
 * 统一全站可见性标签（知识库、技能目录、项目管理、Subagent、MCP 共用）。
 */
export function VisibilityBadge({
  className,
  departmentName,
  scope,
  ...props
}: VisibilityBadgeProps) {
  const trimmedDepartment = departmentName?.trim();
  const label =
    scope === "company"
      ? "全公司"
      : scope === "department"
        ? trimmedDepartment || "部门共享"
        : scope === "restricted"
          ? "指定范围"
          : "个人";

  const IconComponent =
    scope === "company"
      ? Building2
      : scope === "department"
        ? Users
        : scope === "restricted"
          ? ShieldAlert
          : User;

  return (
    <span
      className={cn(
        "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-xs font-medium leading-4 whitespace-nowrap",
        scopeStyles[scope],
        className,
      )}
      data-scope={scope}
      {...props}
    >
      <IconComponent aria-hidden="true" className="h-3.5 w-3.5 shrink-0" />
      <span>{label}</span>
    </span>
  );
}
