import { useCallback, useSyncExternalStore } from "react";

import { getLiveReasoningRounds, subscribeLiveReasoning } from "./liveReasoningStore";
import type { ReasoningRound } from "./model";

export function useLiveReasoning(
  sessionId: string,
  runId: string | null,
): readonly ReasoningRound[] {
  const subscribe = useCallback(
    (listener: () => void) =>
      subscribeLiveReasoning(sessionId, runId, listener),
    [runId, sessionId],
  );
  const getSnapshot = useCallback(
    () => getLiveReasoningRounds(sessionId, runId),
    [runId, sessionId],
  );
  return useSyncExternalStore(subscribe, getSnapshot, getSnapshot);
}
