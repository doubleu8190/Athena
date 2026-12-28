import {
  measureElement,
  observeElementRect,
  type Rect,
} from "@tanstack/react-virtual";
import { ArrowDown, RefreshCw } from "lucide-react";
import {
  memo,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";

import { copyTextToClipboard } from "../../shared/lib/clipboard";
import {
  Button,
  EmptyState,
  InlineAlert,
  Skeleton,
  toast,
} from "../../shared/ui";
import type { FilePreviewTarget, SessionFile } from "../files/model";
import { ChatMessageRow, TransientMessageRow } from "./ChatMessageRow";
import { useChatMessageVirtualizer } from "./chatMessageVirtualizer";
import type { ReasoningDisclosure } from "./ReasoningAccordion";
import {
  isSkillTool,
  messageText,
  type ConversationMessage,
  type RunStatus,
} from "./model";
import type { BranchMessageMeta } from "./useSessionBranches";

const FOLLOW_LATEST_THRESHOLD_PX = 48;
const MESSAGE_ESTIMATE_PX = 160;
const VIRTUAL_ROW_GAP_PX = 24;
const VIRTUALIZER_FALLBACK_RECT: Rect = { height: 600, width: 780 };

type ChatVirtualRow =
  | { kind: "message"; message: ConversationMessage }
  | { kind: "progress" };

function messageHasRenderableParts(message: ConversationMessage): boolean {
  return (
    message.parts.length === 0 ||
    message.parts.some((part) => part.type !== "tool_call")
  );
}

const observeVirtualizerRect: typeof observeElementRect = (
  instance,
  callback,
) => {
  return observeElementRect(instance, (rect) => {
    callback(
      rect.height > 0
        ? rect
        : { ...rect, height: VIRTUALIZER_FALLBACK_RECT.height },
    );
  });
};

const measureVirtualRow: typeof measureElement = (element, entry, instance) => {
  const measured = measureElement(element, entry, instance);
  return measured > 0 ? measured : MESSAGE_ESTIMATE_PX;
};

export interface ChatAutoScrollRequest {
  afterSequence?: number;
  key: string;
  messageId?: string;
  text?: string;
}

function scrollNodeToLatest(node: HTMLElement) {
  node.scrollTop = node.scrollHeight;
}

function nodeIsNearLatest(node: HTMLElement): boolean {
  const distanceFromLatest =
    node.scrollHeight - node.scrollTop - node.clientHeight;
  return distanceFromLatest <= FOLLOW_LATEST_THRESHOLD_PX;
}

function findAutoScrollTargetMessage(
  messages: ConversationMessage[],
  request: ChatAutoScrollRequest,
): ConversationMessage | null {
  if (request.messageId) {
    return (
      messages.find((message) => message.id === request.messageId) ?? null
    );
  }
  const afterSequence = request.afterSequence;
  if (afterSequence === undefined) {
    return null;
  }
  const expectedText = request.text?.trim() ?? "";
  if (!expectedText) {
    return null;
  }
  return (
    messages.find(
      (message) =>
        message.role === "user" &&
        message.sequence > afterSequence &&
        messageText(message).trim() === expectedText,
    ) ?? null
  );
}

function revealElementIfNeeded(
  element: HTMLElement | null,
  scrollContainer: HTMLElement,
) {
  if (!element || typeof element.scrollIntoView !== "function") {
    return;
  }
  const elementRect = element.getBoundingClientRect();
  const containerRect = scrollContainer.getBoundingClientRect();
  const viewportHeight =
    window.innerHeight || document.documentElement.clientHeight;
  const visibleTop = Math.max(elementRect.top, containerRect.top, 0);
  const visibleBottom = Math.min(
    elementRect.bottom,
    containerRect.bottom,
    viewportHeight,
  );
  const visibleHeight = Math.max(0, visibleBottom - visibleTop);
  const minimumVisibleHeight = Math.max(
    1,
    Math.min(elementRect.height, 64),
  );
  if (visibleHeight < minimumVisibleHeight) {
    // 只有用户主动发送后的目标定位或「回到底部」才允许调整外层位置；
    // nearest 避免强制居中，也不会抢占输入框焦点。
    element.scrollIntoView({
      block: "nearest",
      inline: "nearest",
    });
  }
}

export interface ChatMessageListProps {
  autoScrollRequest: ChatAutoScrollRequest | null;
  /** 置于最新一轮助手回复上方的消息内折叠进度条插槽。 */
  beforeLatestAssistantSlot?: ReactNode;
  branchMessageMetaById?: ReadonlyMap<string, BranchMessageMeta>;
  currentReasoningDisclosure?: ReasoningDisclosure;
  suppressReasoningRunId?: string | null;
  currentRunId?: string | null;
  currentRunModelLabel?: string | null;
  currentRunStatus?: RunStatus | null;
  error: unknown;
  /** 置于消息流底部的业务交互卡片插槽（审批卡片、失败卡片、取消说明等）。 */
  footerSlot?: ReactNode;
  hasMore: boolean;
  isBranchMutating?: boolean;
  isLatestRun?: boolean;
  isLoading: boolean;
  isLoadingMore: boolean;
  messages: ConversationMessage[];
  onEditForkMessage?: (messageId: string, editedText: string) => Promise<boolean>;
  onEditResend?: (text: string) => void;
  onForkFromMessage?: (target: { checkpointId: string; sequence: number }) => void;
  onLoadMore: () => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  onRetry: () => void;
  onRetryRun?: () => void;
  onSelectBranch?: (branchId: string) => void;
  sessionFilesById?: ReadonlyMap<string, SessionFile>;
  sessionId: string;
  topAlertSlot?: ReactNode;
  transientText: string;
  transientUnfinished: boolean;
}

/**
 * 沉浸式唯一纵向消息滚动区：
 * - 内容水平居中在 max-w-[780px] 阅读列宽内，消除嵌套盒模型与双滚动条；
 * - 智能跟底（<= 48px 阈值）：用户主动上滑浏览历史时暂停跟底，底部居中浮现丸状「回到底部」按钮；
 * - 全量记忆化消息行，确保流式输出与输入区击键对历史消息保持零重渲染隔离。
 */
export const ChatMessageList = memo(function ChatMessageList({
  autoScrollRequest,
  beforeLatestAssistantSlot = null,
  branchMessageMetaById,
  currentReasoningDisclosure,
  suppressReasoningRunId = null,
  currentRunId = null,
  currentRunModelLabel = null,
  currentRunStatus = null,
  error,
  footerSlot = null,
  hasMore,
  isBranchMutating = false,
  isLatestRun = false,
  isLoading,
  isLoadingMore,
  messages,
  onEditForkMessage,
  onEditResend,
  onForkFromMessage,
  onLoadMore,
  onPreviewFile,
  onRetry,
  onRetryRun,
  onSelectBranch,
  sessionFilesById,
  sessionId,
  topAlertSlot = null,
  transientText,
  transientUnfinished,
}: ChatMessageListProps) {
  const scrollContainerRef = useRef<HTMLElement | null>(null);
  const contentWrapperRef = useRef<HTMLDivElement | null>(null);
  const virtualListRef = useRef<HTMLDivElement | null>(null);
  // 按消息 ID 登记已挂载 DOM 节点，避免为每条历史消息创建内联 ref 回调破坏 React.memo。
  const rowNodesRef = useRef(new Map<string, HTMLElement>());
  const transientNodeRef = useRef<HTMLElement | null>(null);
  const hasInitializedScrollRef = useRef(false);
  const followingLatestRef = useRef(true);
  const handledAutoScrollRequestRef = useRef<string | null>(null);
  const scrollFrameRef = useRef<number | null>(null);
  const [followingLatest, setFollowingLatest] = useState(true);
  const [scrollMargin, setScrollMargin] = useState(0);
  const showingSkeleton = isLoading && !transientText;
  const autoScrollTargetMessage = autoScrollRequest
    ? findAutoScrollTargetMessage(messages, autoScrollRequest)
    : null;
  const isEmptyConversation =
    !error &&
    messages.length === 0 &&
    !transientText &&
    !beforeLatestAssistantSlot &&
    !footerSlot;

  const cancelScheduledScroll = useCallback(() => {
    if (
      scrollFrameRef.current !== null &&
      typeof window !== "undefined" &&
      typeof window.cancelAnimationFrame === "function"
    ) {
      window.cancelAnimationFrame(scrollFrameRef.current);
    }
    scrollFrameRef.current = null;
  }, []);

  // 将内容变更与 ResizeObserver 触发的跟底滚动合并至单一动画帧，避免高频流式 chunk 反复同步回流。
  const scheduleScrollToLatest = useCallback(() => {
    if (
      typeof window === "undefined" ||
      typeof window.requestAnimationFrame !== "function"
    ) {
      // 无 requestAnimationFrame 的测试或受限环境优雅降级为同步滚动。
      const node = scrollContainerRef.current;
      if (
        node &&
        hasInitializedScrollRef.current &&
        followingLatestRef.current
      ) {
        scrollNodeToLatest(node);
      }
      return;
    }
    if (scrollFrameRef.current !== null) {
      return;
    }
    scrollFrameRef.current = window.requestAnimationFrame(() => {
      scrollFrameRef.current = null;
      const node = scrollContainerRef.current;
      if (
        !node ||
        !hasInitializedScrollRef.current ||
        !followingLatestRef.current
      ) {
        return;
      }
      scrollNodeToLatest(node);
    });
  }, []);

  useEffect(() => cancelScheduledScroll, [cancelScheduledScroll]);

  const handleRowNodeChange = useCallback(
    (messageId: string, node: HTMLElement | null) => {
      if (node) {
        rowNodesRef.current.set(messageId, node);
      } else {
        rowNodesRef.current.delete(messageId);
      }
    },
    [],
  );

  const handleCopyText = useCallback((text: string) => {
    void copyTextToClipboard(text).then((ok) => {
      if (ok) {
        toast.success("已复制到剪贴板");
      } else {
        toast.error("当前环境无法自动复制，请手动选中复制");
      }
    });
  }, []);

  // 仅当历史消息数组引用变化时重算技能工具调用 ID 集合，保持 ChatMessageRow props 稳定。
  const skillToolCallIds = useMemo(() => {
    const ids = new Set<string>();
    messages.forEach((message) => {
      message.parts.forEach((part) => {
        if (part.type === "tool_call" && isSkillTool(part.name)) {
          ids.add(part.tool_call_id);
        }
      });
    });
    return ids;
  }, [messages]);

  // 定位当前 Run 的第一条可见助手消息，将消息内折叠进度条精准挂载在其上方。
  const progressAnchorIndex = useMemo(() => {
    if (!beforeLatestAssistantSlot || !currentRunId) {
      return -1;
    }
    return messages.findIndex(
      (message) =>
        message.role === "assistant" &&
        message.run_id === currentRunId &&
        message.parts.some((part) => part.type !== "tool_call"),
    );
  }, [beforeLatestAssistantSlot, currentRunId, messages]);

  // 仅在最近一轮失败/已取消 Run 的最后一条可见助手消息上展示「重新执行」快捷操作。
  const retryableAssistantMessageId = useMemo(() => {
    if (
      !isLatestRun ||
      !currentRunId ||
      (currentRunStatus !== "failed" && currentRunStatus !== "cancelled")
    ) {
      return null;
    }
    for (let index = messages.length - 1; index >= 0; index -= 1) {
      const candidate = messages[index];
      if (
        candidate.role === "assistant" &&
        candidate.run_id === currentRunId &&
        candidate.parts.some((part) => part.type !== "tool_call")
      ) {
        return candidate.id;
      }
    }
    return null;
  }, [currentRunId, currentRunStatus, isLatestRun, messages]);

  const virtualRows = useMemo<ChatVirtualRow[]>(() => {
    const rows: ChatVirtualRow[] = [];
    messages.forEach((message, messageIndex) => {
      if (messageIndex === progressAnchorIndex) {
        rows.push({ kind: "progress" });
      }
      if (messageHasRenderableParts(message)) {
        rows.push({ kind: "message", message });
      }
    });
    if (beforeLatestAssistantSlot && progressAnchorIndex === -1) {
      rows.push({ kind: "progress" });
    }
    return rows;
  }, [beforeLatestAssistantSlot, messages, progressAnchorIndex]);

  const virtualRowIndexByMessageId = useMemo(() => {
    const indexes = new Map<string, number>();
    virtualRows.forEach((row, index) => {
      if (row.kind === "message") {
        indexes.set(row.message.id, index);
      }
    });
    return indexes;
  }, [virtualRows]);

  const getVirtualRowKey = useCallback(
    (index: number): string => {
      const row = virtualRows[index];
      return row?.kind === "message" ? row.message.id : "progress";
    },
    [virtualRows],
  );

  const getScrollElement = useCallback(
    () => scrollContainerRef.current,
    [],
  );

  const rowVirtualizer = useChatMessageVirtualizer({
    count: showingSkeleton ? 0 : virtualRows.length,
    estimateSize: () => MESSAGE_ESTIMATE_PX,
    gap: VIRTUAL_ROW_GAP_PX,
    getItemKey: getVirtualRowKey,
    getScrollElement,
    initialRect: VIRTUALIZER_FALLBACK_RECT,
    measureElement: measureVirtualRow,
    observeElementRect: observeVirtualizerRect,
    overscan: 4,
    scrollMargin,
  });

  const virtualItems = rowVirtualizer.getVirtualItems();
  const virtualTotalHeight = Math.max(
    0,
    rowVirtualizer.getTotalSize() - scrollMargin,
  );

  const updateScrollMargin = useCallback(() => {
    const scrollNode = scrollContainerRef.current;
    const listNode = virtualListRef.current;
    if (!scrollNode || !listNode) {
      return;
    }
    const scrollRect = scrollNode.getBoundingClientRect();
    if (scrollRect.width === 0 && scrollRect.height === 0) {
      return;
    }
    const listRect = listNode.getBoundingClientRect();
    const nextMargin = Math.max(
      0,
      listRect.top - scrollRect.top + scrollNode.scrollTop,
    );
    setScrollMargin((current) =>
      Math.abs(current - nextMargin) < 1 ? current : nextMargin,
    );
  }, []);

  useLayoutEffect(() => {
    updateScrollMargin();
  }, [
    error,
    hasMore,
    isEmptyConversation,
    showingSkeleton,
    topAlertSlot,
    updateScrollMargin,
    virtualRows.length,
  ]);

  useLayoutEffect(() => {
    const node = scrollContainerRef.current;
    if (!node || showingSkeleton || hasInitializedScrollRef.current) {
      return;
    }
    // 首次载入默认落在当前会话最新消息，且只滚动消息容器本身。
    hasInitializedScrollRef.current = true;
    followingLatestRef.current = true;
    setFollowingLatest(true);
    scrollNodeToLatest(node);
  }, [showingSkeleton]);

  useLayoutEffect(() => {
    const node = scrollContainerRef.current;
    if (
      !node ||
      !autoScrollRequest ||
      handledAutoScrollRequestRef.current === autoScrollRequest.key ||
      !autoScrollTargetMessage
    ) {
      return;
    }
    // HTTP 成功只登记目标消息；必须等目标用户消息真实进入列表后再定位，
    // 避免异步持久化或 SSE 顺序尚未到达时滚到旧末尾并误判成功。
    cancelScheduledScroll();
    handledAutoScrollRequestRef.current = autoScrollRequest.key;
    followingLatestRef.current = true;
    setFollowingLatest(true);
    scrollNodeToLatest(node);
    const targetNode =
      rowNodesRef.current.get(autoScrollTargetMessage.id) ?? null;
    if (targetNode) {
      revealElementIfNeeded(targetNode, node);
    } else {
      const targetIndex = virtualRowIndexByMessageId.get(
        autoScrollTargetMessage.id,
      );
      if (targetIndex !== undefined) {
        rowVirtualizer.scrollToIndex(targetIndex, { align: "center" });
      }
    }
  }, [
    autoScrollRequest,
    autoScrollTargetMessage,
    cancelScheduledScroll,
    rowVirtualizer,
    virtualRowIndexByMessageId,
  ]);

  useLayoutEffect(() => {
    const node = scrollContainerRef.current;
    if (
      !node ||
      !hasInitializedScrollRef.current ||
      !followingLatestRef.current
    ) {
      return;
    }
    // 流式文本、新消息、执行进度条或底部审批/失败卡片挂载更新时，仅在跟底态下按帧合并滚至底部。
    scheduleScrollToLatest();
  }, [
    beforeLatestAssistantSlot,
    footerSlot,
    messages,
    scheduleScrollToLatest,
    transientText,
  ]);

  useEffect(() => {
    const contentNode = contentWrapperRef.current;
    if (
      showingSkeleton ||
      !contentNode ||
      typeof ResizeObserver === "undefined"
    ) {
      return;
    }
    // 跟底态下监听消息内容容器的实际高度变化（如进度条内部异步拉取步骤或审批卡片展开参数），
    // 与上方布局副作用共用同一 rAF 帧，且严格遵守 followingLatestRef 守卫。
    const observer = new ResizeObserver(() => {
      updateScrollMargin();
      const scrollNode = scrollContainerRef.current;
      if (
        !scrollNode ||
        !hasInitializedScrollRef.current ||
        !followingLatestRef.current
      ) {
        return;
      }
      scheduleScrollToLatest();
    });
    observer.observe(contentNode);
    return () => observer.disconnect();
  }, [scheduleScrollToLatest, showingSkeleton, updateScrollMargin]);

  useEffect(() => {
    const handleResize = () => {
      const node = scrollContainerRef.current;
      if (!node) {
        return;
      }
      if (followingLatestRef.current) {
        scheduleScrollToLatest();
        return;
      }
      const nextFollowingLatest = nodeIsNearLatest(node);
      followingLatestRef.current = nextFollowingLatest;
      setFollowingLatest(nextFollowingLatest);
    };
    window.addEventListener("resize", handleResize);
    return () => window.removeEventListener("resize", handleResize);
  }, [scheduleScrollToLatest]);

  if (showingSkeleton) {
    return (
      <div className="min-h-0 flex-1 overflow-y-auto">
        <div
          className="mx-auto flex w-full max-w-[780px] flex-col gap-5 px-4 py-8 sm:px-6"
          role="status"
        >
          <span className="sr-only">正在加载消息历史…</span>
          <div className="ml-auto w-2/3 max-w-sm space-y-2">
            <Skeleton className="h-12 w-full rounded-2xl" />
          </div>
          <div className="w-full space-y-2.5">
            <div className="flex items-center gap-2">
              <Skeleton className="h-6 w-6 rounded-md" />
              <Skeleton className="h-4 w-20" />
            </div>
            <Skeleton className="ml-8 h-4 w-5/6" />
            <Skeleton className="ml-8 h-4 w-3/4" />
            <Skeleton className="ml-8 h-4 w-2/3" />
          </div>
        </div>
      </div>
    );
  }

  const showJumpToBottom =
    !followingLatest &&
    (messages.length > 0 || Boolean(transientText) || Boolean(footerSlot));

  const handleLoadMore = () => {
    // 更早消息由浏览器原生滚动锚定保持当前位置；同时退出跟底并取消挂起帧，避免加载完毕后被强行拉到底部。
    cancelScheduledScroll();
    followingLatestRef.current = false;
    setFollowingLatest(false);
    onLoadMore();
  };

  const handleScroll = () => {
    const node = scrollContainerRef.current;
    if (!node) {
      return;
    }
    const nextFollowingLatest = nodeIsNearLatest(node);
    if (!nextFollowingLatest) {
      cancelScheduledScroll();
    }
    if (nextFollowingLatest === followingLatestRef.current) {
      return;
    }
    followingLatestRef.current = nextFollowingLatest;
    setFollowingLatest(nextFollowingLatest);
  };

  const handleJumpToBottom = () => {
    const node = scrollContainerRef.current;
    cancelScheduledScroll();
    followingLatestRef.current = true;
    setFollowingLatest(true);
    if (node) {
      scrollNodeToLatest(node);
      const lastMessage = messages[messages.length - 1];
      const latestNode = transientText
        ? transientNodeRef.current
        : lastMessage
          ? (rowNodesRef.current.get(lastMessage.id) ?? null)
          : null;
      revealElementIfNeeded(latestNode, node);
    }
  };

  return (
    <div
      className="relative flex min-h-0 flex-1 flex-col overflow-hidden"
      style={{ overflowAnchor: "none" }}
    >
      <section
        aria-label="消息历史"
        className="min-h-0 flex-1 overflow-y-auto focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-ring-focus"
        onScroll={handleScroll}
        ref={scrollContainerRef}
        style={{ overflowAnchor: "auto" }}
        tabIndex={0}
      >
        <div
          className="mx-auto flex w-full max-w-[780px] flex-col gap-5 px-4 py-6 sm:px-6"
          ref={contentWrapperRef}
        >
          {topAlertSlot}

          {hasMore ? (
            <div className="flex justify-center">
              <Button
                disabled={isLoadingMore}
                onClick={handleLoadMore}
                size="xs"
                variant="outline"
              >
                {isLoadingMore ? "正在加载更早消息…" : "加载更早消息"}
              </Button>
            </div>
          ) : null}

          {error ? (
            <InlineAlert
              action={
                <Button onClick={onRetry} size="xs" variant="outline">
                  <RefreshCw aria-hidden="true" className="h-3 w-3" />
                  重试
                </Button>
              }
              description="消息历史加载失败，请重试。"
              variant="danger"
            />
          ) : null}

          {isEmptyConversation ? (
            <div className="py-10">
              <EmptyState
                compact
                description="在下方输入您的问题，Athena 将结合企业知识库与可用工具为您处理。"
                icon="chat"
                title="开始这段对话"
              />
            </div>
          ) : (
            <div className="flex flex-col gap-6">
              {virtualRows.length > 0 ? (
                <div
                  className="relative w-full"
                  ref={virtualListRef}
                  style={{ height: `${virtualTotalHeight}px` }}
                >
                  {virtualItems.map((virtualRow) => {
                    const row = virtualRows[virtualRow.index];
                    if (!row) {
                      return null;
                    }
                    return (
                      <div
                        className="absolute top-0 left-0 w-full"
                        data-index={virtualRow.index}
                        key={virtualRow.key}
                        ref={rowVirtualizer.measureElement}
                        style={{
                          transform: `translateY(${virtualRow.start - scrollMargin}px)`,
                        }}
                      >
                        {row.kind === "progress" ? (
                          beforeLatestAssistantSlot
                        ) : (
                          <ChatMessageRow
                            canRetryMessage={
                              row.message.id === retryableAssistantMessageId
                            }
                            checkpointId={
                              branchMessageMetaById?.get(row.message.id)?.checkpointId ?? null
                            }
                            hasBranchMeta={Boolean(
                              branchMessageMetaById?.has(row.message.id),
                            )}
                            isBranchMutating={isBranchMutating}
                            message={row.message}
                            modelLabel={
                              row.message.role === "assistant" &&
                              currentRunId &&
                              row.message.run_id === currentRunId
                                ? currentRunModelLabel
                                : null
                            }
                            reasoningDisclosure={
                              row.message.has_reasoning &&
                              row.message.run_id === currentRunId
                                ? currentReasoningDisclosure
                                : undefined
                            }
                            onCopyText={handleCopyText}
                            onEditForkMessage={onEditForkMessage}
                            onEditResend={onEditResend}
                            onForkFromMessage={onForkFromMessage}
                            onNodeChange={handleRowNodeChange}
                            onPreviewFile={onPreviewFile}
                            onRetryRun={onRetryRun}
                            onSelectBranch={onSelectBranch}
                            sessionFilesById={sessionFilesById}
                            sessionId={sessionId}
                            siblingBranches={
                              branchMessageMetaById?.get(row.message.id)?.siblingBranches
                            }
                            skillToolCallIds={skillToolCallIds}
                            suppressReasoning={Boolean(
                              suppressReasoningRunId &&
                                row.message.run_id === suppressReasoningRunId,
                            )}
                          />
                        )}
                      </div>
                    );
                  })}
                </div>
              ) : null}

              {transientText ? (
                <TransientMessageRow
                  modelLabel={currentRunModelLabel}
                  ref={transientNodeRef}
                  text={transientText}
                  unfinished={transientUnfinished}
                />
              ) : null}
            </div>
          )}

          {footerSlot}
        </div>
      </section>

      {showJumpToBottom ? (
        <button
          className="absolute bottom-4 left-1/2 z-10 inline-flex -translate-x-1/2 items-center gap-1.5 rounded-full border border-border-default bg-canvas/95 px-3.5 py-1.5 text-xs font-medium text-text-primary shadow-md backdrop-blur-xs transition-colors hover:border-brand-border hover:bg-brand-subtle hover:text-brand focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
          data-compact-control="true"
          onClick={handleJumpToBottom}
          type="button"
        >
          <ArrowDown aria-hidden="true" className="h-3.5 w-3.5" />
          <span>回到底部</span>
        </button>
      ) : null}
    </div>
  );
});

export function findQuestionText(
  messages: ConversationMessage[],
  questionMessageId: string,
): string | null {
  const question = messages.find((message) => message.id === questionMessageId);
  if (!question) {
    return null;
  }
  const text = messageText(question).trim();
  return text || null;
}
