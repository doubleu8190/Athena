import { useQuery } from "@tanstack/react-query";
import { KeyRound, Loader2, LogIn } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import {
  Link,
  Navigate,
  useLocation,
  useNavigate,
  useSearchParams,
} from "react-router-dom";

import { ApiError } from "../../shared/api/client";
import {
  Badge,
  Brand,
  Button,
  EmptyState,
  InlineAlert,
  Skeleton,
  cn,
  type BadgeProps,
} from "../../shared/ui";
import { getAuthProviders, listTestAccounts } from "./api";
import { useAuth } from "./AuthProvider";
import { authErrorMessage } from "./errorMessages";
import {
  authKeys,
  getPrimaryDepartment,
  getUserDisplayName,
  getUserRoleLabel,
  type MockUser,
  type UserRole,
} from "./model";
import { getSafeReturnTo } from "./returnTo";
import { useTestLoginMutation } from "./useAuthMutations";

const ROLE_ORDER: UserRole[] = ["super_admin", "dept_admin", "member"];

function getRoleBadgeVariant(role: UserRole): BadgeProps["variant"] {
  if (role === "super_admin") {
    return "brand";
  }
  if (role === "dept_admin") {
    return "info";
  }
  return "neutral";
}

function groupAccountsByRole(accounts: MockUser[]) {
  return ROLE_ORDER.map((role) => ({
    role,
    label: getUserRoleLabel(role),
    accounts: accounts
      .filter((account) => account.role === role)
      .sort(
        (left, right) =>
          (left.employee_no ?? "").localeCompare(right.employee_no ?? "") ||
          left.id.localeCompare(right.id),
      ),
  })).filter((group) => group.accounts.length > 0);
}

function AccountInitial({ name }: { name: string }) {
  return (
    <span
      aria-hidden="true"
      className="inline-flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-brand-border bg-brand-subtle text-sm font-semibold text-brand"
    >
      {Array.from(name)[0] ?? "A"}
    </span>
  );
}

export function TestAccountSelectPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const { sessionExpired } = useAuth();
  const testLoginMutation = useTestLoginMutation();
  const [pendingUserId, setPendingUserId] = useState<string | null>(null);
  const [loginError, setLoginError] = useState<string | null>(null);
  const [focusErrorTick, setFocusErrorTick] = useState(0);
  const errorRef = useRef<HTMLDivElement>(null);
  const actionLockRef = useRef(false);
  const returnTo = getSafeReturnTo(location.state, location.search);
  const isExpiredNotice =
    searchParams.get("reason") === "expired" || sessionExpired;

  const providersQuery = useQuery({
    queryKey: authKeys.providers,
    queryFn: getAuthProviders,
    retry: false,
    refetchOnWindowFocus: false,
  });
  const mockEnabled = providersQuery.data?.mock_enabled === true;
  const localLoginEnabled =
    providersQuery.data?.local_login_enabled === true;
  const accountsQuery = useQuery({
    queryKey: authKeys.testAccounts,
    queryFn: listTestAccounts,
    enabled: mockEnabled,
    retry: false,
    refetchOnWindowFocus: false,
  });

  useEffect(() => {
    if (focusErrorTick > 0 && loginError) {
      errorRef.current?.focus();
    }
  }, [focusErrorTick, loginError]);

  const handleSelectAccount = async (account: MockUser) => {
    if (actionLockRef.current || pendingUserId !== null) {
      return;
    }
    actionLockRef.current = true;
    setPendingUserId(account.id);
    setLoginError(null);
    try {
      await testLoginMutation.mutateAsync(account.id);
      navigate(returnTo, { replace: true });
    } catch (error) {
      const message =
        error instanceof ApiError && error.detail === "invalid_credentials"
          ? "该测试账号已被停用，无法登录。"
          : authErrorMessage(error);
      setLoginError(message);
      setFocusErrorTick((tick) => tick + 1);
    } finally {
      actionLockRef.current = false;
      setPendingUserId(null);
    }
  };

  if (providersQuery.isPending) {
    return (
      <main
        aria-busy="true"
        className="flex min-h-dvh flex-col items-center justify-center bg-subtle px-4 py-10"
      >
        <div
          aria-label="正在加载测试账号"
          className="flex w-full max-w-[420px] flex-col items-center gap-5 rounded-2xl border border-border-subtle bg-canvas p-8 shadow-sm"
          role="status"
        >
          <Brand compact />
          <Loader2
            aria-hidden="true"
            className="h-5 w-5 animate-spin text-brand motion-reduce:animate-none"
          />
          <p className="text-sm text-text-secondary">正在加载测试账号…</p>
        </div>
      </main>
    );
  }
  if (providersQuery.isError) {
    return (
      <main className="flex min-h-dvh flex-col items-center justify-center bg-subtle px-4 py-10">
        <div className="flex w-full max-w-[440px] flex-col items-center gap-5">
          <Brand compact />
          <InlineAlert
            action={
              <Button
                onClick={() => void providersQuery.refetch()}
                size="xs"
                variant="outline"
              >
                重新加载
              </Button>
            }
            description={authErrorMessage(providersQuery.error)}
            title="无法加载登录配置"
            variant="danger"
          />
        </div>
      </main>
    );
  }
  if (!mockEnabled) {
    return (
      <Navigate
        replace
        state={location.state}
        to={{ pathname: "/login", search: location.search }}
      />
    );
  }

  const accounts = accountsQuery.data?.items ?? [];
  const groups = groupAccountsByRole(accounts);
  const isAnyLoginPending =
    testLoginMutation.isPending || pendingUserId !== null;

  return (
    <main className="min-h-dvh bg-subtle px-4 py-8 sm:py-12">
      <div className="mx-auto flex w-full max-w-[960px] flex-col gap-5">
        <header className="rounded-2xl border border-border-subtle bg-canvas p-6 shadow-sm">
          <div className="flex flex-col gap-5 sm:flex-row sm:items-start sm:justify-between">
            <div className="min-w-0">
              <Brand compact />
              <p className="mt-4 text-xs font-medium tracking-wide text-brand">
                测试环境
              </p>
              <h1 className="mt-1 text-2xl font-semibold tracking-tight text-text-primary">
                选择用户登录
              </h1>
              <p className="mt-2 max-w-[580px] text-sm text-text-secondary">
                选择任意一个启用中的账号，直接进入 Athena 工作台。每个系统角色都至少有一个可选账号。
              </p>
            </div>
            {localLoginEnabled ? (
              <Button asChild className="shrink-0 self-start" variant="outline">
                <Link
                  state={{ returnTo }}
                  to="/login?local=1"
                >
                  <KeyRound aria-hidden="true" className="h-4 w-4" />
                  使用邮箱密码登录
                </Link>
              </Button>
            ) : null}
          </div>
        </header>

        {isExpiredNotice ? (
          <InlineAlert
            description="登录状态已过期或账号权限已变更，请重新选择账号登录。"
            variant="warning"
          />
        ) : null}

        {loginError ? (
          <div
            className="outline-hidden"
            ref={errorRef}
            tabIndex={-1}
          >
            <InlineAlert description={loginError} variant="danger" />
          </div>
        ) : null}

        {accountsQuery.isPending ? (
          <div
            aria-busy="true"
            aria-label="正在加载可选账号"
            className="grid gap-3 sm:grid-cols-2"
            role="status"
          >
            <Skeleton className="h-28 w-full rounded-2xl" />
            <Skeleton className="h-28 w-full rounded-2xl" />
            <Skeleton className="h-28 w-full rounded-2xl" />
            <Skeleton className="h-28 w-full rounded-2xl" />
          </div>
        ) : accountsQuery.isError ? (
          <InlineAlert
            action={
              <Button
                onClick={() => void accountsQuery.refetch()}
                size="xs"
                variant="outline"
              >
                重试
              </Button>
            }
            description={authErrorMessage(accountsQuery.error)}
            title="测试账号列表加载失败"
            variant="danger"
          />
        ) : accounts.length === 0 ? (
          <EmptyState
            description="测试环境尚未创建可登录账号。请启用测试环境预置账号或联系管理员。"
            icon="shield"
            title="暂无可选测试账号"
          />
        ) : (
          <>
            <div
              aria-live="polite"
              className="flex flex-wrap items-center gap-2 text-sm text-text-secondary"
            >
              <span>共 {accounts.length} 个启用账号</span>
              {groups.map((group) => (
                <Badge key={group.role} variant={getRoleBadgeVariant(group.role)}>
                  {group.label} {group.accounts.length}
                </Badge>
              ))}
            </div>
            {groups.map((group) => (
              <section
                aria-labelledby={`test-account-role-${group.role}`}
                className="rounded-2xl border border-border-subtle bg-canvas p-4 shadow-sm sm:p-5"
                key={group.role}
              >
                <div className="mb-3 flex items-center gap-2">
                  <h2
                    className="text-sm font-semibold text-text-primary"
                    id={`test-account-role-${group.role}`}
                  >
                    {group.label}
                  </h2>
                  <Badge variant="neutral">{group.accounts.length}</Badge>
                </div>
                <div className="grid gap-3 sm:grid-cols-2">
                  {group.accounts.map((account) => {
                    const displayName = getUserDisplayName(account);
                    const department = getPrimaryDepartment(account);
                    const isCardLoading = pendingUserId === account.id;
                    return (
                      <button
                        aria-busy={isCardLoading || undefined}
                        aria-label={`${displayName} ${group.label} ${department?.name ?? "未分配部门"} ${account.employee_no ?? ""} 登录`}
                        className={cn(
                          "group flex w-full items-start gap-3 rounded-xl border border-border-default bg-canvas p-4 text-left transition-colors",
                          "hover:border-brand-border hover:bg-subtle",
                          "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
                          "disabled:cursor-not-allowed disabled:opacity-60",
                          isCardLoading &&
                            "border-brand bg-brand-subtle/40 opacity-100",
                        )}
                        disabled={isAnyLoginPending}
                        key={account.id}
                        onClick={() => void handleSelectAccount(account)}
                        type="button"
                      >
                        <AccountInitial name={displayName} />
                        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
                          <span className="truncate text-sm font-medium text-text-primary">
                            {displayName}
                          </span>
                          <span className="truncate text-xs text-text-secondary">
                            {account.job_title || "未设置职位"}
                          </span>
                          <span className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-text-tertiary">
                            <Badge
                              className="shrink-0"
                              variant={getRoleBadgeVariant(group.role)}
                            >
                              {group.label}
                            </Badge>
                            <span>{department?.name ?? "未分配部门"}</span>
                            {account.employee_no ? (
                              <span className="font-mono text-[11px]">
                                {account.employee_no}
                              </span>
                            ) : null}
                          </span>
                          {account.email ? (
                            <span className="truncate text-[11px] text-text-tertiary">
                              {account.email}
                            </span>
                          ) : null}
                        </span>
                        {isCardLoading ? (
                          <Loader2
                            aria-hidden="true"
                            className="mt-1 h-4 w-4 shrink-0 animate-spin text-brand motion-reduce:animate-none"
                          />
                        ) : (
                          <LogIn
                            aria-hidden="true"
                            className="mt-1 h-4 w-4 shrink-0 text-text-tertiary transition-colors group-hover:text-brand"
                          />
                        )}
                      </button>
                    );
                  })}
                </div>
              </section>
            ))}
          </>
        )}

        <p className="text-center text-xs text-text-tertiary">
          测试环境专用入口，仅非生产环境且已启用测试账号登录时可用。
        </p>
      </div>
    </main>
  );
}
