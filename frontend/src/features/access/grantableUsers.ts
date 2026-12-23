import { useQuery } from "@tanstack/react-query";

import { apiJson } from "../../shared/api/client";

export interface GrantableUser {
  id: string;
  display_name: string | null;
  email: string;
  employee_no: string | null;
  department_names: string[];
}

export interface GrantableUserListResponse {
  items: GrantableUser[];
}

export function fetchGrantableUsers(
  query: string,
  limit = 20,
): Promise<GrantableUserListResponse> {
  const params = new URLSearchParams();
  const trimmed = query.trim();
  if (trimmed) {
    params.set("q", trimmed);
  }
  params.set("limit", String(limit));
  return apiJson<GrantableUserListResponse>(
    `/admin/access/grantable-users?${params.toString()}`,
    { method: "GET" },
  );
}

export function useGrantableUsers(query: string, enabled: boolean) {
  return useQuery({
    enabled,
    queryFn: () => fetchGrantableUsers(query, 20),
    queryKey: ["admin", "access", "grantable-users", query.trim()],
    staleTime: 30_000,
  });
}
