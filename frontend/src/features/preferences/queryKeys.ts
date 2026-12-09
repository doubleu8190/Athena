import type { MemoryListFilters } from "./model";

export const preferenceKeys = {
  all: ["preferences"] as const,
  memoriesRoot: () => ["preferences", "memories"] as const,
  memories: (filters?: MemoryListFilters) =>
    filters ? (["preferences", "memories", filters] as const) : (["preferences", "memories"] as const),
  profile: () => ["preferences", "profile"] as const,
};
