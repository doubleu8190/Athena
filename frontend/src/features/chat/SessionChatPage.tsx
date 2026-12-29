import { useQueryClient } from "@tanstack/react-query";
import { RefreshCw, RotateCcw, XCircle } from "lucide-react";
import {
  memo,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ComponentProps,
} from "react";
import { Link, useParams } from "react-router-dom";

import { Button, EmptyState, InlineAlert, toast } from "../../shared/ui";
import { FilePreviewDialog } from "../files/FilePreviewDialog";
import { syncSessionFileInCache, useSessionFiles } from "../files/hooks";
import type { FilePreviewTarget, SessionFile } from "../files/model";
import { sessionFileKeys } from "../files/queryKeys";
import {
  isSessionNotFound,
  sessionErrorMessage,
} from "../sessions/errorMessages";
import { useSession } from "../sessions/hooks";
import type { Session } from "../sessions/model";
import { ChatHeader } from "./ChatHeader";
import { ChatMessageList } from "./ChatMessageList";
import { ExecutionProgressAccordion } from "./ExecutionProgressAccordion";
import { FailedRunCard, RetryRunAlertDialog } from "./FailedRunCard";
import { useRunToolCalls } from "./hooks";
import { useLiveReasoning } from "./LiveReasoningContext";
import { messageText, type ToolApprovalDecisionItem, type UserInputAnswerItem } from "./model";
import { chatKeys } from "./queryKeys";
import {
  SessionComposer,
  type SessionComposerHandle,
} from "./SessionComposer";
import {
  InteractionDockCard,
  type InteractionDockGroup,
} from "./InteractionDockCard";
import {
  CreateBranchDialog,
  SessionBranchBar,
  SessionInterruptOverlayDock,
} from "./SessionGraphControls";
import { SessionFilesDrawer } from "./SessionFilesDrawer";
import { SubagentDetailDrawer } from "./SubagentDetailDrawer";
import { useSessionBranches } from "./useSessionBranches";
import { useSessionChatController } from "./useSessionChatController";

interface SessionWorkbenchProps {
  session: Session | null;
  sessionId: string;
}

type ExecutionProgressSlotProps = Omit<
  ComponentProps<typeof ExecutionProgressAccordion>,
  "liveReasoningRounds"
>;

const ExecutionProgressSlot = memo(function ExecutionProgressSlot(
  props: ExecutionProgressSlotProps,
) {
  const liveReasoningRounds = useLiveReasoning(
    props.sessionId,
    props.run?.id ?? null,
  );
  return (
    <ExecutionProgressAccordion
      {...props}
      liveReasoningRounds={liveReasoningRounds}
    />
  );
});

function SessionWorkbench({ session, sessionId }: SessionWorkbenchProps) {
  const queryClient = useQueryClient();
  const [filesDrawerOpen, setFilesDrawerOpen] = useState(false);
  const [selectedSubRunId, setSelectedSubRunId] = useState<string | null>(null);
  // 统一提升至会话工作台顶层挂载单个 FilePreviewDialog，由消息流、执行进度、输入器与右侧文件抽屉共用；
  // 预览打开期间文件抽屉以 open={filesDrawerOpen && !previewTarget} 主动让位卸载，彻底消除两个兄弟 Radix
  // 模态层同时挂载引发的 DismissableLayer / Escape 竞态与 FocusScope 争抢。
  const [previewTarget, setPreviewTarget] = useState<FilePreviewTarget | null>(
    null,
  );
  const previewTargetRef = useRef<FilePreviewTarget | null>(null);
  previewTargetRef.current = previewTarget;
  // 仅当预览由 SessionFilesDrawer 内部触发时记录对应文件 ID，关闭预览并恢复抽屉后精准归还焦点；
  // 非抽屉入口打开预览时会清空此标记，确保完全保留 FilePreviewDialog 自身的原触发元素回焦逻辑。
  const [drawerRestoreFocusFileId, setDrawerRestoreFocusFileId] = useState<
    string | null
  >(null);
  const composerRef = useRef<SessionComposerHandle>(null);

  const sessionFilesQuery = useSessionFiles(sessionId, Boolean(sessionId));
  const sessionFilesById = useMemo<ReadonlyMap<string, SessionFile>>(() => {
    const map = new Map<string, SessionFile>();
    for (const page of sessionFilesQuery.data?.pages ?? []) {
      for (const file of page.items) {
        map.set(file.id, file);
      }
    }
    return map;
  }, [sessionFilesQuery.data?.pages]);

  const handleOpenFilesDrawer = useCallback(() => {
    setDrawerRestoreFocusFileId(null);
    setSelectedSubRunId(null);
    setFilesDrawerOpen(true);
  }, []);

  const handleFilesDrawerOpenChange = useCallback((nextOpen: boolean) => {
    // 顶层预览打开期间抽屉处于受控让位态，屏蔽期间的开关回调以免误清空用户的抽屉打开意图。
    if (previewTargetRef.current) {
      return;
    }
    if (!nextOpen) {
      setDrawerRestoreFocusFileId(null);
    }
    setFilesDrawerOpen(nextOpen);
  }, []);

  const handleSelectSubagentTask = useCallback((subRunId: string) => {
    setFilesDrawerOpen(false);
    setSelectedSubRunId(subRunId);
  }, []);

  const handleSubagentDrawerOpenChange = useCallback((nextOpen: boolean) => {
    if (previewTargetRef.current) {
      return;
    }
    if (!nextOpen) {
      setSelectedSubRunId(null);
    }
  }, []);

  const handleDrawerFocusRestored = useCallback(() => {
    setDrawerRestoreFocusFileId(null);
  }, []);

  const handlePreviewFile = useCallback((target: FilePreviewTarget) => {
    previewTargetRef.current = target;
    setDrawerRestoreFocusFileId(null);
    setPreviewTarget(target);
  }, []);

  const handlePreviewFileFromDrawer = useCallback(
    (target: FilePreviewTarget) => {
      previewTargetRef.current = target;
      setDrawerRestoreFocusFileId(target.fileId);
      setPreviewTarget(target);
    },
    [],
  );

  const handlePreviewDialogOpenChange = useCallback((nextOpen: boolean) => {
    if (!nextOpen) {
      previewTargetRef.current = null;
      setPreviewTarget(null);
    }
  }, []);

  const handlePreviewMetadataUpdated = useCallback(
    (updatedFile: SessionFile) => {
      syncSessionFileInCache(queryClient, sessionId, updatedFile);
    },
    [queryClient, sessionId],
  );

  const handlePreviewExtractionFailed = useCallback(() => {
    void queryClient.invalidateQueries({
      queryKey: sessionFileKeys.list(sessionId),
    });
  }, [queryClient, sessionId]);

  const [selectedBranchId, setSelectedBranchId] = useState<string | null>(
    () => session?.active_branch_id ?? null,
  );
  const prevSessionIdRef = useRef(sessionId);

  useEffect(() => {
    if (prevSessionIdRef.current !== sessionId) {
      prevSessionIdRef.current = sessionId;
      setSelectedBranchId(session?.active_branch_id ?? null);
    }
  }, [session?.active_branch_id, sessionId]);

  useEffect(() => {
    const targetBranchId = session?.active_branch_id;
    if (selectedBranchId !== null || !targetBranchId) {
      return;
    }
    const branchMessagesKey = chatKeys.messages(sessionId, targetBranchId);
    if (!queryClient.getQueryData(branchMessagesKey)) {
      const legacyMessages = queryClient.getQueryData(
        chatKeys.messages(sessionId),
      );
      if (legacyMessages) {
        queryClient.setQueryData(branchMessagesKey, legacyMessages, {
          updatedAt: 0,
        });
      }
    }
    const branchLatestRunKey = chatKeys.latestRun(sessionId, targetBranchId);
    if (!queryClient.getQueryData(branchLatestRunKey)) {
      const legacyLatestRun = queryClient.getQueryData(
        chatKeys.latestRun(sessionId),
      );
      if (legacyLatestRun) {
        queryClient.setQueryData(branchLatestRunKey, legacyLatestRun, {
          updatedAt: 0,
        });
      }
    }
    setSelectedBranchId(targetBranchId);
  }, [queryClient, selectedBranchId, session?.active_branch_id, sessionId]);

  const handleBranchResolved = useCallback((branchId: string | null) => {
    setSelectedBranchId(branchId);
  }, []);

  const controller = useSessionChatController({
    branchId: selectedBranchId,
    onBranchResolved: handleBranchResolved,
    sessionId,
    sessionTitle: session ? session.title : undefined,
  });

  const {
    autoScrollRequest,
    canSendWithoutDraft,
    closeRetryDialog,
    commandError,
    commandNotice,
    commandPending,
    currentRunId,
    currentRunModelLabel,
    focusedDockRunId,
    handleCancel,
    handleLoadMoreMessages,
    handleRetry,
    handleRetryMessages,
    handleSubmit,
    handleSubmitMainInteractions,
    handleSubmitSubagentInteractions,
    handoffUploads,
    hasPendingInteractions,
    initialDraft,
    interactionDockGroups,
    isActive,
    isLatestRun,
    isWaitingSubagents,
    knowledgeBaseIds,
    latestRunsIsError,
    liveAnnouncement,
    messages,
    messagesQuery,
    modelProfileId,
    openRetryDialog,
    refetchLatestRuns,
    refetchRunDetails,
    retryError,
    retryOpen,
    retrying,
    retryTerminalReconcile,
    run,
    runDetailsIsError,
    selectBranchRun,
    selectedFileIds,
    selectedSkillIds,
    sending,
    setFocusedDockRunId,
    setHasBlockingUploads,
    setHandoffUploads,
    setKnowledgeBaseIds,
    setModelProfileId,
    setSelectedFileIds,
    setSelectedSkillIds,
    status,
    stopping,
    streamEvents,
    streamNotice,
    streamWorkflowNodeSteps,
    subagentTasks,
    terminalMessageFailure,
    transientText,
    transientUnfinished,
  } = controller;

  const {
    activeBranch,
    activeBranchId,
    branchMessageMetaById,
    branches,
    createBranch,
    editMessageAndFork,
    isBusy: isBranchBusy,
    isForking: isBranchForking,
    switchBranch,
    threadId,
  } = useSessionBranches({
    onActiveRunChange: selectBranchRun,
    onSelectBranchId: handleBranchResolved,
    selectedBranchId,
    sessionId,
  });

  const [createBranchTarget, setCreateBranchTarget] = useState<{
    checkpointId: string | null;
    sequence: number | null;
  } | null>(null);
  const [overlayTicketIds, setOverlayTicketIds] = useState<readonly string[]>([]);

  const handleActionableTicketIdsChange = useCallback(
    (ticketIds: readonly string[]) => {
      setOverlayTicketIds((prev) => {
        if (
          prev.length === ticketIds.length &&
          prev.every((id, idx) => id === ticketIds[idx])
        ) {
          return prev;
        }
        return ticketIds;
      });
    },
    [],
  );

  const visibleDockGroups = useMemo(() => {
    if (overlayTicketIds.length === 0) {
      return interactionDockGroups;
    }
    const taken = new Set(overlayTicketIds);
    return interactionDockGroups
      .map((group) => {
        const remaining = group.interactions.filter((interaction) => {
          const callId = interaction.approval_payload?.call_id;
          return !taken.has(interaction.id) && !(callId && taken.has(callId));
        });
        return remaining.length === group.interactions.length
          ? group
          : { ...group, interactions: remaining };
      })
      .filter((group) => group.interactions.length > 0);
  }, [interactionDockGroups, overlayTicketIds]);

  const handleOpenCreateBranchFromHead = useCallback(() => {
    setCreateBranchTarget({
      checkpointId: activeBranch?.head_checkpoint_id ?? null,
      sequence: null,
    });
  }, [activeBranch?.head_checkpoint_id]);

  const handleForkFromMessage = useCallback(
    (target: { checkpointId: string; sequence: number }) => {
      setCreateBranchTarget(target);
    },
    [],
  );

  const handleConfirmCreateBranch = useCallback(
    (branchName: string) =>
      createBranch({
        branchName,
        targetCheckpointId: createBranchTarget?.checkpointId ?? null,
      }),
    [createBranch, createBranchTarget?.checkpointId],
  );

  const handleSelectBranch = useCallback(
    (branchId: string) => {
      void switchBranch(branchId);
    },
    [switchBranch],
  );

  const triggerMessageText = useMemo(() => {
    if (!run?.trigger_message_id) {
      return null;
    }
    const triggerMessage = messages.find(
      (message) => message.id === run.trigger_message_id,
    );
    return triggerMessage ? messageText(triggerMessage).trim() || null : null;
  }, [messages, run?.trigger_message_id]);

  // 稳定回调保证 ChatMessageList、InteractionDockCard 与历史 MessageRow 保持记忆化隔离。
  const handleEditResend = useCallback((text: string) => {
    composerRef.current?.fillDraft(text);
  }, []);

  const handleJumpToSubagentInput = useCallback(
    (subRunId: string) => {
      setFocusedDockRunId(subRunId);
    },
    [setFocusedDockRunId],
  );

  const handleDockFocusConsumed = useCallback(() => {
    setFocusedDockRunId(null);
  }, [setFocusedDockRunId]);

  const handleSubmitDockGroup = useCallback(
    (
      group: InteractionDockGroup,
      approvals: ToolApprovalDecisionItem[],
      inputs: UserInputAnswerItem[],
    ) => {
      if (group.sourceKind === "main") {
        return handleSubmitMainInteractions(approvals, inputs);
      }
      return handleSubmitSubagentInteractions(group.runId, approvals, inputs);
    },
    [handleSubmitMainInteractions, handleSubmitSubagentInteractions],
  );

  // 仅当最新一轮失败，或已取消且当前消息分页包含触发提问文本时，助手消息才展示「重新执行」快捷操作。
  const canRetryFromAssistantMessage =
    isLatestRun &&
    (status === "failed" ||
      (status === "cancelled" && Boolean(triggerMessageText)));

  const handleRetryFromAssistantMessage = useCallback(() => {
    if (status === "failed" && isLatestRun) {
      openRetryDialog();
      return;
    }
    if (status === "cancelled" && triggerMessageText) {
      composerRef.current?.fillDraft(triggerMessageText);
      toast.info("原任务已取消，已为您回填提问以便重新发送");
    }
  }, [isLatestRun, openRetryDialog, status, triggerMessageText]);

  const [reasoningOpen, setReasoningOpen] = useState<{ runId: string; open: boolean }>();
  const reasoningDisclosure = useMemo(() => currentRunId ? {
    open: reasoningOpen?.runId === currentRunId ? reasoningOpen.open : undefined,
    setOpen: (open: boolean) => setReasoningOpen({ runId: currentRunId, open }),
  } : undefined, [currentRunId, reasoningOpen]);

  const currentRunToolCallsQuery = useRunToolCalls(
    sessionId,
    currentRunId,
    Boolean(currentRunId),
  );
  const currentRunHasSteps = useMemo(
    () =>
      (currentRunToolCallsQuery.data?.pages.some((page) => page.items.length > 0) ??
        false) ||
      subagentTasks.length > 0,
    [currentRunToolCallsQuery.data?.pages, subagentTasks.length],
  );

  const hasAnswerText = Boolean(transientText);
  const progressSlot = useMemo(() => {
    // 零 Run 空会话必须返回 null，确保 ChatMessageList 正常渲染「开始这段对话」空态。
    if (!run || !status) {
      return null;
    }
    return (
      <ExecutionProgressSlot
        disclosure={reasoningDisclosure}
        hasAnswerText={hasAnswerText}
        hasReasoning={run.has_reasoning}
        onJumpToSubagentInput={handleJumpToSubagentInput}
        onPreviewFile={handlePreviewFile}
        onSelectSubagentTask={handleSelectSubagentTask}
        run={run}
        runEvents={streamEvents}
        selectedSubRunId={selectedSubRunId}
        sessionId={sessionId}
        status={status}
        subagentTasks={subagentTasks}
        workflowNodeSteps={streamWorkflowNodeSteps}
      />
    );
  }, [
    handleJumpToSubagentInput,
    handlePreviewFile,
    handleSelectSubagentTask,
    hasAnswerText,
    reasoningDisclosure,
    run,
    selectedSubRunId,
    sessionId,
    status,
    streamEvents,
    streamWorkflowNodeSteps,
    subagentTasks,
  ]);

  const topAlertSlot = useMemo(() => {
    const hasTopAlerts =
      latestRunsIsError ||
      (runDetailsIsError && Boolean(currentRunId)) ||
      Boolean(streamNotice) ||
      transientUnfinished ||
      terminalMessageFailure?.runId === currentRunId;

    if (!hasTopAlerts) {
      return null;
    }

    return (
      <div className="space-y-2.5">
        {latestRunsIsError ? (
          <InlineAlert
            action={
              <Button
                onClick={refetchLatestRuns}
                size="xs"
                variant="outline"
              >
                <RefreshCw aria-hidden="true" className="h-3 w-3" />
                重试
              </Button>
            }
            description="最新任务状态加载失败，请重试。"
            variant="danger"
          />
        ) : null}

        {runDetailsIsError && currentRunId ? (
          <InlineAlert
            action={
              <Button
                onClick={refetchRunDetails}
                size="xs"
                variant="outline"
              >
                <RefreshCw aria-hidden="true" className="h-3 w-3" />
                重试
              </Button>
            }
            description="任务详情同步失败，历史消息仍可正常阅读。"
            variant="warning"
          />
        ) : null}

        {streamNotice ? (
          <InlineAlert description={streamNotice} variant="warning" />
        ) : null}

        {transientUnfinished ? (
          <InlineAlert
            description={
              status === "failed"
                ? "任务执行未完成，已生成的临时内容保留在当前页面，刷新后不承诺恢复。"
                : "任务已取消，已生成的临时内容保留在当前页面，刷新后不承诺恢复。"
            }
            variant="warning"
          />
        ) : null}

        {terminalMessageFailure?.runId === currentRunId ? (
          <InlineAlert
            action={
              <Button
                onClick={retryTerminalReconcile}
                size="xs"
                variant="outline"
              >
                {status === "failed" ? "重试加载失败报告" : "重试加载最终消息"}
              </Button>
            }
            description={
              status === "failed"
                ? terminalMessageFailure.kind === "not_found"
                  ? "任务失败，但未找到对应的权威说明。清空草稿前请重试同步。"
                  : "失败说明同步失败，请重试加载。"
                : terminalMessageFailure.kind === "not_found"
                  ? "任务已完成，但未找到对应的最终回复。清空草稿前请重试同步。"
                  : "任务已完成，但最终回复同步失败，请重试加载。"
            }
            variant="danger"
          />
        ) : null}
      </div>
    );
  }, [
    currentRunId,
    latestRunsIsError,
    refetchLatestRuns,
    refetchRunDetails,
    retryTerminalReconcile,
    runDetailsIsError,
    status,
    streamNotice,
    terminalMessageFailure,
    transientUnfinished,
  ]);

  const footerSlot = useMemo(() => {
    const showFailedCard = status === "failed" && Boolean(run);
    const showCancelledCard = status === "cancelled" && Boolean(run);
    const showActiveRetryWarning =
      !showFailedCard && Boolean(run?.retry_warning?.trim());

    if (!showFailedCard && !showCancelledCard && !showActiveRetryWarning) {
      return null;
    }

    return (
      <div className="space-y-4">
        {showActiveRetryWarning && run?.retry_warning ? (
          <InlineAlert
            aria-label="服务端重试警告"
            description={run.retry_warning.trim()}
            role="note"
            variant="warning"
          />
        ) : null}

        {showFailedCard && run ? (
          <FailedRunCard
            canRetry={isLatestRun}
            commandPending={commandPending}
            onOpenRetry={openRetryDialog}
            run={run}
          />
        ) : null}

        {showCancelledCard ? (
          <section
            aria-label="任务已取消"
            className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border-default bg-subtle/70 px-4 py-3 text-xs text-text-secondary"
          >
            <span className="inline-flex items-center gap-2 font-medium text-text-primary">
              <XCircle
                aria-hidden="true"
                className="h-4 w-4 text-text-tertiary"
              />
              <span>本次任务已取消</span>
            </span>
            {isLatestRun && triggerMessageText ? (
              <Button
                onClick={() => {
                  composerRef.current?.fillDraft(triggerMessageText);
                }}
                size="xs"
                variant="outline"
              >
                <RotateCcw aria-hidden="true" className="h-3 w-3" />
                重新编辑发送
              </Button>
            ) : null}
          </section>
        ) : null}
      </div>
    );
  }, [commandPending, isLatestRun, openRetryDialog, run, status, triggerMessageText]);

  return (
    <div className="flex h-full min-h-0 flex-col overflow-hidden bg-canvas">
      {/* 仅在 5 个生命周期节点更新的屏幕阅读器礼貌播报区，杜绝按流式 Token 刷屏。 */}
      <div aria-atomic="true" aria-live="polite" className="sr-only">
        {liveAnnouncement}
      </div>

      <ChatHeader
        hasActiveRun={isActive}
        onOpenFilesDrawer={handleOpenFilesDrawer}
        session={session}
        sessionId={sessionId}
      />

      <SessionBranchBar
        activeBranchId={activeBranchId}
        branches={branches}
        disabled={isBranchBusy}
        onOpenCreateBranch={handleOpenCreateBranchFromHead}
        onSelectBranch={handleSelectBranch}
        threadId={threadId}
      />

      {/* 中间唯一纵向滚动区：消除嵌套滚动条，消息居中 max-w-[780px]。 */}
      <ChatMessageList
        autoScrollRequest={autoScrollRequest}
        beforeLatestAssistantSlot={progressSlot}
        branchMessageMetaById={branchMessageMetaById}
        currentReasoningDisclosure={reasoningDisclosure}
        currentRunId={currentRunId}
        currentRunModelLabel={currentRunModelLabel}
        currentRunStatus={status}
        error={messagesQuery.isError ? messagesQuery.error : null}
        footerSlot={footerSlot}
        hasMore={Boolean(messagesQuery.hasNextPage)}
        isBranchMutating={isBranchBusy}
        isLatestRun={isLatestRun}
        isLoading={messagesQuery.isPending}
        isLoadingMore={messagesQuery.isFetchingNextPage}
        key={sessionId}
        messages={messages}
        onEditForkMessage={editMessageAndFork}
        onEditResend={handleEditResend}
        onForkFromMessage={handleForkFromMessage}
        onLoadMore={handleLoadMoreMessages}
        onPreviewFile={handlePreviewFile}
        onRetry={handleRetryMessages}
        onRetryRun={
          canRetryFromAssistantMessage
            ? handleRetryFromAssistantMessage
            : undefined
        }
        onSelectBranch={handleSelectBranch}
        sessionFilesById={sessionFilesById}
        sessionId={sessionId}
        suppressReasoningRunId={currentRunHasSteps ? currentRunId : null}
        topAlertSlot={topAlertSlot}
        transientText={transientText}
        transientUnfinished={transientUnfinished}
      />

      <CreateBranchDialog
        onConfirm={handleConfirmCreateBranch}
        onOpenChange={(open) => {
          if (!open) {
            setCreateBranchTarget(null);
          }
        }}
        open={createBranchTarget !== null}
        submitting={isBranchForking}
        targetSequence={createBranchTarget?.sequence ?? null}
      />

      {/* 底部固定吸底区：统一停靠交互卡片（审批/用户输入/计划审阅/改参审批） + 命令反馈 + 一体化输入器。 */}
      <div className="shrink-0 bg-canvas">
        <div className="mx-auto w-full max-w-[780px] px-4 pt-1 pb-3 sm:px-6">
          <SessionInterruptOverlayDock
            onActionableTicketIdsChange={handleActionableTicketIdsChange}
            runId={currentRunId}
            sessionId={sessionId}
            waiting={status === "waiting_for_user_action"}
          />

          <InteractionDockCard
            focusedRunId={focusedDockRunId}
            groups={visibleDockGroups}
            onFocusConsumed={handleDockFocusConsumed}
            onSubmitGroup={handleSubmitDockGroup}
            sessionId={sessionId}
          />

          {commandNotice ? (
            <div className="mb-2">
              <InlineAlert description={commandNotice} variant="info" />
            </div>
          ) : null}

          {commandError ? (
            <div className="mb-2">
              <InlineAlert description={commandError} variant="danger" />
            </div>
          ) : null}

          <SessionComposer
            canSendWithoutDraft={canSendWithoutDraft}
            commandPending={commandPending}
            hasPendingInteractions={hasPendingInteractions}
            hasProjectContext={Boolean(session?.project_id)}
            hasRun={Boolean(run)}
            initialDraft={initialDraft}
            initialPendingUploads={handoffUploads}
            isActive={isActive}
            isWaitingSubagents={isWaitingSubagents}
            knowledgeBaseIds={knowledgeBaseIds}
            modelProfileId={modelProfileId}
            onBlockingUploadsChange={setHasBlockingUploads}
            onCancel={handleCancel}
            onChangeKnowledgeBaseIds={setKnowledgeBaseIds}
            onChangeModelProfileId={setModelProfileId}
            onChangeSelectedFileIds={setSelectedFileIds}
            onChangeSelectedSkillIds={setSelectedSkillIds}
            onPendingUploadsChange={setHandoffUploads}
            onPreviewFile={handlePreviewFile}
            onSubmit={handleSubmit}
            ref={composerRef}
            selectedFileIds={selectedFileIds}
            selectedSkillIds={selectedSkillIds}
            sending={sending}
            sessionId={sessionId}
            status={status}
            sticky={false}
            stopping={stopping}
          />
        </div>
      </div>

      <SessionFilesDrawer
        onFocusRestored={handleDrawerFocusRestored}
        onOpenChange={handleFilesDrawerOpenChange}
        onPreviewFile={handlePreviewFileFromDrawer}
        open={filesDrawerOpen && !previewTarget}
        restoreFocusFileId={drawerRestoreFocusFileId}
        sessionId={sessionId}
      />

      <SubagentDetailDrawer
        onJumpToSubagentInput={handleJumpToSubagentInput}
        onOpenChange={handleSubagentDrawerOpenChange}
        onPreviewFile={handlePreviewFile}
        onSelectSubRun={handleSelectSubagentTask}
        open={Boolean(selectedSubRunId) && !previewTarget}
        parentRunId={currentRunId}
        selectedSubRunId={selectedSubRunId}
        sessionId={sessionId}
        tasks={subagentTasks}
      />

      <FilePreviewDialog
        file={previewTarget}
        onExtractionFailed={handlePreviewExtractionFailed}
        onFileMetadataUpdated={handlePreviewMetadataUpdated}
        onOpenChange={handlePreviewDialogOpenChange}
        open={Boolean(previewTarget)}
        sessionId={sessionId}
      />

      <RetryRunAlertDialog
        commandPending={commandPending}
        onClose={closeRetryDialog}
        onConfirmRetry={handleRetry}
        open={retryOpen && Boolean(run && isLatestRun && status === "failed")}
        retryError={retryError}
        retrying={retrying}
        serverRetryWarning={run?.retry_warning ?? null}
      />
    </div>
  );
}

export function SessionChatPage() {
  const { sessionId } = useParams<{ sessionId: string }>();
  const session = useSession(sessionId);

  if (!sessionId) {
    return null;
  }

  if (session.isError) {
    const notFound = isSessionNotFound(session.error);
    return (
      <div className="flex h-full min-h-0 flex-col items-center justify-center bg-canvas px-4 py-12">
        <div className="w-full max-w-md">
          <EmptyState
            action={
              notFound ? (
                <Button asChild variant="primary">
                  <Link to="/chat">开启新对话</Link>
                </Button>
              ) : (
                <>
                  <Button
                    onClick={() => void session.refetch()}
                    variant="primary"
                  >
                    重新加载
                  </Button>
                  <Button asChild variant="outline">
                    <Link to="/chat">开启新对话</Link>
                  </Button>
                </>
              )
            }
            description={
              notFound
                ? "该对话可能已被删除，或当前账号无权查看此内容。"
                : sessionErrorMessage(session.error)
            }
            icon="chat"
            title={notFound ? "对话不存在或当前无权访问" : "对话加载失败"}
          />
        </div>
      </div>
    );
  }

  return (
    <SessionWorkbench
      key={sessionId}
      session={session.data ?? null}
      sessionId={sessionId}
    />
  );
}
