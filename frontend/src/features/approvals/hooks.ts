import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";

import {
  getApprovalTicket,
  listApprovalInbox,
  submitApprovalDecision,
} from "./api";
import type { ApprovalDecisionRequest, ApprovalInboxTab } from "./model";

export const approvalQueryKeys = {
  all: ["approvals"] as const,
  detail: (ticketId: string) => ["approvals", "detail", ticketId] as const,
  inbox: (tab: ApprovalInboxTab, interruptType?: string) =>
    ["approvals", "inbox", tab, interruptType ?? "all"] as const,
};

export function useApprovalInbox(
  tab: ApprovalInboxTab,
  interruptType?: string,
  enabled = true,
) {
  return useQuery({
    enabled,
    queryFn: () => listApprovalInbox({ interruptType, tab }),
    queryKey: approvalQueryKeys.inbox(tab, interruptType),
    refetchInterval: 30_000,
    retry: false,
  });
}

export function useApprovalTicketDetail(ticketId: string | null) {
  return useQuery({
    enabled: Boolean(ticketId),
    queryFn: () => getApprovalTicket(ticketId!),
    queryKey: approvalQueryKeys.detail(ticketId ?? ""),
  });
}

export function useSubmitApprovalDecision(ticketId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (
      body: Omit<ApprovalDecisionRequest, "request_id"> & {
        request_id?: string;
      },
    ) => submitApprovalDecision(ticketId, body),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: approvalQueryKeys.all });
    },
  });
}
