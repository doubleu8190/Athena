import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useCallback, useMemo, useRef, useState } from "react";

import { ApiError } from "../../shared/api/client";
import { toast } from "../../shared/ui";
import { chatKeys } from "./queryKeys";
import {
  activateThreadBranch,
  forkThread,
  listSessionThreadBranches,
  listThreadBranchMessages,
  type ThreadBranchMessageItem,
  type ThreadBranchSummary,
  type ThreadBranchTreeResponse,
  type ThreadSiblingBranchRef,
} from "./threadsApi";

export interface BranchMessageMeta {
  checkpointId: string;
  previousCheckpointId: string | null;
  siblingBranches: ThreadSiblingBranchRef[];
}

export interface CreateBranchParams {
  branchName?: string;
  targetCheckpointId: string | null;
}

export interface UseSessionBranchesOptions {
  onActiveRunChange: (runId: string | null) => void;
  onSelectBranchId?: (branchId: string | null) => void;
  selectedBranchId?: string | null;
  sessionId: string;
}

const EMPTY_BRANCH_TREE: ThreadBranchTreeResponse = {
  active_branch_id: null,
  branches: [],
  thread_id: "",
};

const EMPTY_BRANCH_MESSAGES: ThreadBranchMessageItem[] = [];

function buildBranchMessageMetaMap(
  messages: readonly ThreadBranchMessageItem[],
): ReadonlyMap<string, BranchMessageMeta> {
  const lastIndexByCheckpoint = new Map<string, number>();
  for (let i = 0; i < messages.length; i += 1) {
    const ckptId = messages[i]?.checkpoint_id;
    if (ckptId) {
      lastIndexByCheckpoint.set(ckptId, i);
    }
  }
  const map = new Map<string, BranchMessageMeta>();
  for (let i = 0; i < messages.length; i += 1) {
    const msg = messages[i];
    const previousCheckpointId = i > 0 ? (messages[i - 1]?.checkpoint_id ?? null) : null;
    const isLastInCheckpoint =
      Boolean(msg.checkpoint_id) && lastIndexByCheckpoint.get(msg.checkpoint_id) === i;
    const siblingBranches =
      isLastInCheckpoint && msg.sibling_branches.length > 1
        ? msg.sibling_branches
        : [];
    map.set(msg.id, {
      checkpointId: msg.checkpoint_id,
      previousCheckpointId,
      siblingBranches,
    });
  }
  return map;
}

export function useSessionBranches({
  onActiveRunChange,
  onSelectBranchId,
  selectedBranchId = null,
  sessionId,
}: UseSessionBranchesOptions) {
  const queryClient = useQueryClient();
  const [isSwitching, setIsSwitching] = useState(false);
  const [isForking, setIsForking] = useState(false);
  const switchingRef = useRef(false);
  const forkingRef = useRef(false);

  const branchesQuery = useQuery({
    enabled: Boolean(sessionId),
    queryFn: async () => {
      try {
        return await listSessionThreadBranches(sessionId);
      } catch (err) {
        if (err instanceof ApiError && err.status === 404) {
          return EMPTY_BRANCH_TREE;
        }
        throw err;
      }
    },
    queryKey: chatKeys.threadBranches(sessionId),
    retry: false,
    staleTime: 10_000,
  });

  const threadId = branchesQuery.data?.thread_id || null;
  const activeBranchId =
    selectedBranchId ?? (branchesQuery.data?.active_branch_id || null);

  const visibleBranches = useMemo<ThreadBranchSummary[]>(() => {
    const rows = branchesQuery.data?.branches ?? [];
    return rows.filter((branch) => branch.status !== "ARCHIVED");
  }, [branchesQuery.data?.branches]);

  const activeBranch = useMemo<ThreadBranchSummary | null>(() => {
    if (!activeBranchId) {
      return visibleBranches.find((item) => item.is_active) ?? null;
    }
    return (
      visibleBranches.find((item) => item.id === activeBranchId) ??
      visibleBranches.find((item) => item.is_active) ??
      null
    );
  }, [activeBranchId, visibleBranches]);

  const branchMessagesQuery = useQuery({
    enabled: Boolean(threadId && activeBranchId),
    queryFn: async () => {
      if (!threadId || !activeBranchId) {
        return {
          active_branch_id: null,
          branch_id: "",
          messages: EMPTY_BRANCH_MESSAGES,
          thread_id: "",
        };
      }
      try {
        return await listThreadBranchMessages(threadId, activeBranchId);
      } catch (err) {
        if (err instanceof ApiError && err.status === 404) {
          return {
            active_branch_id: activeBranchId,
            branch_id: activeBranchId,
            messages: EMPTY_BRANCH_MESSAGES,
            thread_id: threadId,
          };
        }
        throw err;
      }
    },
    queryKey: chatKeys.threadBranchMessages(sessionId, activeBranchId ?? ""),
    retry: false,
    staleTime: 5_000,
  });

  const branchMessageMetaById = useMemo<ReadonlyMap<string, BranchMessageMeta>>(
    () => buildBranchMessageMetaMap(branchMessagesQuery.data?.messages ?? EMPTY_BRANCH_MESSAGES),
    [branchMessagesQuery.data?.messages],
  );

  const invalidateBranchQueries = useCallback(
    async (targetBranchId?: string | null) => {
      const effectiveBranchId = targetBranchId ?? activeBranchId;
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: chatKeys.threadBranches(sessionId),
        }),
        queryClient.invalidateQueries({
          queryKey: chatKeys.threadBranchMessagesPrefix(sessionId),
        }),
        queryClient.invalidateQueries({
          queryKey: chatKeys.messages(sessionId, effectiveBranchId),
        }),
        queryClient.invalidateQueries({
          queryKey: chatKeys.latestRun(sessionId, effectiveBranchId),
        }),
      ]);
    },
    [activeBranchId, queryClient, sessionId],
  );

  const switchBranch = useCallback(
    async (branchId: string): Promise<boolean> => {
      if (!threadId || !branchId || switchingRef.current || forkingRef.current) {
        return false;
      }
      if (branchId === activeBranchId) {
        return true;
      }
      const previousBranchId = activeBranchId;
      switchingRef.current = true;
      setIsSwitching(true);
      onSelectBranchId?.(branchId);
      try {
        const res = await activateThreadBranch(threadId, branchId);
        onActiveRunChange(res.active_run_id ?? null);
        await invalidateBranchQueries(branchId);
        return true;
      } catch (err) {
        onSelectBranchId?.(previousBranchId);
        toast.error(err instanceof Error ? err.message : "切换分支失败");
        return false;
      } finally {
        switchingRef.current = false;
        setIsSwitching(false);
      }
    },
    [
      activeBranchId,
      invalidateBranchQueries,
      onActiveRunChange,
      onSelectBranchId,
      threadId,
    ],
  );

  const createBranch = useCallback(
    async ({ branchName, targetCheckpointId }: CreateBranchParams): Promise<boolean> => {
      if (!threadId || switchingRef.current || forkingRef.current) {
        return false;
      }
      forkingRef.current = true;
      setIsForking(true);
      try {
        const res = await forkThread(threadId, {
          activate_branch: true,
          branch_name: branchName?.trim() || undefined,
          fork_reason: "USER_EDIT",
          resume_immediately: false,
          source_branch_id: activeBranchId ?? undefined,
          target_checkpoint_id: targetCheckpointId,
        });
        if (res.branch_id) {
          onSelectBranchId?.(res.branch_id);
        }
        onActiveRunChange(null);
        await invalidateBranchQueries(res.branch_id);
        toast.success("已创建并切换到新分支");
        return true;
      } catch (err) {
        toast.error(err instanceof Error ? err.message : "创建分支失败");
        return false;
      } finally {
        forkingRef.current = false;
        setIsForking(false);
      }
    },
    [
      activeBranchId,
      invalidateBranchQueries,
      onActiveRunChange,
      onSelectBranchId,
      threadId,
    ],
  );

  const editMessageAndFork = useCallback(
    async (messageId: string, editedText: string): Promise<boolean> => {
      const normalized = editedText.trim();
      if (!normalized) {
        toast.error("消息内容不能为空");
        return false;
      }
      if (!threadId || switchingRef.current || forkingRef.current) {
        return false;
      }
      const meta = branchMessageMetaById.get(messageId);
      if (!meta) {
        toast.error("未找到该消息对应的分支检查点，请刷新后重试");
        return false;
      }
      forkingRef.current = true;
      setIsForking(true);
      try {
        const res = await forkThread(threadId, {
          activate_branch: true,
          fork_reason: "USER_EDIT",
          new_user_input: { user_text: normalized },
          resume_immediately: true,
          source_branch_id: activeBranchId ?? undefined,
          target_checkpoint_id: meta.previousCheckpointId,
        });
        if (res.branch_id) {
          onSelectBranchId?.(res.branch_id);
        }
        onActiveRunChange(res.run_id ?? null);
        await invalidateBranchQueries(res.branch_id);
        toast.success("已从编辑位置创建新分支并发送");
        return true;
      } catch (err) {
        toast.error(err instanceof Error ? err.message : "编辑分叉失败");
        return false;
      } finally {
        forkingRef.current = false;
        setIsForking(false);
      }
    },
    [
      activeBranchId,
      branchMessageMetaById,
      invalidateBranchQueries,
      onActiveRunChange,
      onSelectBranchId,
      threadId,
    ],
  );

  return {
    activeBranch,
    activeBranchId,
    branchMessageMetaById,
    branches: visibleBranches,
    createBranch,
    editMessageAndFork,
    isBusy: isSwitching || isForking,
    isForking,
    isSwitching,
    switchBranch,
    threadId,
  };
}
