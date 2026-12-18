import type { ReasoningRound } from "./model";

export interface LiveReasoningSnapshot {
  readonly epoch: number;
  readonly rounds: readonly ReasoningRound[];
  readonly runId: string;
  readonly sessionId: string;
}

type LiveReasoningListener = () => void;

const EMPTY_ROUNDS: readonly ReasoningRound[] = [];
const snapshots = new Map<string, LiveReasoningSnapshot>();
const listeners = new Map<string, Set<LiveReasoningListener>>();

function entryKey(sessionId: string, runId: string): string {
  return `${sessionId}\u0000${runId}`;
}

function notify(key: string): void {
  const entryListeners = listeners.get(key);
  if (!entryListeners) {
    return;
  }
  for (const listener of Array.from(entryListeners)) {
    listener();
  }
}

export function subscribeLiveReasoning(
  sessionId: string,
  runId: string | null,
  listener: LiveReasoningListener,
): () => void {
  if (!runId) {
    return () => {};
  }
  const key = entryKey(sessionId, runId);
  let entryListeners = listeners.get(key);
  if (!entryListeners) {
    entryListeners = new Set();
    listeners.set(key, entryListeners);
  }
  entryListeners.add(listener);
  return () => {
    entryListeners.delete(listener);
    if (entryListeners.size === 0) {
      listeners.delete(key);
    }
  };
}

export function getLiveReasoningRounds(
  sessionId: string,
  runId: string | null,
): readonly ReasoningRound[] {
  if (!runId) {
    return EMPTY_ROUNDS;
  }
  return snapshots.get(entryKey(sessionId, runId))?.rounds ?? EMPTY_ROUNDS;
}

export function appendLiveReasoningDeltas(
  sessionId: string,
  runId: string,
  epoch: number,
  batch: ReadonlyMap<number, string>,
): void {
  if (batch.size === 0) {
    return;
  }
  const key = entryKey(sessionId, runId);
  const previous = snapshots.get(key);
  const rounds = new Map<number, string>();
  if (previous && previous.epoch === epoch) {
    for (const round of previous.rounds) {
      rounds.set(round.round_no, round.text);
    }
  }
  for (const [roundNo, text] of batch) {
    rounds.set(roundNo, (rounds.get(roundNo) ?? "") + text);
  }
  snapshots.set(key, {
    epoch,
    rounds: Array.from(rounds, ([round_no, text]) => ({ round_no, text })),
    runId,
    sessionId,
  });
  notify(key);
}

export function clearLiveReasoning(sessionId: string, runId: string): void {
  const key = entryKey(sessionId, runId);
  if (!snapshots.has(key)) {
    return;
  }
  snapshots.delete(key);
  notify(key);
}

export function filterSavedLiveReasoning(
  sessionId: string,
  runId: string,
  savedRounds: ReadonlySet<number>,
): void {
  const key = entryKey(sessionId, runId);
  const previous = snapshots.get(key);
  if (!previous) {
    return;
  }
  const filtered = previous.rounds.filter(
    (round) => !savedRounds.has(round.round_no),
  );
  if (filtered.length === previous.rounds.length) {
    return;
  }
  snapshots.set(key, {
    ...previous,
    rounds: filtered.length === 0 ? EMPTY_ROUNDS : filtered,
  });
  notify(key);
}
