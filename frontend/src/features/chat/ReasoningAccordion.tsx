import { useInfiniteQuery, type InfiniteData, type QueryKey } from "@tanstack/react-query";
import { ChevronRight } from "lucide-react";
import { memo, useId, useMemo, useState } from "react";

import type { ApiSchemas } from "../../shared/api/client";
import type { FilePreviewTarget } from "../files/model";
import { listRunReasoning } from "./api";
import { useRunToolCalls } from "./hooks";
import { InterleavedRunTimelineCore } from "./InterleavedRunTimelineCore";
import type { ReasoningRound } from "./model";
import { chatKeys } from "./queryKeys";

export interface ReasoningDisclosure {
  open: boolean | undefined;
  setOpen: (open: boolean) => void;
}

interface ReasoningAccordionProps {
  disclosure?: ReasoningDisclosure;
  hasReasoning?: boolean;
  liveRounds?: readonly ReasoningRound[];
  onPreviewFile?: (target: FilePreviewTarget) => void;
  runId: string;
  sessionId: string;
  showLive?: boolean;
  hasAnswerText?: boolean;
}

type ReasoningPage = ApiSchemas["ReasoningPage"];

const EMPTY_ROUNDS: readonly ReasoningRound[] = [];

export const ReasoningAccordion = memo(function ReasoningAccordion({
  disclosure,
  hasReasoning,
  liveRounds = EMPTY_ROUNDS,
  onPreviewFile,
  runId,
  sessionId,
  showLive = false,
  hasAnswerText = false,
}: ReasoningAccordionProps) {
  const [manualOpen, setManualOpen] = useState<boolean>();
  const panelId = useId();
  const provisionalRounds = showLive ? liveRounds : EMPTY_ROUNDS;
  const defaultOpen = showLive && !hasAnswerText && provisionalRounds.length > 0;
  const open = (disclosure ? disclosure.open : manualOpen) ?? defaultOpen;
  const query = useInfiniteQuery<ReasoningPage, Error, InfiniteData<ReasoningPage>, QueryKey, number>({
    enabled: Boolean(hasReasoning && (open || showLive)),
    getNextPageParam: (page) => page.next_after_round ?? undefined,
    initialPageParam: 0,
    queryFn: ({ pageParam }) => listRunReasoning(sessionId, runId, pageParam),
    queryKey: chatKeys.reasoning(sessionId, runId),
  });
  const callsQuery = useRunToolCalls(sessionId, runId, Boolean(open));

  const mergedRounds = useMemo(() => {
    const rounds = new Map(provisionalRounds.map((round) => [round.round_no, round]));
    for (const page of query.data?.pages ?? []) {
      for (const round of page.items) rounds.set(round.round_no, round);
    }
    return Array.from(rounds.values()).sort((a, b) => a.round_no - b.round_no);
  }, [provisionalRounds, query.data?.pages]);

  const toolCalls = useMemo(() => {
    const flattened = (callsQuery.data?.pages ?? []).flatMap((page) => page.items);
    return Array.from(new Map(flattened.map((item) => [item.ordinal, item])).values())
      .sort((left, right) => left.ordinal - right.ordinal);
  }, [callsQuery.data?.pages]);

  if (!hasReasoning && mergedRounds.length === 0) return null;

  return (
    <div className="mb-2 rounded-lg border border-border-subtle bg-subtle/50 text-sm">
      <button
        aria-controls={panelId}
        aria-expanded={open}
        className="flex w-full items-center gap-1.5 rounded-lg px-3 py-2 text-left text-text-secondary hover:text-text-primary focus-visible:outline-2 focus-visible:outline-ring-focus"
        onClick={() => (disclosure?.setOpen ?? setManualOpen)(!open)}
        type="button"
      >
        <ChevronRight aria-hidden="true" className={open ? "h-4 w-4 rotate-90" : "h-4 w-4"} />
        思考过程
      </button>
      <div className="px-3 pb-3" hidden={!open} id={panelId}>
        {open ? (
          <InterleavedRunTimelineCore
            hasNextReasoningPage={Boolean(query.hasNextPage)}
            hasNextToolCallsPage={Boolean(callsQuery.hasNextPage)}
            isActive={showLive}
            isFetchingNextToolCallsPage={callsQuery.isFetchingNextPage}
            isFetchingReasoning={query.isFetching}
            isReasoningError={query.isError}
            isReasoningPending={Boolean(hasReasoning && query.isPending)}
            isToolCallsError={callsQuery.isError}
            onFetchNextReasoningPage={() => void query.fetchNextPage()}
            onFetchNextToolCallsPage={() => void callsQuery.fetchNextPage()}
            onPreviewFile={onPreviewFile}
            onRefetchReasoning={() => void query.refetch()}
            onRefetchToolCalls={() => void callsQuery.refetch()}
            reasoningRounds={mergedRounds}
            runId={runId}
            sessionId={sessionId}
            toolCalls={toolCalls}
          />
        ) : null}
      </div>
    </div>
  );
});
