import { RefreshCw } from "lucide-react";
import { useMemo, useState } from "react";

import { Button, InlineAlert, cn } from "../../shared/ui";
import type { FilePreviewTarget } from "../files/model";
import { ToolStepRow } from "./ExecutionProgressAccordion";
import type { ReasoningRound, RunToolCallSummary } from "./model";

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
  hasToolCalls,
  isLiveActiveRound,
  round,
}: {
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
          {hasToolCalls ? `第 ${round.round_no} 轮思考` : `第 ${round.round_no} 轮`}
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

export interface InterleavedRunTimelineProps {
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
  runId: string;
  sessionId: string;
  toolCalls: readonly RunToolCallSummary[];
}

export function InterleavedRunTimeline({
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
  runId,
  sessionId,
  toolCalls,
}: InterleavedRunTimelineProps) {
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

      {interleavedRounds.map((item) => (
        <div className="space-y-2" key={item.roundNo}>
          {item.reasoning ? (
            <ReasoningRoundBlock
              hasToolCalls={hasToolCalls}
              isLiveActiveRound={Boolean(isActive && item.roundNo === lastRoundNo)}
              round={item.reasoning}
            />
          ) : null}

          {item.toolCalls.length > 0 ? (
            <ol aria-label="工具调用步骤" className="space-y-1.5">
              {item.toolCalls.map((call) => (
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
        </div>
      ))}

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
