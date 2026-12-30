import { RefreshCw } from "lucide-react";
import { useMemo, useState, type ReactNode } from "react";

import { Button, InlineAlert, cn } from "../../shared/ui";
import type { FilePreviewTarget } from "../files/model";
import type { ReasoningRound, RunToolCallSummary } from "./model";
import { ToolStepRow } from "./ToolStepRow";

export interface InterleavedRound {
  reasoning?: ReasoningRound;
  roundNo: number;
  toolCalls: RunToolCallSummary[];
}

const LONG_REASONING_THRESHOLD = 240;

/**
 * 将按轮次保存的思考文本与工具调用摘要合并为严格按 round_no 升序排列的交错时间线。
 */
export function buildInterleavedRounds(
  reasoningRounds: readonly ReasoningRound[],
  toolCalls: readonly RunToolCallSummary[],
): InterleavedRound[] {
  const reasoningByRound = new Map<number, ReasoningRound>();
  for (const round of reasoningRounds) {
    reasoningByRound.set(round.round_no, round);
  }

  const toolsByRound = new Map<number, RunToolCallSummary[]>();
  for (const call of toolCalls) {
    const roundNo = call.round_no && call.round_no > 0 ? call.round_no : 1;
    const list = toolsByRound.get(roundNo);
    if (list) {
      list.push(call);
    } else {
      toolsByRound.set(roundNo, [call]);
    }
  }

  const roundNumbers = new Set<number>([
    ...reasoningByRound.keys(),
    ...toolsByRound.keys(),
  ]);

  return Array.from(roundNumbers)
    .sort((left, right) => left - right)
    .map((roundNo) => {
      const calls = toolsByRound.get(roundNo) ?? [];
      return {
        reasoning: reasoningByRound.get(roundNo),
        roundNo,
        toolCalls: [...calls].sort((left, right) => left.ordinal - right.ordinal),
      };
    });
}

function ReasoningRoundBlock({
  displayRoundNo,
  hasToolCalls,
  isLiveActiveRound,
  round,
}: {
  displayRoundNo: number;
  hasToolCalls: boolean;
  isLiveActiveRound: boolean;
  round: ReasoningRound;
}) {
  const [expanded, setExpanded] = useState(false);
  const canClamp =
    hasToolCalls && !isLiveActiveRound && round.text.length > LONG_REASONING_THRESHOLD;

  return (
    <div className="space-y-1">
      <div className="flex items-center justify-between gap-2">
        <p className="text-xs font-medium text-text-secondary">
          {hasToolCalls ? `第 ${displayRoundNo} 轮思考` : `第 ${displayRoundNo} 轮`}
        </p>
        {canClamp ? (
          <button
            className="text-[11px] font-medium text-brand hover:underline focus-visible:outline-2 focus-visible:outline-ring-focus"
            onClick={() => setExpanded((value) => !value)}
            type="button"
          >
            {expanded ? "收起" : "展开全文"}
          </button>
        ) : null}
      </div>
      <p
        className={cn(
          "whitespace-pre-wrap break-words text-sm text-text-secondary",
          canClamp && !expanded && "line-clamp-3",
        )}
      >
        {round.text}
      </p>
    </div>
  );
}

export interface InterleavedRunTimelineCoreProps {
  approvalDisplayNames?: ReadonlyMap<string, string>;
  hasNextReasoningPage?: boolean;
  hasNextToolCallsPage?: boolean;
  isActive?: boolean;
  isFetchingNextToolCallsPage?: boolean;
  isFetchingReasoning?: boolean;
  isReasoningError?: boolean;
  isReasoningPending?: boolean;
  isToolCallsError?: boolean;
  onFetchNextReasoningPage?: () => void;
  onFetchNextToolCallsPage?: () => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  onRefetchReasoning?: () => void;
  onRefetchToolCalls?: () => void;
  reasoningRounds: readonly ReasoningRound[];
  renderRoundExtension?: (round: InterleavedRound) => ReactNode;
  renderTrailingExtension?: () => ReactNode;
  runId: string;
  sessionId: string;
  toolCallFilter?: (call: RunToolCallSummary) => boolean;
  toolCalls: readonly RunToolCallSummary[];
}

export function InterleavedRunTimelineCore({
  approvalDisplayNames,
  hasNextReasoningPage = false,
  hasNextToolCallsPage = false,
  isActive = false,
  isFetchingNextToolCallsPage = false,
  isFetchingReasoning = false,
  isReasoningError = false,
  isReasoningPending = false,
  isToolCallsError = false,
  onFetchNextReasoningPage,
  onFetchNextToolCallsPage,
  onPreviewFile,
  onRefetchReasoning,
  onRefetchToolCalls,
  reasoningRounds,
  renderRoundExtension,
  renderTrailingExtension,
  runId,
  sessionId,
  toolCallFilter,
  toolCalls,
}: InterleavedRunTimelineCoreProps) {
  const interleavedRounds = useMemo(
    () => buildInterleavedRounds(reasoningRounds, toolCalls),
    [reasoningRounds, toolCalls],
  );
  const hasToolCalls = toolCalls.length > 0;
  const lastRoundNo = interleavedRounds.at(-1)?.roundNo ?? null;

  return (
    <div className="space-y-3">
      {isToolCallsError ? (
        <InlineAlert
          action={
            onRefetchToolCalls ? (
              <Button onClick={onRefetchToolCalls} size="xs" variant="outline">
                <RefreshCw aria-hidden="true" className="h-3 w-3" />
                重试
              </Button>
            ) : undefined
          }
          description="执行步骤加载失败，请重试。"
          variant="danger"
        />
      ) : null}

      {interleavedRounds.map((item, index) => {
        const visibleToolCalls = toolCallFilter
          ? item.toolCalls.filter(toolCallFilter)
          : item.toolCalls;
        const roundExtension = renderRoundExtension?.(item) ?? null;
        if (!item.reasoning && visibleToolCalls.length === 0 && !roundExtension) {
          return null;
        }
        return (
          <div className="space-y-2" key={item.roundNo}>
            {item.reasoning ? (
              <ReasoningRoundBlock
                displayRoundNo={index + 1}
                hasToolCalls={hasToolCalls || Boolean(roundExtension)}
                isLiveActiveRound={Boolean(isActive && item.roundNo === lastRoundNo)}
                round={item.reasoning}
              />
            ) : null}

            {visibleToolCalls.length > 0 ? (
              <ol aria-label="工具调用步骤" className="space-y-1.5">
                {visibleToolCalls.map((call) => (
                  <ToolStepRow
                    approvalDisplayName={approvalDisplayNames?.get(call.id)}
                    call={call}
                    key={call.id}
                    onPreviewFile={onPreviewFile}
                    runId={runId}
                    sessionId={sessionId}
                  />
                ))}
              </ol>
            ) : null}

            {roundExtension}
          </div>
        );
      })}

      {renderTrailingExtension?.()}

      {!isActive &&
      !isReasoningPending &&
      !isReasoningError &&
      !isToolCallsError &&
      interleavedRounds.length === 0 &&
      !renderTrailingExtension ? (
        <p className="text-xs text-text-secondary">暂无思考过程或执行步骤。</p>
      ) : null}

      {isReasoningPending && reasoningRounds.length === 0 && !isReasoningError ? (
        <p className="text-xs text-text-secondary">正在加载思考过程…</p>
      ) : null}

      {isReasoningError && onRefetchReasoning ? (
        <Button onClick={onRefetchReasoning} size="xs" variant="outline">
          重试加载思考过程
        </Button>
      ) : null}

      {hasNextReasoningPage && onFetchNextReasoningPage ? (
        <Button
          disabled={isFetchingReasoning}
          onClick={onFetchNextReasoningPage}
          size="xs"
          variant="outline"
        >
          加载更多轮次
        </Button>
      ) : null}

      {hasNextToolCallsPage && onFetchNextToolCallsPage ? (
        <Button
          className="w-full"
          disabled={isFetchingNextToolCallsPage}
          onClick={onFetchNextToolCallsPage}
          size="xs"
          variant="ghost"
        >
          {isFetchingNextToolCallsPage ? "正在加载更多步骤…" : "加载更多步骤"}
        </Button>
      ) : null}
    </div>
  );
}
