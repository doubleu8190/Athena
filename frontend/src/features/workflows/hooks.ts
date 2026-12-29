import { useQuery } from "@tanstack/react-query";

import { listPublishedWorkflows } from "./api";

export const workflowQueryKeys = {
  published: ["workflows", "published"] as const,
};

export function usePublishedWorkflows() {
  return useQuery({
    queryKey: workflowQueryKeys.published,
    queryFn: listPublishedWorkflows,
    staleTime: 60_000,
  });
}
