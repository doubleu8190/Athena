import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useCallback, useEffect, useMemo, useState } from "react";

import { Button, InlineAlert, toast } from "../../shared/ui";
import {
  getApprovalTicket,
  listApprovalInbox,
  submitApprovalDecision,
} from "../approvals/api";
import { EditableSchemaForm } from "../approvals/EditableSchemaForm";
import type { ApprovalTicketDetail } from "../approvals/model";
import { BranchSwitcher } from "./BranchSwitcher";
import { PlanReviewCard, type PlanStepItem } from "./PlanReviewCard";
import { chatKeys } from "./queryKeys";
import {
  activateThreadBranch,
  listSessionThreadBranches,
  type ThreadSiblingBranchRef,
} from "./threadsApi";

interface SessionBranchBarProps {
  sessionId: string;
  disabled?: boolean;
}

export function SessionBranchBar({
  disabled = false,
  sessionId,
}: SessionBranchBarProps) {
  const queryClient = useQueryClient();
  const [switching, setSwitching] = useState(false);

  const branchQuery = useQuery({
    enabled: Boolean(sessionId),
    queryFn: async () => {
      try {
        return await listSessionThreadBranches(sessionId);
      } catch {
        return { active_branch_id: null, branches: [], thread_id: "" };
      }
    },
    queryKey: ["thread-branches", sessionId],
    retry: false,
    staleTime: 10_000,
  });

  const siblings = useMemo<ThreadSiblingBranchRef[]>(() => {
    const branches = branchQuery.data?.branches ?? [];
    return branches.map((b) => ({
      branch_id: b.id,
      branch_name: b.name,
      fork_reason: b.fork_reason,
      head_checkpoint_id: b.head_checkpoint_id,
      is_active: b.is_active,
    }));
  }, [branchQuery.data?.branches]);

  const threadId = branchQuery.data?.thread_id ?? null;

  const handleSelectBranch = useCallback(
    async (branchId: string) => {
      if (!threadId || switching) {
        return;
      }
      setSwitching(true);
      try {
        await activateThreadBranch(threadId, branchId);
        await Promise.all([
          queryClient.invalidateQueries({
            queryKey: ["thread-branches", sessionId],
          }),
          queryClient.invalidateQueries({
            queryKey: chatKeys.messages(sessionId),
          }),
          queryClient.invalidateQueries({
            queryKey: chatKeys.latestRun(sessionId),
          }),
        ]);
      } catch (err) {
        toast.error(err instanceof Error ? err.message : "切换分支失败");
      } finally {
        setSwitching(false);
      }
    },
    [queryClient, sessionId, switching, threadId],
  );

  if (!threadId || siblings.length <= 1) {
    return null;
  }

  return (
    <div className="mx-auto flex w-full max-w-[780px] items-center justify-end px-4 pt-2 sm:px-6">
      <BranchSwitcher
        disabled={disabled || switching}
        onSelectBranch={(id) => {
          void handleSelectBranch(id);
        }}
        siblings={siblings}
      />
    </div>
  );
}

interface SessionInterruptOverlayDockProps {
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

function parsePlanSteps(payload: Record<string, unknown>): PlanStepItem[] {
  const raw = payload.plan;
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

export function SessionInterruptOverlayDock({
  runId,
  sessionId,
  waiting,
}: SessionInterruptOverlayDockProps) {
  const queryClient = useQueryClient();
  const [submittingId, setSubmittingId] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [editedDrafts, setEditedDrafts] = useState<Record<string, Record<string, unknown>>>({});

  const pendingTicketsQuery = useQuery({
    enabled: Boolean(waiting && runId),
    queryFn: async () => {
      try {
        const inbox = await listApprovalInbox({
          limit: 50,
          status: "PENDING",
          tab: "pending",
        });
        const matched = inbox.items.filter(
          (item) => item.run_id === runId && item.is_self_actionable,
        );
        const details = await Promise.all(
          matched.map((item) => getApprovalTicket(item.id)),
        );
        return details;
      } catch {
        return [];
      }
    },
    queryKey: ["session-run-approval-tickets", sessionId, runId],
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
    await Promise.all([
      queryClient.invalidateQueries({
        queryKey: ["session-run-approval-tickets", sessionId, runId],
      }),
      queryClient.invalidateQueries({
        queryKey: chatKeys.latestRun(sessionId),
      }),
      queryClient.invalidateQueries({
        queryKey: chatKeys.messages(sessionId),
      }),
    ]);
  }, [queryClient, runId, sessionId]);

  const handlePlanConfirm = useCallback(
    async (ticket: ApprovalTicketDetail, steps: PlanStepItem[]) => {
      setSubmittingId(ticket.id);
      setErrorMsg(null);
      try {
        await submitApprovalDecision(ticket.id, {
          action: "EDIT_APPROVE",
          edited_payload: { plan: steps },
        });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "提交计划审阅失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [invalidateAfterDecision],
  );

  const handleRejectTicket = useCallback(
    async (ticket: ApprovalTicketDetail) => {
      setSubmittingId(ticket.id);
      setErrorMsg(null);
      try {
        await submitApprovalDecision(ticket.id, { action: "REJECT" });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "驳回审批失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [invalidateAfterDecision],
  );

  const handleEditApprove = useCallback(
    async (ticket: ApprovalTicketDetail) => {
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
        await submitApprovalDecision(ticket.id, {
          action: Object.keys(editedPayload).length > 0 ? "EDIT_APPROVE" : "APPROVE",
          edited_payload:
            Object.keys(editedPayload).length > 0 ? editedPayload : undefined,
        });
        await invalidateAfterDecision();
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "提交改参审批失败");
      } finally {
        setSubmittingId(null);
      }
    },
    [editedDrafts, invalidateAfterDecision],
  );

  if (!waiting || actionableTickets.length === 0) {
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
