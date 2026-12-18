import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen } from "@testing-library/react";
import { memo } from "react";
import { MemoryRouter } from "react-router-dom";
import { describe, expect, it } from "vitest";

import {
  DraftChatProvider,
  useDraftHandoffs,
  useDraftInput,
  useDraftProject,
} from "./DraftChatContext";

describe("草稿上下文订阅隔离", () => {
  it("输入草稿更新不触发项目与提交交接消费者重渲染", () => {
    const renderCounts = { handoffs: 0, input: 0, project: 0 };
    const ProjectProbe = memo(function ProjectProbe() {
      renderCounts.project += 1;
      const { projectId } = useDraftProject();
      return <output aria-label="项目">{projectId ?? "未归属"}</output>;
    });
    const HandoffProbe = memo(function HandoffProbe() {
      renderCounts.handoffs += 1;
      useDraftHandoffs();
      return <output aria-label="交接">稳定</output>;
    });
    const InputProbe = memo(function InputProbe() {
      renderCounts.input += 1;
      const { draft, setDraft } = useDraftInput();
      return (
        <textarea
          aria-label="草稿"
          onChange={(event) => setDraft(event.target.value)}
          value={draft}
        />
      );
    });
    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });

    render(
      <MemoryRouter initialEntries={["/chat"]}>
        <QueryClientProvider client={queryClient}>
          <DraftChatProvider>
            <ProjectProbe />
            <HandoffProbe />
            <InputProbe />
          </DraftChatProvider>
        </QueryClientProvider>
      </MemoryRouter>,
    );

    fireEvent.change(screen.getByLabelText("草稿"), {
      target: { value: "逐字输入草稿" },
    });

    expect(screen.getByLabelText("草稿")).toHaveValue("逐字输入草稿");
    expect(screen.getByLabelText("项目")).toHaveTextContent("未归属");
    expect(renderCounts).toEqual({ handoffs: 1, input: 2, project: 1 });
  });
});
