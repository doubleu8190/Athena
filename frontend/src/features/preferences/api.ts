import { apiDelete, apiGet, apiPatch, apiPost, apiPut } from "../../shared/api/client";
import type {
  CreateUserMemoryInput,
  MemoryListFilters,
  UpdateUserMemoryInput,
  UpdateUserWorkProfileInput,
  UserMemory,
  UserMemoryListResponse,
  UserWorkProfile,
} from "./model";

export function getUserPreferences(): Promise<UserWorkProfile> {
  return apiGet("/api/v1/me/preferences");
}

export function updateUserPreferences(
  input: UpdateUserWorkProfileInput,
): Promise<UserWorkProfile> {
  return apiPut("/api/v1/me/preferences", { body: input });
}

export function listUserMemories(
  filters?: MemoryListFilters,
): Promise<UserMemoryListResponse> {
  const query: {
    scope?: string;
    project_id?: string;
    category?: string;
    pinned?: boolean;
    q?: string;
    page?: number;
    page_size?: number;
  } = {};
  if (filters?.scope && filters.scope !== "all") {
    query.scope = filters.scope;
  }
  if (filters?.projectId) {
    query.project_id = filters.projectId;
  }
  if (filters?.category && filters.category !== "all") {
    query.category = filters.category;
  }
  if (filters?.pinnedOnly) {
    query.pinned = true;
  }
  if (filters?.q && filters.q.trim()) {
    query.q = filters.q.trim();
  }
  if (filters?.page && filters.page > 1) {
    query.page = filters.page;
  }
  if (filters?.pageSize) {
    query.page_size = filters.pageSize;
  }

  const hasQuery = Object.keys(query).length > 0;
  return apiGet("/api/v1/me/memories", hasQuery ? { params: { query } } : undefined);
}

export function createUserMemory(
  input: CreateUserMemoryInput,
): Promise<UserMemory> {
  return apiPost("/api/v1/me/memories", { body: input });
}

export function updateUserMemory(
  memoryId: string,
  input: UpdateUserMemoryInput,
): Promise<UserMemory> {
  return apiPatch("/api/v1/me/memories/{memory_id}", {
    body: input,
    params: { path: { memory_id: memoryId } },
  });
}

export function deleteUserMemory(memoryId: string): Promise<void> {
  return apiDelete("/api/v1/me/memories/{memory_id}", {
    params: { path: { memory_id: memoryId } },
  });
}
