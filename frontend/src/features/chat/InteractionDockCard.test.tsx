import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";

import {
  InteractionDockCard,
  SKIP_USER_INPUT_TEXT,
  type InteractionDockGroup,
} from "./InteractionDockCard";
import type { RunPendingInteraction } from "./model";

function makeApprovalInteraction(
  overrides: Partial<NonNullable<RunPendingInteraction["approval_payload"]>> = {},
): RunPendingInteraction {
  const callId = overrides.call_id ?? "call-1";
  const fnName = overrides.function_name ?? "send_notice";
  return {
    id: callId,
    type: "tool_approval",
    protocol_tool_call_id: null,
    tool_name: fnName,
    input_payload: null,
    approval_payload: {
      approval_requested_at: "2026-12-24T12:00:00Z",
      approval_summary: "向研发部发送版本发布通知",
      batch_message_id: "msg-batch-1",
      call_id: callId,
      display_name: "发送通知",
      formatted_arguments: [
        { key: "target", label: "接收方", value: "研发部" },
      ],
      function_name: fnName,
      hidden_argument_count: 0,
      ordinal: 1,
      safe_sandbox_projection: null,
      safe_skill_projection: null,
      tool_kind: "mcp",
      ...overrides,
    },
  };
}

function makeInputInteraction(
  overrides: Partial<NonNullable<RunPendingInteraction["input_payload"]>> = {},
): RunPendingInteraction {
  const inputId = overrides.input_request_id ?? "input-1";
  return {
    id: inputId,
    type: "user_input",
    protocol_tool_call_id: null,
    tool_name: "request_user_input",
    approval_payload: null,
    input_payload: {
      allow_multiple: false,
      created_at: "2026-12-24T12:00:00Z",
      input_request_id: inputId,
      options: ["方案 A", "方案 B"],
      question_message_id: "msg-q-1",
      question_text: "请选择输出格式",
      ...overrides,
    },
  };
}

describe("InteractionDockCard 统一停靠交互卡片", () => {
  it("单项工具审批先选后提交，并支持数字键 1-2 与 Enter 快捷键", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeApprovalInteraction()],
      runId: "run-1",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    const submitButton = screen.getByRole("button", { name: "提交" });
    expect(submitButton).toBeDisabled();

    // 键盘按 1 选中「确认执行」，尚未提交
    await user.keyboard("1");
    expect(onSubmitGroup).not.toHaveBeenCalled();
    expect(submitButton).toBeEnabled();

    // 键盘按 Enter 提交
    await user.keyboard("{Enter}");
    expect(onSubmitGroup).toHaveBeenCalledTimes(1);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [
        {
          call_id: "call-1",
          decision: "approve",
          expected_script_sha256: null,
        },
      ],
      [],
    );
  });

  it("技能脚本 can_approve=false 时禁用选项 1（含数字键 1），仅允许拒绝执行", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [
        makeApprovalInteraction({
          call_id: "call-skill",
          display_name: "执行技能脚本",
          function_name: "skill_execute",
          safe_skill_projection: {
            can_approve: false,
            call_id: "call-skill",
            hidden_parameter_count: 0,
            input_files: [],
            parameter_summary: [],
            purpose: "清洗财务报表",
            script_label: "clean.py",
            skill_id: "skill-1",
            skill_name: "财务报表清洗",
            skill_version_id: "skill-version-1",
            skill_version_label: "1.0.0",
            unavailable_reason: "技能版本已下线，请拒绝本次调用。",
          },
        }),
      ],
      runId: "run-skill",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    const approveOption = screen.getByRole("button", {
      name: /确认执行（安全投影缺失，不可批准）/,
    });
    expect(approveOption).toBeDisabled();

    // 按数字键 1 不应生效
    await user.keyboard("1");
    const submitButton = screen.getByRole("button", { name: "提交" });
    expect(submitButton).toBeDisabled();

    // 选择拒绝后可提交
    await user.click(screen.getByRole("button", { name: /拒绝执行/ }));
    await user.click(submitButton);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [
        {
          call_id: "call-skill",
          decision: "reject",
          expected_script_sha256: null,
        },
      ],
      [],
    );
  });

  it("沙盒脚本批准时回传 expected_script_sha256", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [
        makeApprovalInteraction({
          call_id: "call-sandbox",
          display_name: "沙盒执行脚本",
          function_name: "sandbox_execute",
          safe_sandbox_projection: {
            can_approve: true,
            char_count: 12,
            input_file_ids: [],
            line_count: 1,
            purpose: "验证沙盒审批签名",
            runtime: "python",
            script: "print('ok')",
            script_sha256: "abc123sha256",
            timeout_seconds: 30,
          },
        }),
      ],
      runId: "run-sandbox",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    await user.click(screen.getByRole("button", { name: /确认执行/ }));
    await user.click(screen.getByRole("button", { name: "提交" }));
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [
        {
          call_id: "call-sandbox",
          decision: "approve",
          expected_script_sha256: "abc123sha256",
        },
      ],
      [],
    );
  });

  it("用户输入支持单选、其他自由输入（不触发数字快捷键）与跳过", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeInputInteraction()],
      runId: "run-input",
      sourceKind: "main",
      submitting: false,
    };

    const { rerender } = render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    // 自由输入「方案 1」不应触发数字键 1 选择「方案 A」
    const otherInput = screen.getByPlaceholderText("其他（请输入你的回答）");
    await user.click(otherInput);
    await user.type(otherInput, "方案 1");
    expect(
      screen.getByRole("button", { name: /方案 A/ }),
    ).toHaveAttribute("aria-pressed", "false");

    await user.click(screen.getByRole("button", { name: "提交" }));
    expect(onSubmitGroup).toHaveBeenLastCalledWith(
      group,
      [],
      [{ input_request_id: "input-1", text: "方案 1" }],
    );

    // 点击「跳过」发送默认跳过文案
    onSubmitGroup.mockClear();
    rerender(
      <InteractionDockCard
        groups={[
          {
            ...group,
            interactions: [makeInputInteraction({ input_request_id: "input-2" })],
          },
        ]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );
    await user.click(screen.getByRole("button", { name: "跳过" }));
    expect(onSubmitGroup).toHaveBeenCalledWith(
      expect.objectContaining({ runId: "run-input" }),
      [],
      [
        {
          input_request_id: "input-2",
          text: SKIP_USER_INPUT_TEXT,
        },
      ],
    );
  });

  it("多选用户输入按选项顺序拼接回答", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [
        makeInputInteraction({
          allow_multiple: true,
          options: ["Word", "PDF", "Excel"],
        }),
      ],
      runId: "run-multi",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    await user.click(screen.getByRole("button", { name: /Excel/ }));
    await user.click(screen.getByRole("button", { name: /Word/ }));
    await user.click(screen.getByRole("button", { name: "提交" }));

    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [],
      [{ input_request_id: "input-1", text: "Word、Excel" }],
    );
  });

  it("自由输入忽略输入法组合态与 Shift、Alt 组合回车，仅在普通 Enter 提交", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeInputInteraction()],
      runId: "run-ime",
      sourceKind: "main",
      submitting: false,
    };
    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );
    const otherInput = screen.getByPlaceholderText("其他（请输入你的回答）");
    await user.click(otherInput);
    await user.type(otherInput, "复核口径");

    fireEvent.keyDown(otherInput, { isComposing: true, key: "Enter" });
    fireEvent.keyDown(otherInput, { key: "Enter", keyCode: 229 });
    fireEvent.keyDown(otherInput, { key: "Enter", shiftKey: true });
    fireEvent.keyDown(otherInput, { key: "Enter", altKey: true });
    expect(onSubmitGroup).not.toHaveBeenCalled();
    expect(otherInput).toHaveValue("复核口径");

    await user.keyboard("{Enter}");
    expect(onSubmitGroup).toHaveBeenCalledTimes(1);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [],
      [{ input_request_id: "input-1", text: "复核口径" }],
    );
  });

  it("同一 Run 混合挂起支持单卡分页步进并在最后一项一次性提交", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeApprovalInteraction(), makeInputInteraction()],
      runId: "run-mixed",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    expect(screen.getByText("1 / 2")).toBeInTheDocument();
    expect(screen.getByText("本批次已完成 0 / 2")).toBeInTheDocument();

    // 第 1 项选择批准后主按钮变为「下一项」
    await user.click(screen.getByRole("button", { name: /确认执行/ }));
    expect(screen.getByText("本批次已完成 1 / 2")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "下一项" }));

    // 自动进入第 2 项用户输入
    expect(screen.getByText("2 / 2")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /方案 B/ }));
    expect(screen.getByText("本批次已完成 2 / 2")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "提交" }));
    expect(onSubmitGroup).toHaveBeenCalledTimes(1);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [
        {
          call_id: "call-1",
          decision: "approve",
          expected_script_sha256: null,
        },
      ],
      [{ input_request_id: "input-1", text: "方案 B" }],
    );
  });

  it("多子智能体并发挂起可分页切换并各自独立提交，且支持 Esc 折叠", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const groupA: InteractionDockGroup = {
      error: null,
      interactions: [makeApprovalInteraction({ call_id: "sub-a-call" })],
      runId: "sub-run-a",
      sourceKind: "subagent",
      subagentName: "法务助手",
      subagentTaskSummary: "审查合同",
      submitting: false,
      taskIndex: 1,
    };
    const groupB: InteractionDockGroup = {
      error: null,
      interactions: [makeInputInteraction({ input_request_id: "sub-b-input" })],
      runId: "sub-run-b",
      sourceKind: "subagent",
      subagentName: "财务助手",
      subagentTaskSummary: "核对预算",
      submitting: false,
      taskIndex: 2,
    };

    render(
      <InteractionDockCard
        groups={[groupA, groupB]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    const region = screen.getByRole("region", { name: "待处理交互" });
    expect(within(region).getByText("来自：#1 法务助手")).toBeInTheDocument();

    // 切换至第 2 项子智能体 B 并单独提交
    await user.click(screen.getByRole("button", { name: "下一项切换" }));
    expect(within(region).getByText("来自：#2 财务助手")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /方案 A/ }));
    await user.click(screen.getByRole("button", { name: "提交" }));

    expect(onSubmitGroup).toHaveBeenCalledTimes(1);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      groupB,
      [],
      [{ input_request_id: "sub-b-input", text: "方案 A" }],
    );

    // Esc 折叠，点击折叠条重新展开
    await user.keyboard("{Escape}");
    expect(screen.getByRole("button", { expanded: false })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { expanded: false }));
    expect(screen.getByRole("button", { name: "收起待处理卡片" })).toBeInTheDocument();
  });

  it("焦点位于跳过按钮时 Enter 执行跳过，不抢占为提交已输入内容", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeInputInteraction()],
      runId: "run-skip-enter",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    const otherInput = screen.getByPlaceholderText("其他（请输入你的回答）");
    await user.click(otherInput);
    await user.type(otherInput, "先输入一段回答");
    expect(screen.getByRole("button", { name: "提交" })).toBeEnabled();

    const skip = screen.getByRole("button", { name: "跳过" });
    skip.focus();
    await user.keyboard("{Enter}");

    expect(onSubmitGroup).toHaveBeenCalledTimes(1);
    expect(onSubmitGroup).toHaveBeenCalledWith(
      group,
      [],
      [
        {
          input_request_id: "input-1",
          text: SKIP_USER_INPUT_TEXT,
        },
      ],
    );
  });

  it("焦点位于收起按钮时 Enter 仅折叠卡片，不提交已完成的审批", async () => {
    const user = userEvent.setup();
    const onSubmitGroup = vi.fn();
    const group: InteractionDockGroup = {
      error: null,
      interactions: [makeApprovalInteraction()],
      runId: "run-collapse-enter",
      sourceKind: "main",
      submitting: false,
    };

    render(
      <InteractionDockCard
        groups={[group]}
        onSubmitGroup={onSubmitGroup}
        sessionId="session-1"
      />,
    );

    await user.click(screen.getByRole("button", { name: /确认执行/ }));
    expect(screen.getByRole("button", { name: "提交" })).toBeEnabled();
    const collapse = screen.getByRole("button", { name: "收起待处理卡片" });
    collapse.focus();
    await user.keyboard("{Enter}");

    expect(screen.getByRole("button", { expanded: false })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "提交" })).not.toBeInTheDocument();
    expect(onSubmitGroup).not.toHaveBeenCalled();
  });
});
