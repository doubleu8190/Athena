import { newRequestId } from "../../shared/lib/requestId";
import type {
  ApprovalDecisionRequest,
  ApprovalDecisionResponse,
  ApprovalInboxResponse,
  ApprovalInboxTab,
  ApprovalTicketDetail,
} from "./model";

const API_BASE = "/api/v1/approvals";

async function readJson<T>(resp: Response): Promise<T> {
  if (!resp.ok) {
    const errText = await resp.text().catch(() => "");
    throw new Error(errText || `HTTP ${resp.status}`);
  }
  return (await resp.json()) as T;
}

export async function listApprovalInbox(params: {
  tab?: ApprovalInboxTab;
  status?: string;
  interruptType?: string;
  limit?: number;
}): Promise<ApprovalInboxResponse> {
  const qs = new URLSearchParams();
  qs.set("tab", params.tab ?? "pending");
  if (params.status) qs.set("status", params.status);
  if (params.interruptType) qs.set("interrupt_type", params.interruptType);
  qs.set("limit", String(params.limit ?? 50));
  const resp = await fetch(`${API_BASE}/inbox?${qs.toString()}`, {
    credentials: "include",
  });
  return readJson<ApprovalInboxResponse>(resp);
}

export async function getApprovalTicket(
  ticketId: string,
): Promise<ApprovalTicketDetail> {
  const resp = await fetch(`${API_BASE}/${encodeURIComponent(ticketId)}`, {
    credentials: "include",
  });
  return readJson<ApprovalTicketDetail>(resp);
}

export async function submitApprovalDecision(
  ticketId: string,
  body: Omit<ApprovalDecisionRequest, "request_id"> & { request_id?: string },
): Promise<ApprovalDecisionResponse> {
  const payload: ApprovalDecisionRequest = {
    request_id: body.request_id ?? newRequestId(),
    action: body.action,
    edited_payload: body.edited_payload,
    target_actor_id: body.target_actor_id,
    comment: body.comment,
    answer: body.answer,
  };
  const resp = await fetch(
    `${API_BASE}/${encodeURIComponent(ticketId)}/decision`,
    {
      body: JSON.stringify(payload),
      credentials: "include",
      headers: { "Content-Type": "application/json" },
      method: "POST",
    },
  );
  return readJson<ApprovalDecisionResponse>(resp);
}
