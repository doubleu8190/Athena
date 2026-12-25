export type ApprovalInterruptType =
  | "TOOL_APPROVAL"
  | "USER_INPUT"
  | "PLAN_REVIEW"
  | "HUMAN_TASK"
  | "UNKNOWN_SIDE_EFFECT_CONFIRM";

export type ApprovalTicketStatus =
  | "PENDING"
  | "APPROVED"
  | "EDITED_APPROVED"
  | "REJECTED"
  | "EXPIRED"
  | "CANCELLED";

export type ApprovalActionType =
  | "APPROVE"
  | "EDIT_APPROVE"
  | "REJECT"
  | "REASSIGN";

export type ApprovalInboxTab = "pending" | "initiated" | "resolved";

export interface ApprovalActionItem {
  id: string;
  ticket_id: string;
  actor_id: string;
  action_type: string;
  edited_payload: Record<string, unknown> | null;
  target_actor_id: string | null;
  comment: string | null;
  created_at: string;
}

export interface ApprovalTicketSummary {
  id: string;
  thread_id: string;
  run_id: string;
  checkpoint_ns: string;
  checkpoint_id: string;
  initiator_id: string;
  interrupt_type: ApprovalInterruptType;
  status: ApprovalTicketStatus;
  approval_mode: "ANY" | "ALL";
  summary_for_initiator: string | null;
  is_self_actionable: boolean;
  tool_name: string | null;
  expires_at: string | null;
  resolved_by: string | null;
  resolved_at: string | null;
  created_at: string;
}

export interface ApprovalTicketDetail {
  id: string;
  thread_id: string;
  run_id: string;
  checkpoint_ns: string;
  checkpoint_id: string;
  initiator_id: string;
  interrupt_type: ApprovalInterruptType;
  status: ApprovalTicketStatus;
  approval_mode: "ANY" | "ALL";
  assigned_actor_ids: string[];
  assigned_role_ids: string[];
  required_actor_ids: string[];
  approved_actor_ids: string[];
  summary_for_initiator: string | null;
  is_self_actionable: boolean;
  payload: Record<string, unknown>;
  editable_schema: Record<string, unknown>;
  decision: Record<string, unknown> | null;
  timeout_action: string;
  expires_at: string | null;
  resolved_by: string | null;
  resolved_at: string | null;
  created_at: string;
  actions: ApprovalActionItem[];
}

export interface ApprovalInboxResponse {
  pending_count: number;
  items: ApprovalTicketSummary[];
}

export interface ApprovalDecisionRequest {
  request_id: string;
  action: ApprovalActionType;
  edited_payload?: Record<string, unknown>;
  target_actor_id?: string;
  comment?: string;
  answer?: string;
}

export interface ApprovalDecisionResponse {
  ticket_id: string;
  run_id: string;
  ticket_status: ApprovalTicketStatus;
  run_status: string | null;
  remaining_pending_count: number;
}
