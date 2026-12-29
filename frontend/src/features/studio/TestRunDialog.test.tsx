import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { TestRunDialog } from "./TestRunDialog";
import {
  createStudioTestRun,
  publishStudioDraft,
  saveStudioDraft,
} from "./api";
import type { GraphSpec } from "./types";

vi.mock("./api", () => ({
  saveStudioDraft: vi.fn(),
  publishStudioDraft: vi.fn(),
  createStudioTestRun: vi.fn(),
}));

const SPEC: GraphSpec = {
  schema_version: 1,
  slug: "demo_flow",
  name: "Demo",
  entry_node: "a",
  nodes: [{ id: "a", type: "llm_node" }],
  edges: [{ id: "e1", from: "a", to: "__end__", kind: "STATIC" }],
};

describe("TestRunDialog", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("validates custom JSON input format", async () => {
    render(
      <TestRunDialog
        activeVersionId="ver_1"
        catalog={undefined}
        draftSpec={SPEC}
        graphId="grd_1"
        onClose={vi.fn()}
        onRunCreated={vi.fn()}
        readOnly={false}
        versions={[{ id: "ver_1", version_no: 1, status: "PUBLISHED", created_at: "" } as never]}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "自定义 JSON" }));
    fireEvent.change(screen.getByRole("textbox"), { target: { value: "[1,2,3]" } });
    fireEvent.click(screen.getByRole("button", { name: "开始试运行" }));

    expect(await screen.findByText("自定义 JSON 必须是对象")).toBeInTheDocument();
    expect(createStudioTestRun).not.toHaveBeenCalled();
  });

  it("reuses newly published version_id when retrying after test run failure", async () => {
    vi.mocked(saveStudioDraft).mockResolvedValue({
      valid: true,
      diagnostics: [],
    } as never);
    vi.mocked(publishStudioDraft).mockResolvedValue({
      version_id: "ver_pub_new",
      diagnostics: [],
    } as never);
    vi.mocked(createStudioTestRun)
      .mockRejectedValueOnce(new Error("test run failed"))
      .mockResolvedValueOnce({ run_id: "run_1", session_id: "sess_1" } as never);

    const onRunCreated = vi.fn();
    const onClose = vi.fn();

    render(
      <TestRunDialog
        activeVersionId={null}
        catalog={undefined}
        draftSpec={SPEC}
        graphId="grd_1"
        onClose={onClose}
        onRunCreated={onRunCreated}
        readOnly={false}
        versions={[]}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "发布并试运行" }));
    expect(await screen.findByText("test run failed")).toBeInTheDocument();
    expect(publishStudioDraft).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "开始试运行" }));
    await waitFor(() => {
      expect(onRunCreated).toHaveBeenCalledWith({
        run_id: "run_1",
        session_id: "sess_1",
      });
    });
    expect(publishStudioDraft).toHaveBeenCalledTimes(1);
    expect(createStudioTestRun).toHaveBeenLastCalledWith(
      "grd_1",
      expect.objectContaining({ version_id: "ver_pub_new" }),
    );
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("submits the selected version and model from shared Select controls", async () => {
    const user = userEvent.setup();
    vi.mocked(createStudioTestRun).mockResolvedValue({
      run_id: "run_1",
      session_id: "sess_1",
    } as never);
    const onRunCreated = vi.fn();

    render(
      <TestRunDialog
        activeVersionId="ver_1"
        catalog={
          {
            nodes: [],
            reducers: [],
            channel_types: [],
            published_graphs: [],
            model_profiles: [
              { id: "model_a", name: "主模型", model: "atlas-main" },
              { id: "model_b", name: "备用模型", model: "atlas-lite" },
            ],
          }
        }
        draftSpec={SPEC}
        graphId="grd_1"
        onClose={vi.fn()}
        onRunCreated={onRunCreated}
        readOnly={false}
        versions={[
          { id: "ver_1", version_no: 1, status: "PUBLISHED", created_at: "" },
          { id: "ver_2", version_no: 2, status: "PUBLISHED", created_at: "" },
        ] as never}
      />,
    );

    const versionSelect = screen.getByRole("combobox", { name: "运行版本" });
    expect(versionSelect).toHaveTextContent("v1");
    await user.click(versionSelect);
    await user.click(screen.getByRole("option", { name: "v2" }));

    const modelSelect = screen.getByRole("combobox", { name: "运行模型" });
    expect(modelSelect).toHaveTextContent("主模型 (atlas-main)");
    await user.click(modelSelect);
    await user.click(
      screen.getByRole("option", { name: "备用模型 (atlas-lite)" }),
    );

    fireEvent.click(screen.getByRole("button", { name: "开始试运行" }));

    await waitFor(() => {
      expect(createStudioTestRun).toHaveBeenCalledWith("grd_1", {
        version_id: "ver_2",
        model_profile_id: "model_b",
        input: { message: "请执行当前工作流并给出结论。" },
      });
    });
  });
});
