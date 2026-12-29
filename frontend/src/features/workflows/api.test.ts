import { afterEach, describe, expect, it, vi } from "vitest";

import { listPublishedWorkflows } from "./api";

describe("workflows api", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("listPublishedWorkflows fetches /api/v1/workflows and returns parsed items", async () => {
    const mockResponse = {
      items: [
        {
          id: "grd_1",
          slug: "plan_and_execute",
          name: "计划执行工作流",
          description: "desc",
          active_version_id: "grv_1",
          node_count: 3,
          has_human_task: true,
        },
      ],
    };
    const fetchSpy = vi.spyOn(globalThis, "fetch").mockResolvedValueOnce(
      new Response(JSON.stringify(mockResponse), {
        headers: { "Content-Type": "application/json" },
        status: 200,
      }),
    );

    const result = await listPublishedWorkflows();
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    const requestUrl = String(fetchSpy.mock.calls[0][0]);
    expect(requestUrl.endsWith("/api/v1/workflows")).toBe(true);
    expect(result).toEqual(mockResponse);
  });
});
