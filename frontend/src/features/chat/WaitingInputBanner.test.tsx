import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import type { PendingSubagentInput } from "./model";
import { parseSnapshotPayload } from "./sseParsers";
import { WaitingInputBanner } from "./WaitingInputBanner";

function makeInput(overrides: Partial<PendingSubagentInput> = {}): PendingSubagentInput {
  return {
    allow_multiple: false,
    created_at: "2026-12-22T00:00:00Z",
    input_request_id: "inpreq_1",
    options: ["Q1", "Q2", "Q3"],
    question_message_id: "msg_q_1",
    question_text: "请选择分析周期",
    sub_run_id: "sub_1",
    subagent_name: "分析助手",
    subagent_slug: "analyst",
    task_index: 1,
    task_summary: "分析部门数据",
    ...overrides,
  };
}

describe("parsePendingSubagentInput via parseSnapshotPayload", () => {
  it("正确解析 options 与 allow_multiple 并在缺省时回退默认值", () => {
    const parsed = parseSnapshotPayload({
      assistant_message_id: null,
      event_sequence: 1,
      events: [],
      events_after_sequence: null,
      events_complete: true,
      messages: [],
      messages_before_sequence: null,
      messages_complete: true,
      pending_subagent_inputs: [
        {
          allow_multiple: true,
          created_at: "2026-12-22T00:00:00Z",
          input_request_id: "inpreq_1",
          options: ["A", "  ", "B"],
          question_message_id: "msg_q_1",
          question_text: "请选择",
          sub_run_id: "sub_1",
          subagent_name: "分析助手",
          subagent_slug: "analyst",
          task_index: 1,
          task_summary: "摘要",
        },
        {
          created_at: "2026-12-22T00:00:01Z",
          input_request_id: "inpreq_2",
          question_message_id: "msg_q_2",
          question_text: "纯文本问题",
          sub_run_id: "sub_2",
          subagent_name: "检索助手",
          subagent_slug: "searcher",
          task_index: 2,
          task_summary: "检索",
        },
      ],
      response_message_id: null,
      status: "waiting_for_subagents",
    });

    expect(parsed?.pending_subagent_inputs?.[0]).toMatchObject({
      allow_multiple: true,
      options: ["A", "B"],
    });
    expect(parsed?.pending_subagent_inputs?.[1]).toMatchObject({
      allow_multiple: false,
      options: [],
    });
  });
});

describe("WaitingInputBanner 快捷选项交互", () => {
  it("单选模式点击选项直接调用 onSubmitSubagentAnswer", () => {
    const onSubmit = vi.fn();
    const input = makeInput({ allow_multiple: false, options: ["Q1", "Q2"] });

    render(
      <WaitingInputBanner
        activeSubagentInput={input}
        isWaitingMainInput={false}
        mainQuestionText={null}
        onSelectSubagentInput={vi.fn()}
        onSubmitSubagentAnswer={onSubmit}
        pendingSubagentInputs={[input]}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "Q2" }));
    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit).toHaveBeenCalledWith("Q2");
    expect(screen.getByText("也可直接在下方输入框输入其他内容。")).toBeInTheDocument();
  });

  it("多选模式空选禁用确认按钮、勾选多项按原序提交、切换子任务清空已选态", () => {
    const onSubmit = vi.fn();
    const input1 = makeInput({
      allow_multiple: true,
      input_request_id: "inpreq_1",
      options: ["Q1", "Q2", "Q3"],
      sub_run_id: "sub_1",
      task_index: 1,
    });
    const input2 = makeInput({
      allow_multiple: true,
      input_request_id: "inpreq_2",
      options: ["Q1", "Q2", "Q3"],
      sub_run_id: "sub_2",
      subagent_name: "审计助手",
      task_index: 2,
    });

    const { rerender } = render(
      <WaitingInputBanner
        activeSubagentInput={input1}
        isWaitingMainInput={false}
        mainQuestionText={null}
        onSelectSubagentInput={vi.fn()}
        onSubmitSubagentAnswer={onSubmit}
        pendingSubagentInputs={[input1, input2]}
      />,
    );

    const confirmBtn = screen.getByRole("button", { name: "确认提交（已选 0 项）" });
    expect(confirmBtn).toBeDisabled();

    fireEvent.click(screen.getByRole("button", { name: "Q3" }));
    fireEvent.click(screen.getByRole("button", { name: "Q1" }));
    const readyBtn = screen.getByRole("button", { name: "确认提交（已选 2 项）" });
    expect(readyBtn).toBeEnabled();

    fireEvent.click(readyBtn);
    expect(onSubmit).toHaveBeenCalledWith("Q1、Q3");

    rerender(
      <WaitingInputBanner
        activeSubagentInput={input2}
        isWaitingMainInput={false}
        mainQuestionText={null}
        onSelectSubagentInput={vi.fn()}
        onSubmitSubagentAnswer={onSubmit}
        pendingSubagentInputs={[input1, input2]}
      />,
    );

    expect(screen.getByRole("button", { name: "确认提交（已选 0 项）" })).toBeDisabled();
  });
});
