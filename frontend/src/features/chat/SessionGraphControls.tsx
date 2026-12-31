import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Check, ChevronDown, GitBranch, GitBranchPlus } from "lucide-react";
import { useCallback, useEffect, useMemo, useState, type FormEvent } from "react";

import {
  Badge,
  Button,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  InlineAlert,
  Input,
} from "../../shared/ui";
import { getRun, submitRunInterruptDecision } from "./api";
import { EditableSchemaForm } from "./EditableSchemaForm";
import { BranchSwitcher } from "./BranchSwitcher";
import { PlanReviewCard, type PlanStepItem } from "./PlanReviewCard";
import { chatKeys } from "./queryKeys";
import type {
  ThreadBranchSummary,
  ThreadSiblingBranchRef,
} from "./threadsApi";

const FORK_REASON_LABELS: Record<string, string> = {
  ADMIN_DEBUG: "调试分叉",
  EVAL_REPLAY: "评测回放",
  MODEL_SWITCH: "模型切换",
  ROOT: "主分支",
  USER_EDIT: "编辑分叉",
  USER_RETRY: "重试分叉",
};

function forkReasonLabel(reason: string | null | undefined): string {
  if (!reason) {
    return "分支";
  }
  return FORK_REASON_LABELS[reason.toUpperCase()] ?? reason;
}

export interface SessionBranchBarProps {
  activeBranchId: string | null;
  branches: ThreadBranchSummary[];
  disabled?: boolean;
  onOpenCreateBranch: () => void;
  onSelectBranch: (branchId: string) => void;
  threadId: string | null;
}

export function SessionBranchBar({
  activeBranchId,
  branches,
  disabled = false,
  onOpenCreateBranch,
  onSelectBranch,
  threadId,
}: SessionBranchBarProps) {
  const siblings = useMemo<ThreadSiblingBranchRef[]>(
    () =>
      branches.map((branch) => ({
        branch_id: branch.id,
        branch_name: branch.name,
        fork_reason: branch.fork_reason,
        head_checkpoint_id: branch.head_checkpoint_id,
        is_active: activeBranchId ? branch.id === activeBranchId : branch.is_active,
      })),
    [activeBranchId, branches],
  );

  const activeBranch = useMemo(
    () =>
      branches.find((branch) => branch.id === activeBranchId) ??
      branches.find((branch) => branch.is_active) ??
      branches[0] ??
      null,
    [activeBranchId, branches],
  );

  if (!threadId || branches.length === 0) {
    return null;
  }

  const canForkCurrent = Boolean(activeBranch?.head_checkpoint_id);

  return (
    <div
      aria-label="会话分支控制栏"
      className="mx-auto flex w-full max-w-[780px] flex-wrap items-center justify-between gap-2 px-4 pt-2 sm:px-6"
    >
      <div className="flex min-w-0 items-center gap-2">
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button
              aria-label="选择会话分支"
              className="max-w-[260px] gap-1.5"
              data-compact-control="true"
              disabled={disabled}
              size="sm"
              type="button"
              variant="outline"
            >
              <GitBranch aria-hidden="true" className="h-3.5 w-3.5 shrink-0" />
              <span className="truncate">{activeBranch?.name ?? "main"}</span>
              {branches.length > 1 ? (
                <Badge className="ml-0.5 shrink-0" variant="neutral">
                  {branches.length}
                </Badge>
              ) : null}
              <ChevronDown
                aria-hidden="true"
                className="h-3.5 w-3.5 shrink-0 opacity-70"
              />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="start" className="w-72">
            <DropdownMenuLabel>会话分支（{branches.length}）</DropdownMenuLabel>
            <DropdownMenuSeparator />
            {branches.map((branch) => {
              const isCurrent = activeBranchId
                ? branch.id === activeBranchId
                : branch.is_active;
              return (
                <DropdownMenuItem
                  className="flex items-center justify-between gap-2"
                  disabled={disabled}
                  key={branch.id}
                  onSelect={() => {
                    onSelectBranch(branch.id);
                  }}
                >
                  <div className="flex min-w-0 flex-col">
                    <span className="truncate text-xs font-medium text-text-primary">
                      {branch.name}
                    </span>
                    <span className="text-[11px] text-text-tertiary">
                      {forkReasonLabel(branch.fork_reason)}
                    </span>
                  </div>
                  {isCurrent ? (
                    <Check
                      aria-label="当前分支"
                      className="h-3.5 w-3.5 shrink-0 text-brand"
                    />
                  ) : null}
                </DropdownMenuItem>
              );
            })}
          </DropdownMenuContent>
        </DropdownMenu>

        {siblings.length > 1 ? (
          <BranchSwitcher
            disabled={disabled}
            onSelectBranch={onSelectBranch}
            siblings={siblings}
          />
        ) : null}
      </div>

      <Button
        aria-label="新建分支"
        data-compact-control="true"
        disabled={disabled || !canForkCurrent}
        onClick={onOpenCreateBranch}
        size="sm"
        type="button"
        variant="ghost"
      >
        <GitBranchPlus aria-hidden="true" className="h-3.5 w-3.5" />
        <span>新建分支</span>
      </Button>
    </div>
  );
}

export interface CreateBranchDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onConfirm: (branchName: string) => Promise<boolean>;
  submitting: boolean;
  targetSequence: number | null;
}

export function CreateBranchDialog({
  onConfirm,
  onOpenChange,
  open,
  submitting,
  targetSequence,
}: CreateBranchDialogProps) {
  const [branchName, setBranchName] = useState("");

  useEffect(() => {
    if (open) {
      setBranchName("");
    }
  }, [open]);

  const handleSubmit = useCallback(
    async (event: FormEvent<HTMLFormElement>) => {
      event.preventDefault();
      if (submitting) {
        return;
      }
      const ok = await onConfirm(branchName);
      if (ok) {
        onOpenChange(false);
      }
    },
    [branchName, onConfirm, onOpenChange, submitting],
  );

  const descriptionText =
    targetSequence !== null
      ? `将保留至第 ${targetSequence} 条消息的历史记录并创建新分支。原分支内容保持不变。`
      : "将从当前分支的最新检查点创建新分支并切换过去。原分支内容保持不变。";

  return (
    <Dialog
      onOpenChange={(nextOpen) => {
        if (!submitting) {
          onOpenChange(nextOpen);
        }
      }}
      open={open}
    >
      <DialogContent size="sm">
        <form
          onSubmit={(event) => {
            void handleSubmit(event);
          }}
        >
          <DialogHeader>
            <DialogTitle>创建新分支</DialogTitle>
            <DialogDescription>{descriptionText}</DialogDescription>
          </DialogHeader>
          <DialogBody>
            <label
              className="mb-1.5 block text-xs font-medium text-text-secondary"
              htmlFor="create-branch-name-input"
            >
              分支名称（可选）
            </label>
            <Input
              autoFocus
              disabled={submitting}
              id="create-branch-name-input"
              maxLength={120}
              onChange={(event) => setBranchName(event.target.value)}
              placeholder="留空则自动生成分支名称"
              value={branchName}
            />
          </DialogBody>
          <DialogFooter>
            <DialogClose asChild>
              <Button disabled={submitting} type="button" variant="outline">
                取消
              </Button>
            </DialogClose>
            <Button disabled={submitting} type="submit">
              {submitting ? "创建中..." : "创建并切换"}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

interface SessionInterruptOverlayDockProps {
  onActionableTicketIdsChange?: (ticketIds: readonly string[]) => void;
  onDecisionSubmitted?: (runId: string) => Promise<void> | void;
  runId: string | null;
  sessionId: string;
  waiting: boolean;
}

function hasEditableProperties(schema: Record<string, unknown> | undefined): boolean {
  if (!schema || typeof schema !== "object") {
    return false;
  }
  const props = schema.properties;
  return Boolean(
    props && typeof props === "object" && !Array.isArray(props) && Object.keys(props).length > 0,
  );
}

function parsePlanString(rawText: string): PlanStepItem[] {
  const trimmed = rawText.trim();
  if (!trimmed) {
    return [];
  }
  const lines = trimmed
    .split(/\r?\n/)
    .map((line) => line.replace(/^\s*(?:\d+[.、)]\s*|[-*•]\s+)/, "").trim())
    .filter((line) => line.length > 0);
  if (lines.length === 0) {
    return [{ id: "step_1", title: trimmed, enabled: true }];
  }
  return lines.map((line, idx) => ({
    id: `step_${idx + 1}`,
    title: line,
    enabled: true,
  }));
}

export function parsePlanSteps(payload: Record<string, unknown>): PlanStepItem[] {
  const snapshot =
    payload.state_snapshot &&
    typeof payload.state_snapshot === "object" &&
    !Array.isArray(payload.state_snapshot)
      ? (payload.state_snapshot as Record<string, unknown>)
      : null;
  const raw = payload.plan !== undefined ? payload.plan : snapshot?.plan;
  if (typeof raw === "string") {
    return parsePlanString(raw);
  }
  if (!Array.isArray(raw)) {
    return [];
  }
  return raw.map((item, idx) => {
    if (typeof item === "string") {
      return { id: `step_${idx + 1}`, title: item, enabled: true };
    }
    if (item && typeof item === "object") {
      const rec = item as Record<string, unknown>;
      return {
        description: typeof rec.description === "string" ? rec.description : "",
        enabled: rec.enabled !== false,
        id: typeof rec.id === "string" && rec.id ? rec.id : `step_${idx + 1}`,
        title: typeof rec.title === "string" ? rec.title : String(rec.name ?? ""),
      };
    }
    return { id: `step_${idx + 1}`, title: String(item ?? ""), enabled: true };
  });
}

export function formatPlanPayloadForSchema(
  steps: PlanStepItem[],
  editableSchema?: Record<string, unknown>,
): PlanStepItem[] | string {
  const props =
    editableSchema?.properties &&
    typeof editableSchema.properties === "object" &&
    !Array.isArray(editableSchema.properties)
      ? (editableSchema.properties as Record<string, unknown>)
      : null;
  const planProp =
    props?.plan && typeof props.plan === "object" && !Array.isArray(props.plan)
      ? (props.plan as Record<string, unknown>)
      : null;
  if (planProp?.type === "string") {
    return steps
      .map((step) => step.title.trim())
      .filter((title) => title.length > 0)
      .map((title, idx) => `${idx + 1}. ${title}`)
      .join("\n");
  }
  return steps;
}

function extractOriginalArguments(payload: Record<string, unknown>): Record<string, unknown> {
  const eff = payload.effective_arguments;
  if (eff && typeof eff === "object" && !Array.isArray(eff)) {
    return eff as Record<string, unknown>;
  }
  const prop = payload.proposed_arguments;
  if (prop && typeof prop === "object" && !Array.isArray(prop)) {
    return prop as Record<string, unknown>;
  }
  return {};
}

interface PendingInterruptTicket {
  id: string;
  interrupt_type: string;
  payload: Record<string, unknown>;
  editable_schema: Record<string, unknown>;
}

export function SessionInterruptOverlayDock({
  onActionableTicketIdsChange,
  onDecisionSubmitted,
  runId,
  sessionId,
  waiting,
}: SessionInterruptOverlayDockProps) {
  const queryClient = useQueryClient();
  const [submittingId, setSubmittingId] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [editedDrafts, setEditedDrafts] = useState<Record<string, Record<string, unknown>>>({});

  const pendingTicketsQuery = useQuery<PendingInterruptTicket[]>({
    enabled: Boolean(waiting && runId),
    queryFn: async () => {
      const run = await getRun(sessionId, runId as string);
      return (run.pending_interactions ?? []).map((item) => {
        const rec = item as unknown as Record<string, unknown>;
        const approvalPayload = (item.approval_payload ?? {}) as unknown as Record<string, unknown>;
        const payload =
          rec.payload && typeof rec.payload === "object" && !Array.isArray(rec.payload)
            ? (rec.payload as Record<string, unknown>)
            : {};
        const editableSchema =
          rec.editable_schema &&
          typeof rec.editable_schema === "object" &&
          !Array.isArray(rec.editable_schema)
            ? (rec.editable_schema as Record<string, unknown>)
            : approvalPayload.editable_schema &&
                typeof approvalPayload.editable_schema === "object" &&
                !Array.isArray(approvalPayload.editable_schema)
              ? (approvalPayload.editable_schema as Record<string, unknown>)
              : {};
        return {
          editable_schema: editableSchema,
          id: item.id,
          interrupt_type: String(rec.interrupt_type ?? item.type ?? ""),
          payload,
        };
      });
    },
    queryKey: ["session-run-interrupt-tickets", sessionId, runId],
    retry: false,
    staleTime: 3_000,
  });

  const actionableTickets = useMemo(() => {
    const all = pendingTicketsQuery.data ?? [];
    return all.filter((ticket) => {
      const kind = String(ticket.interrupt_type ?? "").toUpperCase();
      return (
        kind === "PLAN_REVIEW" ||
        (kind === "TOOL_APPROVAL" && hasEditableProperties(ticket.editable_schema))
      );
    });
  }, [pendingTicketsQuery.data]);

  useEffect(() => {
    if (!onActionableTicketIdsChange) {
      return;
    }
    onActionableTicketIdsChange(
      waiting ? actionableTickets.map((ticket) => ticket.id) : [],
    );
  }, [actionableTickets, onActionableTicketIdsChange, waiting]);

  useEffect(() => {
    if (actionableTickets.length === 0) {
      return;
    }
    setEditedDrafts((prev) => {
      let changed = false;
      const next = { ...prev };
      for (const ticket of actionableTickets) {
        if (!next[ticket.id]) {
          next[ticket.id] = extractOriginalArguments(ticket.payload);
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [actionableTickets]);

  const invalidateAfterDecision = useCallback(async () => {
    const tasks: Array<Promise<unknown>> = [
      queryClient.invalidateQueries({
        queryKey: ["session-run-interrupt-tickets", sessionId, runId],
      }),
      queryClient.invalidateQueries({
        queryKey: chatKeys.latestRun(sessionId),
      }),
      queryClient.invalidateQueries({
        queryKey: chatKeys.messages(sessionId),
      }),
    ];
    if (runId) {
      tasks.push(
        queryClient.invalidateQueries({
          queryKey: chatKeys.run(sessionId, runId),
        }),
        queryClient.invalidateQueries({
          queryKey: chatKeys.toolCalls(sessionId, runId),
        }),
      );
    }
    await Promise.all(tasks);
    if (runId && onDecisionSubmitted) {
      await onDecisionSubmitted(runId);
    }
  }, [onDecisionSubmitted, queryClient, runId, sessionId]);

  const handlePlanConfirm = useCallback(
    async (ticket: PendingInterruptTicket, steps: PlanStepItem[]) => {
      setSubmittingId(ticket.id);
      setErrorMsg(null);
      try {
        await submitRunInterruptDecision(sessionId, runId as string, ticket.id, {
          action: "EDIT_APPROVE",
          edited_payload: {
            plan: formatPlanPayloadForSchema(steps, ticket.editable_schema),
          },
        });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "提交计划审阅失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [invalidateAfterDecision, runId, sessionId],
  );

  const handleRejectTicket = useCallback(
    async (ticket: PendingInterruptTicket) => {
      setSubmittingId(ticket.id);
      setErrorMsg(null);
      try {
        await submitRunInterruptDecision(sessionId, runId as string, ticket.id, {
          action: "REJECT",
        });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "驳回审批失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [invalidateAfterDecision, runId, sessionId],
  );

  const handleEditApprove = useCallback(
    async (ticket: PendingInterruptTicket) => {
      setSubmittingId(ticket.id);
      setErrorMsg(null);
      try {
        const schemaProps =
          ticket.editable_schema &&
          typeof ticket.editable_schema.properties === "object" &&
          ticket.editable_schema.properties !== null
            ? Object.keys(ticket.editable_schema.properties as Record<string, unknown>)
            : [];
        const draft = editedDrafts[ticket.id] ?? {};
        const editedPayload: Record<string, unknown> = {};
        for (const key of schemaProps) {
          if (key in draft) {
            editedPayload[key] = draft[key];
          }
        }
        const rawScriptSha = ticket.payload?.script_sha256;
        const expectedScriptSha =
          typeof rawScriptSha === "string" && rawScriptSha.trim().length > 0
            ? rawScriptSha.trim()
            : undefined;
        await submitRunInterruptDecision(sessionId, runId as string, ticket.id, {
          action: Object.keys(editedPayload).length > 0 ? "EDIT_APPROVE" : "APPROVE",
          edited_payload:
            Object.keys(editedPayload).length > 0 ? editedPayload : undefined,
          expected_script_sha256: expectedScriptSha,
        });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "提交改参审批失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [editedDrafts, invalidateAfterDecision, runId, sessionId],
  );

  if (!waiting) {
    return null;
  }

  if (pendingTicketsQuery.isError) {
    const loadError =
      pendingTicketsQuery.error instanceof Error
        ? pendingTicketsQuery.error.message
        : "加载待审批信息失败";
    return (
      <div className="mb-2 space-y-2">
        <InlineAlert
          action={
            <Button
              onClick={() => void pendingTicketsQuery.refetch()}
              size="sm"
              type="button"
              variant="outline"
            >
              重试
            </Button>
          }
          description={loadError}
          variant="danger"
        />
      </div>
    );
  }

  if (actionableTickets.length === 0) {
    return null;
  }

  return (
    <div className="mb-2 space-y-2">
      {errorMsg ? <InlineAlert description={errorMsg} variant="danger" /> : null}
      {actionableTickets.map((ticket) => {
        const busy = submittingId === ticket.id;
        if (String(ticket.interrupt_type ?? "").toUpperCase() === "PLAN_REVIEW") {
          const title =
            typeof ticket.payload.title === "string" && ticket.payload.title
              ? ticket.payload.title
              : "执行计划审阅";
          return (
            <PlanReviewCard
              disabled={busy}
              initialSteps={parsePlanSteps(ticket.payload)}
              key={ticket.id}
              onConfirm={(steps) => {
                void handlePlanConfirm(ticket, steps);
              }}
              onReject={() => {
                void handleRejectTicket(ticket);
              }}
              title={title}
            />
          );
        }
        const originalArgs = extractOriginalArguments(ticket.payload);
        const draft = editedDrafts[ticket.id] ?? originalArgs;
        return (
          <div
            className="space-y-3 rounded-xl border border-border-subtle bg-canvas p-4"
            key={ticket.id}
          >
            <div className="flex items-center justify-between gap-2">
              <h3 className="text-sm font-semibold text-text-primary">
                可改参工具审批：{String(ticket.payload.function_name ?? ticket.payload.tool_id ?? ticket.id)}
              </h3>
            </div>
            <EditableSchemaForm
              disabled={busy}
              editableSchema={ticket.editable_schema}
              onChange={(next) => {
                setEditedDrafts((prev) => ({ ...prev, [ticket.id]: next }));
              }}
              originalArguments={originalArgs}
              value={draft}
            />
            <div className="flex items-center justify-end gap-2">
              <Button
                disabled={busy}
                onClick={() => {
                  void handleRejectTicket(ticket);
                }}
                size="sm"
                variant="outline"
              >
                拒绝
              </Button>
              <Button
                disabled={busy}
                onClick={() => {
                  void handleEditApprove(ticket);
                }}
                size="sm"
              >
                修改并批准
              </Button>
            </div>
          </div>
        );
      })}
    </div>
  );
}
