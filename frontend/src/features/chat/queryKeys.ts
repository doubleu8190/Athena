export const chatKeys = {
  all: ["chat"] as const,
  latestRun: (sessionId: string, branchId?: string | null) =>
    branchId
      ? (["chat", "runs", sessionId, "latest", branchId] as const)
      : (["chat", "runs", sessionId, "latest"] as const),
  messages: (sessionId: string, branchId?: string | null) =>
    branchId
      ? (["chat", "messages", sessionId, branchId] as const)
      : (["chat", "messages", sessionId] as const),
  reasoning: (sessionId: string, runId: string) =>
    ["chat", "reasoning", sessionId, runId] as const,
  runHistory: (sessionId: string) => ["chat", "runs", sessionId, "history"] as const,
  run: (sessionId: string, runId: string) =>
    ["chat", "runs", sessionId, "detail", runId] as const,
  runs: (sessionId: string) => ["chat", "runs", sessionId] as const,
  threadBranches: (sessionId: string) =>
    ["chat", "branches", sessionId] as const,
  threadBranchMessages: (sessionId: string, branchId: string) =>
    ["chat", "branch-messages", sessionId, branchId] as const,
  threadBranchMessagesPrefix: (sessionId: string) =>
    ["chat", "branch-messages", sessionId] as const,
  toolCall: (sessionId: string, runId: string, callId: string) =>
    ["chat", "runs", sessionId, "tools", runId, "detail", callId] as const,
  toolCalls: (sessionId: string, runId: string) =>
    ["chat", "runs", sessionId, "tools", runId] as const,
};

