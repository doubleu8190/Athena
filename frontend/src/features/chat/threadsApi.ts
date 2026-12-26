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
  target_checkpoint_id: string;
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

async function readJson<T>(resp: Response): Promise<T> {
  if (!resp.ok) {
    const errText = await resp.text().catch(() => "");
    throw new Error(errText || `HTTP ${resp.status}`);
  }
  return (await resp.json()) as T;
}

export async function listThreadBranches(
  threadId: string,
): Promise<ThreadBranchTreeResponse> {
  const resp = await fetch(
    `/api/v1/threads/${encodeURIComponent(threadId)}/branches`,
    { credentials: "include" },
  );
  return readJson<ThreadBranchTreeResponse>(resp);
}

export async function listSessionThreadBranches(
  sessionId: string,
): Promise<ThreadBranchTreeResponse> {
  const resp = await fetch(
    `/api/v1/threads/by-session/${encodeURIComponent(sessionId)}/branches`,
    { credentials: "include" },
  );
  return readJson<ThreadBranchTreeResponse>(resp);
}

export async function activateThreadBranch(
  threadId: string,
  branchId: string,
): Promise<{
  thread_id: string;
  active_branch_id: string;
  head_checkpoint_id: string | null;
  messages: ThreadBranchMessageItem[];
  active_run_id: string | null;
  active_run_status: string | null;
}> {
  const resp = await fetch(
    `/api/v1/threads/${encodeURIComponent(threadId)}/branches/${encodeURIComponent(branchId)}/activate`,
    { credentials: "include", method: "POST" },
  );
  return readJson(resp);
}

export async function listThreadBranchMessages(
  threadId: string,
  branchId: string,
): Promise<ThreadBranchMessagesResponse> {
  const resp = await fetch(
    `/api/v1/threads/${encodeURIComponent(threadId)}/branches/${encodeURIComponent(branchId)}/messages`,
    { credentials: "include" },
  );
  return readJson<ThreadBranchMessagesResponse>(resp);
}

export async function forkThread(
  threadId: string,
  body: ThreadForkRequest,
): Promise<ThreadForkResult> {
  const resp = await fetch(
    `/api/v1/threads/${encodeURIComponent(threadId)}/fork`,
    {
      body: JSON.stringify(body),
      credentials: "include",
      headers: { "Content-Type": "application/json" },
      method: "POST",
    },
  );
  return readJson<ThreadForkResult>(resp);
}
