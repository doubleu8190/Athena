import { createContext, useContext } from "react";

import type { ReasoningRound } from "./model";

const EMPTY_LIVE_REASONING: readonly ReasoningRound[] = [];

export const LiveReasoningContext =
  createContext<readonly ReasoningRound[]>(EMPTY_LIVE_REASONING);

export function useLiveReasoning(): readonly ReasoningRound[] {
  return useContext(LiveReasoningContext);
}
