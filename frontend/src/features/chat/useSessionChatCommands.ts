import { useQueryClient, type QueryClient } from "@tanstack/react-query";
import {
  useCallback,
  useMemo,
  useRef,
  useState,
  type Dispatch,
  type RefObject,
  type SetStateAction,
} from "react";

import type { PendingSessionUpload } from "../files/model";
import {
  cancelRun,
  retryRun,
  submitRun,
  submitRunInteractions,
} from "./api";
import type { ChatAutoScrollRequest } from "./ChatMessageList";
import { useDraftHandoffs } from "./DraftChatContext";
import { chatErrorMessage, requestIdCanBeReused } from "./errorMessages";
import {
  runResultIsStale,
  type Run,
  type RunListResponse,
  type RunStatus,
  type ToolApprovalDecisionItem,
  type UserInputAnswerItem,
} from "./model";
import { chatKeys } from "./queryKeys";
import { newRequestId } from "../../shared/lib/requestId";

interface FailedComposerCommand {
  branchId: string | null;
  fileIds: string[];
  inputRequestId?: string;
  kind: "answer" | "submit";
  knowledgeBaseIds: string[] | null;
  modelProfileId: string | null;
  requestId: string;
  reuseRequestId: boolean;
  skillIds: string[];
  text: string;
}

type RunCommandKind =
  | "answer"
  | "interactions"
  | "cancel"
  | "retry"
  | "submit";

interface ActiveRunCommand {
  kind: RunCommandKind;
  runId: string | null;
  token: number;
}

type InteractionsRequestCache = Record<
  string,
  {
    fingerprint: string;
    requestId: string;
  }
>;

export interface RunSnapshotRefValue {
  run: Run | null;
  status: RunStatus | null;
  streamRunId: string | null;
  streamStatus: RunStatus | null;
}

export interface UseSessionChatCommandsOptions {
  branchId?: string | null;
  currentRunId: string | null;
  flushReconcile: () => void;
  hasPendingInteractions: boolean;
  isActive: boolean;
  isLatestRun: boolean;
  latestRunsIsSuccess: boolean;
  onBranchResolved?: (branchId: string) => void;
  run: Run | null;
  runSnapshotRef: RefObject<RunSnapshotRefValue>;
  sessionId: string;
  setSelectedRunId: Dispatch<SetStateAction<string | null>>;
  status: RunStatus | null;
  syncStreamStatus: (runId: string, status: RunStatus) => void;
}

/**
 * 同步补丁单个 Run 在详情缓存（chatKeys.run）与最新列表缓存（chatKeys.latestRun）中的投影，
 * 供 SSE 快照投影与子智能体 HITL 乐观更新共用，避免两处缓存口径漂移。
 */
export function patchCachedRunProjection(
  queryClient: QueryClient,
  sessionId: string,
  runId: string,
  updater: (existing: Run) => Run,
  branchId?: string | null,
): void {
  queryClient.setQueryData<Run>(chatKeys.run(sessionId, runId), (existing) =>
    existing ? updater(existing) : existing,
  );
  queryClient.setQueryData<RunListResponse>(
    chatKeys.latestRun(sessionId, branchId),
    (existing) =>
      existing
        ? {
            ...existing,
            items: existing.items.map((item) =>
              item.id === runId ? updater(item) : item,
            ),
          }
        : existing,
  );
}

/** 精确对比知识库三态（null / [] / string[]），确保 request_id 幂等指纹与后端完全一致。 */
function knowledgeScopeEqual(
  left: string[] | null | undefined,
  right: string[] | null | undefined,
): boolean {
  const normalizedLeft = left ?? null;
  const normalizedRight = right ?? null;
  if (normalizedLeft === null || normalizedRight === null) {
    return normalizedLeft === normalizedRight;
  }
  return (
    normalizedLeft.length === normalizedRight.length &&
    normalizedLeft.every((id, index) => id === normalizedRight[index])
  );
}

interface ComposerFingerprintCandidate {
  branchId: string | null;
  fileIds: string[];
  inputRequestId?: string;
  isAnswering: boolean;
  knowledgeBaseIds: string[] | null;
  modelProfileId: string | null;
  skillIds: string[];
  text: string;
}

function canReuseFailedComposerCommand(
  failedCommand: FailedComposerCommand | null,
  candidate: ComposerFingerprintCandidate,
): failedCommand is FailedComposerCommand {
  if (!failedCommand || !failedCommand.reuseRequestId) {
    return false;
  }
  return (
    failedCommand.branchId === candidate.branchId &&
    failedCommand.text === candidate.text &&
    failedCommand.fileIds.join("\u0000") ===
      candidate.fileIds.join("\u0000") &&
    failedCommand.skillIds.join("\u0000") ===
      candidate.skillIds.join("\u0000") &&
    knowledgeScopeEqual(
      failedCommand.knowledgeBaseIds,
      candidate.knowledgeBaseIds,
    ) &&
    (failedCommand.modelProfileId ?? null) ===
      (candidate.modelProfileId ?? null) &&
    (candidate.isAnswering
      ? failedCommand.kind === "answer" &&
        failedCommand.inputRequestId === candidate.inputRequestId
      : failedCommand.kind === "submit")
  );
}

function buildInteractionsFingerprint(
  approvals: readonly ToolApprovalDecisionItem[],
  inputs: readonly UserInputAnswerItem[],
): string {
  const sortedApprovals = [...approvals]
    .sort((a, b) => a.call_id.localeCompare(b.call_id))
    .map((a) => `${a.call_id}:${a.decision}:${a.expected_script_sha256 ?? ""}`);
  const sortedInputs = [...inputs]
    .sort((a, b) => a.input_request_id.localeCompare(b.input_request_id))
    .map((i) => `${i.input_request_id}:${i.text}`);
  return `${sortedApprovals.join("|")}##${sortedInputs.join("|")}`;
}

/** 相同批量交互决策重试时复用原 request_id，变更任一决策或回答时签发全新幂等键。 */
function resolveInteractionsRequestId(
  cache: InteractionsRequestCache,
  key: string,
  fingerprint: string,
): string {
  const previous = cache[key];
  const requestId =
    previous?.fingerprint === fingerprint
      ? previous.requestId
      : newRequestId();
  cache[key] = { fingerprint, requestId };
  return requestId;
}

function selectNewestCachedRun(candidates: readonly Run[]): Run | null {
  return candidates.reduce<Run | null>((current, candidate) => {
    if (!current) {
      return candidate;
    }
    if (candidate.execution_epoch !== current.execution_epoch) {
      return candidate.execution_epoch > current.execution_epoch
        ? candidate
        : current;
    }
    if (candidate.event_sequence !== current.event_sequence) {
      return candidate.event_sequence > current.event_sequence
        ? candidate
        : current;
    }
    return Date.parse(candidate.updated_at) > Date.parse(current.updated_at)
      ? candidate
      : current;
  }, null);
}

/**
 * 会话工作台命令与交互提交子 Hook：
 * 集中封装共享命令锁、提交/回答幂等指纹缓存（failedCommand）、主任务批量交互提交、
 * 子智能体独立批量交互提交与乐观缓存补丁、失败重试弹窗及草稿交接输入器状态。
 */
export function useSessionChatCommands({
  branchId = null,
  currentRunId,
  flushReconcile,
  hasPendingInteractions,
  isActive,
  isLatestRun,
  latestRunsIsSuccess,
  onBranchResolved,
  run,
  runSnapshotRef,
  sessionId,
  setSelectedRunId,
  status,
  syncStreamStatus,
}: UseSessionChatCommandsOptions) {
  const queryClient = useQueryClient();
  const { clearSessionHandoff, getSessionHandoff } = useDraftHandoffs();
  const initialHandoff = useMemo(
    () => getSessionHandoff(sessionId),
    [getSessionHandoff, sessionId],
  );

  const [selectedSkillIds, setSelectedSkillIds] = useState<string[]>(
    initialHandoff?.selectedSkillIds ?? [],
  );
  const [selectedFileIds, setSelectedFileIds] = useState<string[]>(
    initialHandoff?.inputFileIds ?? [],
  );
  const [knowledgeBaseIds, setKnowledgeBaseIds] = useState<string[] | null>(
    initialHandoff?.knowledgeBaseIds ?? null,
  );
  const [modelProfileId, setModelProfileId] = useState<string | null>(
    initialHandoff?.modelProfileId ?? null,
  );
  const [handoffUploads, setHandoffUploads] = useState<PendingSessionUpload[]>(
    initialHandoff?.pendingUploads ?? [],
  );
  const [hasBlockingUploads, setHasBlockingUploads] = useState(
    () => (initialHandoff?.pendingUploads?.length ?? 0) > 0,
  );
  const [commandError, setCommandError] = useState<string | null>(
    initialHandoff?.error ?? null,
  );
  const [commandNotice, setCommandNotice] = useState<string | null>(null);
  const [failedCommand, setFailedCommand] =
    useState<FailedComposerCommand | null>(
      initialHandoff
        ? {
            branchId: branchId ?? null,
            fileIds: initialHandoff.inputFileIds ?? [],
            kind: "submit",
            knowledgeBaseIds: initialHandoff.knowledgeBaseIds ?? null,
            modelProfileId: initialHandoff.modelProfileId ?? null,
            requestId: initialHandoff.requestId,
            reuseRequestId: initialHandoff.reuseRequestId,
            skillIds: initialHandoff.selectedSkillIds ?? [],
            text: initialHandoff.draft,
          }
        : null,
    );
  const [activeCommand, setActiveCommand] = useState<RunCommandKind | null>(
    null,
  );
  const [mainInteractionsError, setMainInteractionsError] = useState<
    string | null
  >(null);
  const [busySubagentRunIds, setBusySubagentRunIds] = useState<
    ReadonlySet<string>
  >(new Set());
  const [subagentInteractionsErrors, setSubagentInteractionsErrors] = useState<
    Record<string, string>
  >({});
  const [retryOpen, setRetryOpen] = useState(false);
  const [retryError, setRetryError] = useState<string | null>(null);
  const [autoScrollRequest, setAutoScrollRequest] =
    useState<ChatAutoScrollRequest | null>(null);

  const commandLockRef = useRef<ActiveRunCommand | null>(null);
  const commandTokenRef = useRef(0);
  const mainInteractionsRequestRef = useRef<InteractionsRequestCache>({});
  const busySubagentRunIdsRef = useRef<Set<string>>(new Set());
  const subagentInteractionsRequestRef = useRef<InteractionsRequestCache>({});
  const retryRequestRef = useRef<{ requestId: string; runId: string } | null>(
    null,
  );

  const beginRunCommand = useCallback(
    (kind: RunCommandKind, runId: string | null): number | null => {
      if (commandLockRef.current) {
        return null;
      }
      const token = commandTokenRef.current + 1;
      commandTokenRef.current = token;
      commandLockRef.current = { kind, runId, token };
      setCommandNotice(null);
      setActiveCommand(kind);
      return token;
    },
    [],
  );

  const endRunCommand = useCallback((token: number) => {
    if (commandLockRef.current?.token !== token) {
      return;
    }
    commandLockRef.current = null;
    setActiveCommand(null);
  }, []);

  const isCurrentRunCommand = useCallback(
    (token: number) => commandLockRef.current?.token === token,
    [],
  );

  const applyRunResult = useCallback(
    (nextRun: Run, commandToken: number): boolean => {
      if (!isCurrentRunCommand(commandToken)) {
        flushReconcile();
        return false;
      }
      const locked = commandLockRef.current;
      if (
        locked?.runId &&
        (locked.kind === "answer" ||
          locked.kind === "interactions" ||
          locked.kind === "cancel") &&
        locked.runId !== nextRun.id
      ) {
        flushReconcile();
        return false;
      }
      const liveState = runSnapshotRef.current;
      if (
        liveState &&
        liveState.streamRunId === nextRun.id &&
        (liveState.streamStatus === "cancelling" ||
          liveState.streamStatus === "cancelled") &&
        nextRun.status !== "cancelling" &&
        nextRun.status !== "cancelled"
      ) {
        flushReconcile();
        return false;
      }

      const targetBranchId = nextRun.branch_id ?? branchId ?? null;
      const latestPage = queryClient.getQueryData<RunListResponse>(
        chatKeys.latestRun(sessionId, targetBranchId),
      );
      const cachedRuns = [
        latestPage?.items.find((item) => item.id === nextRun.id),
        queryClient.getQueryData<Run>(chatKeys.run(sessionId, nextRun.id)),
        liveState?.run?.id === nextRun.id ? liveState.run : null,
      ].filter((item): item is Run => Boolean(item));
      const currentRun = selectNewestCachedRun(cachedRuns);
      if (currentRun && runResultIsStale(nextRun, currentRun)) {
        flushReconcile();
        return false;
      }

      setSelectedRunId(nextRun.id);
      syncStreamStatus(nextRun.id, nextRun.status);
      queryClient.setQueryData(chatKeys.latestRun(sessionId, targetBranchId), {
        items: [nextRun],
        next_cursor: null,
      });
      queryClient.setQueryData(chatKeys.run(sessionId, nextRun.id), nextRun);
      void queryClient.invalidateQueries({
        queryKey: chatKeys.latestRun(sessionId, targetBranchId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.messages(sessionId, targetBranchId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.run(sessionId, nextRun.id),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.toolCalls(sessionId, nextRun.id),
      });
      return true;
    },
    [
      branchId,
      flushReconcile,
      isCurrentRunCommand,
      queryClient,
      runSnapshotRef,
      sessionId,
      setSelectedRunId,
      syncStreamStatus,
    ],
  );

  const handleSubmit = useCallback(
    async (submittedDraft: string): Promise<boolean> => {
      const text = submittedDraft.trim();
      if (!text || commandLockRef.current) {
        return false;
      }
      if (hasBlockingUploads || handoffUploads.length > 0) {
        setCommandError(
          "请先等待附件上传完成，或重试/移除失败的附件后再提交。",
        );
        return false;
      }
      if (isActive || hasPendingInteractions) {
        return false;
      }
      if (!run && !latestRunsIsSuccess) {
        return false;
      }

      const targetRunId = run?.id ?? null;
      const submittedSkillIds = [...selectedSkillIds];
      const submittedFileIds = [...selectedFileIds];
      const submittedKnowledgeBaseIds =
        knowledgeBaseIds === null ? null : [...knowledgeBaseIds];
      const submittedModelProfileId = modelProfileId;
      const commandToken = beginRunCommand("submit", targetRunId);
      if (commandToken === null) {
        return false;
      }
      const requestId = canReuseFailedComposerCommand(failedCommand, {
        branchId: branchId ?? null,
        fileIds: submittedFileIds,
        isAnswering: false,
        knowledgeBaseIds: submittedKnowledgeBaseIds,
        modelProfileId: submittedModelProfileId,
        skillIds: submittedSkillIds,
        text,
      })
        ? failedCommand.requestId
        : newRequestId();

      setCommandError(null);
      try {
        const nextRun = await submitRun(
          sessionId,
          requestId,
          text,
          submittedSkillIds,
          submittedFileIds,
          {
            branchId: branchId ?? undefined,
            knowledgeBaseIds: submittedKnowledgeBaseIds,
            modelProfileId: submittedModelProfileId,
          },
        );
        if (!branchId && nextRun.branch_id) {
          onBranchResolved?.(nextRun.branch_id);
        }
        applyRunResult(nextRun, commandToken);
        void queryClient.invalidateQueries({
          queryKey: chatKeys.threadBranches(sessionId),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.threadBranchMessagesPrefix(sessionId),
        });

        if (isCurrentRunCommand(commandToken)) {
          setFailedCommand(null);
          setSelectedFileIds([]);
          setSelectedSkillIds([]);
          setHandoffUploads([]);
          clearSessionHandoff(sessionId);
          setAutoScrollRequest({
            key: `${commandToken}:${requestId}`,
            messageId: nextRun.trigger_message_id,
          });
          setCommandNotice("消息已提交，正在按服务端最新运行状态同步。");
          return true;
        }
        return false;
      } catch (error) {
        if (isCurrentRunCommand(commandToken)) {
          setFailedCommand({
            branchId: branchId ?? null,
            fileIds: submittedFileIds,
            kind: "submit",
            knowledgeBaseIds: submittedKnowledgeBaseIds,
            modelProfileId: submittedModelProfileId,
            requestId,
            reuseRequestId: requestIdCanBeReused(error),
            skillIds: submittedSkillIds,
            text,
          });
          setCommandNotice(null);
          setCommandError(chatErrorMessage(error));
          flushReconcile();
        }
        return false;
      } finally {
        endRunCommand(commandToken);
      }
    },
    [
      applyRunResult,
      beginRunCommand,
      branchId,
      clearSessionHandoff,
      endRunCommand,
      failedCommand,
      flushReconcile,
      handoffUploads.length,
      hasBlockingUploads,
      hasPendingInteractions,
      isActive,
      isCurrentRunCommand,
      knowledgeBaseIds,
      latestRunsIsSuccess,
      modelProfileId,
      onBranchResolved,
      queryClient,
      run,
      selectedFileIds,
      selectedSkillIds,
      sessionId,
    ],
  );

  const handleCancel = useCallback(async () => {
    if (!run || commandLockRef.current) {
      return;
    }
    const commandToken = beginRunCommand("cancel", run.id);
    if (commandToken === null) {
      return;
    }
    setCommandError(null);
    try {
      const nextRun = await cancelRun(sessionId, run.id);
      applyRunResult(nextRun, commandToken);
    } catch (error) {
      if (isCurrentRunCommand(commandToken)) {
        setCommandError(chatErrorMessage(error));
        flushReconcile();
      }
    } finally {
      endRunCommand(commandToken);
    }
  }, [
    applyRunResult,
    beginRunCommand,
    endRunCommand,
    flushReconcile,
    isCurrentRunCommand,
    run,
    sessionId,
  ]);

  const activeRunId = run?.id ?? null;

  const handleSubmitMainInteractions = useCallback(
    async (
      approvals: ToolApprovalDecisionItem[],
      inputs: UserInputAnswerItem[],
    ) => {
      if (!activeRunId || commandLockRef.current) {
        return;
      }
      const commandToken = beginRunCommand("interactions", activeRunId);
      if (commandToken === null) {
        return;
      }
      const fingerprint = buildInteractionsFingerprint(approvals, inputs);
      const requestId = resolveInteractionsRequestId(
        mainInteractionsRequestRef.current,
        activeRunId,
        fingerprint,
      );
      setMainInteractionsError(null);
      try {
        const nextRun = await submitRunInteractions(sessionId, activeRunId, {
          request_id: requestId,
          approvals,
          inputs,
        });
        delete mainInteractionsRequestRef.current[activeRunId];
        setMainInteractionsError(null);
        setCommandError(null);
        applyRunResult(nextRun, commandToken);
      } catch (error) {
        if (isCurrentRunCommand(commandToken)) {
          setMainInteractionsError(chatErrorMessage(error));
          flushReconcile();
        }
      } finally {
        endRunCommand(commandToken);
      }
    },
    [
      activeRunId,
      applyRunResult,
      beginRunCommand,
      endRunCommand,
      flushReconcile,
      isCurrentRunCommand,
      sessionId,
    ],
  );

  const handleSubmitSubagentInteractions = useCallback(
    async (
      subRunId: string,
      approvals: ToolApprovalDecisionItem[],
      inputs: UserInputAnswerItem[],
    ) => {
      if (busySubagentRunIdsRef.current.has(subRunId)) {
        return;
      }
      busySubagentRunIdsRef.current.add(subRunId);
      const fingerprint = buildInteractionsFingerprint(approvals, inputs);
      const requestId = resolveInteractionsRequestId(
        subagentInteractionsRequestRef.current,
        subRunId,
        fingerprint,
      );
      setSubagentInteractionsErrors((current) => {
        if (!(subRunId in current)) {
          return current;
        }
        const next = { ...current };
        delete next[subRunId];
        return next;
      });
      setBusySubagentRunIds((current) => new Set([...current, subRunId]));
      try {
        const nextSubRun = await submitRunInteractions(sessionId, subRunId, {
          request_id: requestId,
          approvals,
          inputs,
        });
        delete subagentInteractionsRequestRef.current[subRunId];
        const answersByRequestId = new Map(
          inputs.map((item) => [item.input_request_id, item.text]),
        );
        queryClient.setQueryData<Run>(
          chatKeys.run(sessionId, nextSubRun.id),
          (existing) => {
            if (
              !nextSubRun.input_interactions?.length &&
              existing?.input_interactions?.length &&
              answersByRequestId.size > 0
            ) {
              return {
                ...nextSubRun,
                input_interactions: existing.input_interactions.map((item) => {
                  const answerText = answersByRequestId.get(
                    item.input_request_id,
                  );
                  return answerText !== undefined
                    ? {
                        ...item,
                        answer_text: answerText,
                        answered_at:
                          item.answered_at ?? new Date().toISOString(),
                        status: "answered",
                      }
                    : item;
                }),
              };
            }
            return nextSubRun;
          },
        );
        void queryClient.invalidateQueries({
          queryKey: chatKeys.run(sessionId, nextSubRun.id),
        });
        void queryClient.invalidateQueries({
          queryKey: chatKeys.toolCalls(sessionId, nextSubRun.id),
        });
        if (currentRunId) {
          patchCachedRunProjection(
            queryClient,
            sessionId,
            currentRunId,
            (existing) => ({
              ...existing,
              pending_subagent_approvals: (
                existing.pending_subagent_approvals ?? []
              ).filter((item) => item.sub_run_id !== subRunId),
              pending_subagent_inputs: (
                existing.pending_subagent_inputs ?? []
              ).filter((item) => item.sub_run_id !== subRunId),
              subagent_tasks: (existing.subagent_tasks ?? []).map((task) =>
                task.sub_run_id === subRunId
                  ? {
                      ...task,
                      pending_interactions: [],
                      status: nextSubRun.status,
                    }
                  : task,
              ),
            }),
            branchId,
          );
        }
        flushReconcile();
      } catch (error) {
        setSubagentInteractionsErrors((current) => ({
          ...current,
          [subRunId]: chatErrorMessage(error),
        }));
        flushReconcile();
      } finally {
        busySubagentRunIdsRef.current.delete(subRunId);
        setBusySubagentRunIds((current) => {
          const next = new Set(current);
          next.delete(subRunId);
          return next;
        });
      }
    },
    [branchId, currentRunId, flushReconcile, queryClient, sessionId],
  );

  const openRetryDialog = useCallback(() => {
    setRetryError(null);
    setRetryOpen(true);
  }, []);

  const closeRetryDialog = useCallback(() => {
    setRetryOpen(false);
  }, []);

  const handleRetry = useCallback(async () => {
    if (
      !run ||
      !isLatestRun ||
      status !== "failed" ||
      commandLockRef.current
    ) {
      return;
    }
    const commandToken = beginRunCommand("retry", run.id);
    if (commandToken === null) {
      return;
    }
    setRetryError(null);
    const requestId =
      retryRequestRef.current?.runId === run.id
        ? retryRequestRef.current.requestId
        : newRequestId();
    retryRequestRef.current = { requestId, runId: run.id };
    try {
      const nextRun = await retryRun(sessionId, run.id, requestId);
      retryRequestRef.current = null;
      setRetryError(null);
      setRetryOpen(false);
      setCommandError(null);
      clearSessionHandoff(sessionId);
      if (!applyRunResult(nextRun, commandToken)) {
        setSelectedRunId(null);
      }
      void queryClient.invalidateQueries({
        queryKey: chatKeys.threadBranches(sessionId),
      });
      void queryClient.invalidateQueries({
        queryKey: chatKeys.threadBranchMessagesPrefix(sessionId),
      });
    } catch (error) {
      if (isCurrentRunCommand(commandToken)) {
        setRetryError(chatErrorMessage(error));
        flushReconcile();
      }
    } finally {
      endRunCommand(commandToken);
    }
  }, [
    applyRunResult,
    beginRunCommand,
    clearSessionHandoff,
    endRunCommand,
    flushReconcile,
    isCurrentRunCommand,
    isLatestRun,
    run,
    sessionId,
    setSelectedRunId,
    status,
  ]);

  const sending = activeCommand === "submit" || activeCommand === "answer";
  const submittingMainInteractions = activeCommand === "interactions";
  const stopping = activeCommand === "cancel";
  const retrying = activeCommand === "retry";
  const commandPending = activeCommand !== null;
  const canSendWithoutDraft =
    !commandPending &&
    !hasBlockingUploads &&
    handoffUploads.length === 0 &&
    !isActive &&
    !hasPendingInteractions &&
    Boolean(run || latestRunsIsSuccess);

  return {
    autoScrollRequest,
    busySubagentRunIds,
    canSendWithoutDraft,
    closeRetryDialog,
    commandError,
    commandNotice,
    commandPending,
    handleCancel,
    handleRetry,
    handleSubmit,
    handleSubmitMainInteractions,
    handleSubmitSubagentInteractions,
    handoffUploads,
    initialDraft: initialHandoff?.draft ?? "",
    knowledgeBaseIds,
    mainInteractionsError,
    modelProfileId,
    openRetryDialog,
    retryError,
    retryOpen,
    retrying,
    selectedFileIds,
    selectedSkillIds,
    sending,
    setHasBlockingUploads,
    setHandoffUploads,
    setKnowledgeBaseIds,
    setModelProfileId,
    setSelectedFileIds,
    setSelectedSkillIds,
    stopping,
    subagentInteractionsErrors,
    submittingMainInteractions,
  };
}
