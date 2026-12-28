import { apiJson } from "../../shared/api/client";

export interface ThreadSiblingBranchRef {
  branch_id: string;
  branch_name: string;
  fork_reason: string;
  is_active: boolean;
  head_checkpoint_id: string | null;
}

export interface ThreadBranchSummary {
  id: string;
  thread_id: string;
  name: string;
  base_checkpoint_id: string | null;
  head_checkpoint_id: string | null;
  created_from_branch_id: string | null;
  fork_after_sequence: number | null;
  fork_reason: string;
  status: string;
  is_active: boolean;
  created_at: string;
  updated_at: string;
}

export interface ThreadBranchTreeResponse {
  thread_id: string;
  active_branch_id: string | null;
  branches: ThreadBranchSummary[];
}

export interface ThreadBranchMessageItem {
  id: string;
  thread_id: string;
  branch_id: string;
  run_id: string;
  checkpoint_id: string;
  sequence: number;
  role: string;
  status: string;
  parts: Array<Record<string, unknown>>;
  metadata: Record<string, unknown>;
  created_at: string;
  completed_at: string | null;
  sibling_branches: ThreadSiblingBranchRef[];
}

export interface ThreadBranchMessagesResponse {
  thread_id: string;
  branch_id: string;
  active_branch_id: string | null;
  messages: ThreadBranchMessageItem[];
}

export interface ThreadForkRequest {
  target_checkpoint_id?: string | null;
  source_branch_id?: string;
  branch_name?: string;
  fork_reason?:
    | "USER_EDIT"
    | "USER_RETRY"
    | "MODEL_SWITCH"
    | "ADMIN_DEBUG"
    | "EVAL_REPLAY";
  state_patch?: Record<string, unknown>;
  override_model_profile_id?: string;
  resume_immediately?: boolean;
  new_user_input?: Record<string, unknown>;
  activate_branch?: boolean;
}

export interface ThreadForkResult {
  thread_id: string;
  branch_id: string;
  branch_name: string;
  base_checkpoint_id: string | null;
  head_checkpoint_id: string | null;
  fork_after_sequence: number | null;
  fork_reason: string;
  active_branch_id: string | null;
  run_id: string | null;
  run_status: string | null;
}

export interface ActivateThreadBranchResponse {
  thread_id: string;
  active_branch_id: string;
  head_checkpoint_id: string | null;
  messages: ThreadBranchMessageItem[];
  active_run_id: string | null;
  active_run_status: string | null;
}

export function listThreadBranches(
  threadId: string,
): Promise<ThreadBranchTreeResponse> {
  return apiJson<ThreadBranchTreeResponse>(
    `/threads/${encodeURIComponent(threadId)}/branches`,
  );
}

export function listSessionThreadBranches(
  sessionId: string,
): Promise<ThreadBranchTreeResponse> {
  return apiJson<ThreadBranchTreeResponse>(
    `/threads/by-session/${encodeURIComponent(sessionId)}/branches`,
  );
}

export function activateThreadBranch(
  threadId: string,
  branchId: string,
): Promise<ActivateThreadBranchResponse> {
  return apiJson<ActivateThreadBranchResponse>(
    `/threads/${encodeURIComponent(threadId)}/branches/${encodeURIComponent(branchId)}/activate`,
    { method: "POST" },
  );
}

export function listThreadBranchMessages(
  threadId: string,
  branchId: string,
): Promise<ThreadBranchMessagesResponse> {
  return apiJson<ThreadBranchMessagesResponse>(
    `/threads/${encodeURIComponent(threadId)}/branches/${encodeURIComponent(branchId)}/messages`,
  );
}

export function forkThread(
  threadId: string,
  body: ThreadForkRequest,
): Promise<ThreadForkResult> {
  return apiJson<ThreadForkResult>(
    `/threads/${encodeURIComponent(threadId)}/fork`,
    { method: "POST", body },
  );
}
