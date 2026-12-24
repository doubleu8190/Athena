import { useMemo } from "react";

import type { FilePreviewTarget } from "../files/model";
import {
  buildInterleavedRounds,
  InterleavedRunTimelineCore,
  type InterleavedRound,
} from "./InterleavedRunTimelineCore";
import type {
  ReasoningRound,
  RunToolCallSummary,
  SubagentTaskSummary,
} from "./model";
import { SubagentTaskGroup } from "./SubagentTaskGroup";

export { buildInterleavedRounds, type InterleavedRound };

const EMPTY_SUBAGENT_TASKS: readonly SubagentTaskSummary[] = [];

export function isDispatchSubagentsCall(call: RunToolCallSummary): boolean {
  return (
    call.function_name === "dispatch_subagents" ||
    call.tool_id === "builtin_dispatch_subagents"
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
  onJumpToSubagentInput?: (subRunId: string) => void;
  onPreviewFile?: (target: FilePreviewTarget) => void;
  onRefetchReasoning?: () => void;
  onRefetchToolCalls?: () => void;
  onSelectSubagentTask?: (subRunId: string) => void;
  reasoningRounds: readonly ReasoningRound[];
  runId: string;
  selectedSubRunId?: string | null;
  sessionId: string;
  subagentTasks?: readonly SubagentTaskSummary[];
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
  onJumpToSubagentInput,
  onPreviewFile,
  onRefetchReasoning,
  onRefetchToolCalls,
  onSelectSubagentTask,
  reasoningRounds,
  runId,
  selectedSubRunId = null,
  sessionId,
  subagentTasks = EMPTY_SUBAGENT_TASKS,
  toolCalls,
}: InterleavedRunTimelineProps) {
  const { matchedProtocolCallIds, tasksByRound, unmatchedTasks } = useMemo(() => {
    const roundByProtocolCallId = new Map<string, number>();
    for (const call of toolCalls) {
      if (isDispatchSubagentsCall(call) && call.protocol_tool_call_id) {
        const roundNo = call.round_no && call.round_no > 0 ? call.round_no : 1;
        roundByProtocolCallId.set(call.protocol_tool_call_id, roundNo);
      }
    }

    const byRound = new Map<number, SubagentTaskSummary[]>();
    const matchedIds = new Set<string>();
    const unmatched: SubagentTaskSummary[] = [];

    for (const task of subagentTasks) {
      const parentCallId = task.parent_protocol_tool_call_id;
      const roundNo = parentCallId
        ? roundByProtocolCallId.get(parentCallId)
        : undefined;
      if (roundNo !== undefined) {
        matchedIds.add(parentCallId);
        const list = byRound.get(roundNo);
        if (list) {
          list.push(task);
        } else {
          byRound.set(roundNo, [task]);
        }
      } else {
        unmatched.push(task);
      }
    }

    return {
      matchedProtocolCallIds: matchedIds,
      tasksByRound: byRound,
      unmatchedTasks: unmatched,
    };
  }, [subagentTasks, toolCalls]);

  return (
    <InterleavedRunTimelineCore
      approvalDisplayNames={approvalDisplayNames}
      hasNextReasoningPage={hasNextReasoningPage}
      hasNextToolCallsPage={hasNextToolCallsPage}
      isActive={isActive}
      isFetchingNextToolCallsPage={isFetchingNextToolCallsPage}
      isFetchingReasoning={isFetchingReasoning}
      isReasoningError={isReasoningError}
      isReasoningPending={isReasoningPending}
      isToolCallsError={isToolCallsError}
      onFetchNextReasoningPage={onFetchNextReasoningPage}
      onFetchNextToolCallsPage={onFetchNextToolCallsPage}
      onPreviewFile={onPreviewFile}
      onRefetchReasoning={onRefetchReasoning}
      onRefetchToolCalls={onRefetchToolCalls}
      reasoningRounds={reasoningRounds}
      renderRoundExtension={(round) => {
        const roundTasks = tasksByRound.get(round.roundNo);
        if (!roundTasks || roundTasks.length === 0) {
          return null;
        }
        return (
          <SubagentTaskGroup
            onJumpToSubagentInput={onJumpToSubagentInput}
            onSelectSubagentTask={onSelectSubagentTask}
            selectedSubRunId={selectedSubRunId}
            tasks={roundTasks}
          />
        );
      }}
      renderTrailingExtension={() =>
        unmatchedTasks.length > 0 ? (
          <SubagentTaskGroup
            onJumpToSubagentInput={onJumpToSubagentInput}
            onSelectSubagentTask={onSelectSubagentTask}
            selectedSubRunId={selectedSubRunId}
            tasks={unmatchedTasks}
          />
        ) : null
      }
      runId={runId}
      sessionId={sessionId}
      toolCallFilter={(call) =>
        !(
          isDispatchSubagentsCall(call) &&
          matchedProtocolCallIds.has(call.protocol_tool_call_id)
        )
      }
      toolCalls={toolCalls}
    />
  );
}
