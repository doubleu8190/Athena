import { apiJson } from "../../shared/api/client";
import type { PublishedWorkflowListResponse } from "./types";

export function listPublishedWorkflows(): Promise<PublishedWorkflowListResponse> {
  return apiJson<PublishedWorkflowListResponse>("/workflows");
}
