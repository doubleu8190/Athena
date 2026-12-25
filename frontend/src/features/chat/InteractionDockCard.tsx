import {
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  CornerDownLeft,
  HelpCircle,
  ShieldCheck,
} from "lucide-react";
import {
  memo,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
} from "react";

import { Badge, Button, InlineAlert, cn } from "../../shared/ui";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import {
  isSandboxTool,
  isSkillTool,
  resolveToolDisplayName,
  type RunPendingInteraction,
  type ToolApprovalDecisionItem,
  type UserInputAnswerItem,
} from "./model";
import { SafeSandboxCodePreview } from "./SafeSandboxCodePreview";
import { SafeSkillProjection } from "./SafeSkillProjection";

export const SKIP_USER_INPUT_TEXT = "跳过此问题，请自行决定";

export interface InteractionDockGroup {
  error: string | null;
  interactions: readonly RunPendingInteraction[];
  runId: string;
  sourceKind: "main" | "subagent";
  subagentName?: string;
  subagentTaskSummary?: string;
  submitting: boolean;
  taskIndex?: number;
}

export interface InteractionDockCardProps {
  focusedRunId?: string | null;
  groups: readonly InteractionDockGroup[];
  onFocusConsumed?: () => void;
  onSubmitGroup: (
    group: InteractionDockGroup,
    approvals: ToolApprovalDecisionItem[],
    inputs: UserInputAnswerItem[],
  ) => void | Promise<unknown>;
  sessionId: string;
}

interface InputDraft {
  otherSelected: boolean;
  otherText: string;
  selectedOptions: string[];
}

interface FlattenedDockItem {
  group: InteractionDockGroup;
  groupIndex: number;
  indexInGroup: number;
  interaction: RunPendingInteraction;
  key: string;
  totalInGroup: number;
}

const EMPTY_INPUT_DRAFT: InputDraft = {
  otherSelected: false,
  otherText: "",
  selectedOptions: [],
};

function draftKey(runId: string, itemId: string): string {
  return `${runId}:${itemId}`;
}

function canApproveInteraction(interaction: RunPendingInteraction): boolean {
  const approval = interaction.approval_payload;
  if (!approval) {
    return false;
  }
  const projectedSkill = approval.safe_skill_projection;
  const skillCall =
    Boolean(projectedSkill) || isSkillTool(approval.function_name);
  if (skillCall) {
    return Boolean(projectedSkill?.can_approve);
  }
  const projectedSandbox = approval.safe_sandbox_projection ?? null;
  const sandboxCall =
    Boolean(projectedSandbox) || isSandboxTool(approval.function_name);
  if (sandboxCall) {
    return Boolean(
      projectedSandbox?.can_approve &&
        projectedSandbox.script_sha256.trim().length > 0,
    );
  }
  return true;
}

function resolveInputAnswerText(
  interaction: RunPendingInteraction,
  draft: InputDraft | undefined,
): string {
  const payload = interaction.input_payload;
  if (!payload) {
    return "";
  }
  const resolved = draft ?? EMPTY_INPUT_DRAFT;
  const options = payload.options ?? [];
  const allowMultiple = Boolean(payload.allow_multiple);
  const customText = resolved.otherText.trim();

  if (options.length === 0) {
    return customText;
  }
  if (allowMultiple) {
    const ordered = options.filter((opt) =>
      resolved.selectedOptions.includes(opt),
    );
    if (resolved.otherSelected && customText) {
      ordered.push(customText);
    }
    return ordered.join("、");
  }
  if (resolved.otherSelected) {
    return customText;
  }
  return resolved.selectedOptions[0] ?? "";
}

function isInteractionComplete(
  group: InteractionDockGroup,
  interaction: RunPendingInteraction,
  approvalDecisions: Readonly<Record<string, "approve" | "reject">>,
  inputDrafts: Readonly<Record<string, InputDraft>>,
): boolean {
  if (interaction.type === "tool_approval" && interaction.approval_payload) {
    const decision =
      approvalDecisions[draftKey(group.runId, interaction.approval_payload.call_id)];
    if (!decision) {
      return false;
    }
    if (decision === "approve" && !canApproveInteraction(interaction)) {
      return false;
    }
    return true;
  }
  if (interaction.type === "user_input" && interaction.input_payload) {
    const answer = resolveInputAnswerText(
      interaction,
      inputDrafts[draftKey(group.runId, interaction.input_payload.input_request_id)],
    );
    return answer.trim().length > 0;
  }
  return false;
}

function isKeyboardInteractiveElement(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) {
    return false;
  }
  const tagName = target.tagName;
  if (
    tagName === "INPUT" ||
    tagName === "TEXTAREA" ||
    tagName === "SELECT" ||
    target.isContentEditable
  ) {
    return true;
  }
  return (
    target.closest(
      "button, a[href], summary, [role='button'], [role='menuitem'], [role='option'], [role='checkbox'], [role='switch'], [role='tab']",
    ) !== null
  );
}

function buildGroupSubmissionPayload(
  group: InteractionDockGroup,
  approvalDecisions: Readonly<Record<string, "approve" | "reject">>,
  inputDrafts: Readonly<Record<string, InputDraft>>,
  overrideInput?: { inputRequestId: string; text: string },
): {
  approvals: ToolApprovalDecisionItem[];
  inputs: UserInputAnswerItem[];
} {
  const approvals: ToolApprovalDecisionItem[] = [];
  const inputs: UserInputAnswerItem[] = [];

  for (const interaction of group.interactions) {
    if (interaction.type === "tool_approval" && interaction.approval_payload) {
      const approval = interaction.approval_payload;
      const decision =
        approvalDecisions[draftKey(group.runId, approval.call_id)];
      if (!decision) {
        continue;
      }
      const expectedScriptSha256 =
        decision === "approve"
          ? (approval.safe_sandbox_projection?.script_sha256 ?? null)
          : null;
      approvals.push({
        call_id: approval.call_id,
        decision,
        expected_script_sha256: expectedScriptSha256,
      });
    } else if (
      interaction.type === "user_input" &&
      interaction.input_payload
    ) {
      const inputId = interaction.input_payload.input_request_id;
      const text =
        overrideInput && overrideInput.inputRequestId === inputId
          ? overrideInput.text
          : resolveInputAnswerText(
              interaction,
              inputDrafts[draftKey(group.runId, inputId)],
            ).trim();
      inputs.push({
        input_request_id: inputId,
        text,
      });
    }
  }

  return { approvals, inputs };
}

function firstLineSummary(text: string): string {
  const normalized = text.replace(/\s+/g, " ").trim();
  if (!normalized) {
    return "需要补充信息";
  }
  return normalized.length > 80 ? `${normalized.slice(0, 80)}…` : normalized;
}

function isSimpleQuestionText(text: string): boolean {
  const trimmed = text.trim();
  if (!trimmed || trimmed.includes("\n")) {
    return false;
  }
  return !/[`*_#[\]|>]/.test(trimmed);
}

/**
 * 统一停靠交互卡片（主任务与子智能体的审批、用户输入及混合挂起共用）：
 * - 固定停靠在主输入框正上方，单卡分页步进（同一时刻只展示 1 项）；
 * - 工具审批采用编号选项「1 确认执行 / 2 拒绝执行」，严格保留技能与沙盒安全投影底线；
 * - 用户输入支持单选、多选、末行「其他」自由输入与「跳过」；
 * - 全部交互先选后提交，支持数字键 1-9、Enter 与 Esc 快捷操作。
 */
export const InteractionDockCard = memo(function InteractionDockCard({
  focusedRunId = null,
  groups,
  onFocusConsumed,
  onSubmitGroup,
  sessionId,
}: InteractionDockCardProps) {
  const flatItems = useMemo<FlattenedDockItem[]>(() => {
    const result: FlattenedDockItem[] = [];
    groups.forEach((group, groupIndex) => {
      const totalInGroup = group.interactions.length;
      group.interactions.forEach((interaction, indexInGroup) => {
        result.push({
          group,
          groupIndex,
          indexInGroup,
          interaction,
          key: draftKey(group.runId, interaction.id),
          totalInGroup,
        });
      });
    });
    return result;
  }, [groups]);

  const [activeItemKey, setActiveItemKey] = useState<string | null>(null);
  const [collapsed, setCollapsed] = useState(false);
  const [detailsExpandedByKey, setDetailsExpandedByKey] = useState<
    Record<string, boolean>
  >({});
  const [approvalDecisions, setApprovalDecisions] = useState<
    Record<string, "approve" | "reject">
  >({});
  const [inputDrafts, setInputDrafts] = useState<Record<string, InputDraft>>(
    {},
  );
  const otherInputRef = useRef<HTMLTextAreaElement>(null);
  const prevItemCountRef = useRef(0);

  // 新挂起集合从空变为非空时自动展开卡片，避免上一轮折叠态隐藏本轮新待办。
  useEffect(() => {
    if (prevItemCountRef.current === 0 && flatItems.length > 0) {
      setCollapsed(false);
    }
    prevItemCountRef.current = flatItems.length;
  }, [flatItems.length]);

  // 挂起集合变更时清理失效的草稿与详情展开状态，防止跨轮次残留。
  useEffect(() => {
    const validApprovalKeys = new Set<string>();
    const validInputKeys = new Set<string>();
    const validItemKeys = new Set<string>();
    for (const item of flatItems) {
      validItemKeys.add(item.key);
      if (
        item.interaction.type === "tool_approval" &&
        item.interaction.approval_payload
      ) {
        validApprovalKeys.add(
          draftKey(item.group.runId, item.interaction.approval_payload.call_id),
        );
      } else if (
        item.interaction.type === "user_input" &&
        item.interaction.input_payload
      ) {
        validInputKeys.add(
          draftKey(
            item.group.runId,
            item.interaction.input_payload.input_request_id,
          ),
        );
      }
    }
    setApprovalDecisions((prev) => {
      const next: Record<string, "approve" | "reject"> = {};
      let changed = false;
      for (const [k, v] of Object.entries(prev)) {
        if (validApprovalKeys.has(k)) {
          next[k] = v;
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
    setInputDrafts((prev) => {
      const next: Record<string, InputDraft> = {};
      let changed = false;
      for (const [k, v] of Object.entries(prev)) {
        if (validInputKeys.has(k)) {
          next[k] = v;
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
    setDetailsExpandedByKey((prev) => {
      const next: Record<string, boolean> = {};
      let changed = false;
      for (const [k, v] of Object.entries(prev)) {
        if (validItemKeys.has(k)) {
          next[k] = v;
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [flatItems]);

  // 响应外部跳转（如从子智能体任务卡片点击跳转至对应待处理项）。
  useEffect(() => {
    if (!focusedRunId) {
      return;
    }
    const targetItems = flatItems.filter(
      (item) => item.group.runId === focusedRunId,
    );
    if (targetItems.length > 0) {
      const firstIncomplete =
        targetItems.find(
          (item) =>
            !isInteractionComplete(
              item.group,
              item.interaction,
              approvalDecisions,
              inputDrafts,
            ),
        ) ?? targetItems[0];
      setActiveItemKey(firstIncomplete.key);
      setCollapsed(false);
    }
    onFocusConsumed?.();
  }, [
    approvalDecisions,
    flatItems,
    focusedRunId,
    inputDrafts,
    onFocusConsumed,
  ]);

  const currentIndex = useMemo(() => {
    if (flatItems.length === 0) {
      return -1;
    }
    if (!activeItemKey) {
      return 0;
    }
    const found = flatItems.findIndex((item) => item.key === activeItemKey);
    return found >= 0 ? found : 0;
  }, [activeItemKey, flatItems]);

  const activeItem = currentIndex >= 0 ? flatItems[currentIndex] : null;
  const activeGroup = activeItem?.group ?? null;

  const findNextIncompleteInGroup = useCallback(
    (
      group: InteractionDockGroup,
      afterKey: string,
      nextApprovals: Readonly<Record<string, "approve" | "reject">>,
      nextInputs: Readonly<Record<string, InputDraft>>,
    ): FlattenedDockItem | null => {
      const groupItems = flatItems.filter(
        (item) => item.group.runId === group.runId,
      );
      const startIndex = groupItems.findIndex((item) => item.key === afterKey);
      for (let offset = 1; offset <= groupItems.length; offset += 1) {
        const candidate =
          groupItems[(startIndex + offset) % groupItems.length];
        if (candidate.key === afterKey) {
          continue;
        }
        if (
          !isInteractionComplete(
            candidate.group,
            candidate.interaction,
            nextApprovals,
            nextInputs,
          )
        ) {
          return candidate;
        }
      }
      return null;
    },
    [flatItems],
  );

  const selectApprovalDecision = useCallback(
    (
      group: InteractionDockGroup,
      interaction: RunPendingInteraction,
      decision: "approve" | "reject",
    ) => {
      if (group.submitting || !interaction.approval_payload) {
        return;
      }
      if (decision === "approve" && !canApproveInteraction(interaction)) {
        return;
      }
      const key = draftKey(group.runId, interaction.approval_payload.call_id);
      setApprovalDecisions((prev) => ({
        ...prev,
        [key]: decision,
      }));
    },
    [],
  );

  const selectInputOption = useCallback(
    (
      group: InteractionDockGroup,
      interaction: RunPendingInteraction,
      option: string,
    ) => {
      if (group.submitting || !interaction.input_payload) {
        return;
      }
      const key = draftKey(
        group.runId,
        interaction.input_payload.input_request_id,
      );
      const allowMultiple = Boolean(interaction.input_payload.allow_multiple);
      setInputDrafts((prev) => {
        const current = prev[key] ?? EMPTY_INPUT_DRAFT;
        if (allowMultiple) {
          const exists = current.selectedOptions.includes(option);
          const selectedOptions = exists
            ? current.selectedOptions.filter((v) => v !== option)
            : [...current.selectedOptions, option];
          return {
            ...prev,
            [key]: { ...current, selectedOptions },
          };
        }
        return {
          ...prev,
          [key]: {
            ...current,
            otherSelected: false,
            selectedOptions: [option],
          },
        };
      });
    },
    [],
  );

  const activateOtherInput = useCallback(
    (group: InteractionDockGroup, interaction: RunPendingInteraction) => {
      if (group.submitting || !interaction.input_payload) {
        return;
      }
      const key = draftKey(
        group.runId,
        interaction.input_payload.input_request_id,
      );
      const allowMultiple = Boolean(interaction.input_payload.allow_multiple);
      setInputDrafts((prev) => {
        const current = prev[key] ?? EMPTY_INPUT_DRAFT;
        return {
          ...prev,
          [key]: {
            ...current,
            otherSelected: true,
            selectedOptions: allowMultiple ? current.selectedOptions : [],
          },
        };
      });
      queueMicrotask(() => {
        otherInputRef.current?.focus();
      });
    },
    [],
  );

  const updateOtherText = useCallback(
    (
      group: InteractionDockGroup,
      interaction: RunPendingInteraction,
      value: string,
    ) => {
      if (!interaction.input_payload) {
        return;
      }
      const key = draftKey(
        group.runId,
        interaction.input_payload.input_request_id,
      );
      const allowMultiple = Boolean(interaction.input_payload.allow_multiple);
      setInputDrafts((prev) => {
        const current = prev[key] ?? EMPTY_INPUT_DRAFT;
        return {
          ...prev,
          [key]: {
            otherSelected: true,
            otherText: value,
            selectedOptions: allowMultiple ? current.selectedOptions : [],
          },
        };
      });
    },
    [],
  );

  const groupProgress = useMemo(() => {
    if (!activeGroup) {
      return { completed: 0, missing: 0, total: 0 };
    }
    let completed = 0;
    for (const interaction of activeGroup.interactions) {
      if (
        isInteractionComplete(
          activeGroup,
          interaction,
          approvalDecisions,
          inputDrafts,
        )
      ) {
        completed += 1;
      }
    }
    const total = activeGroup.interactions.length;
    return { completed, missing: total - completed, total };
  }, [activeGroup, approvalDecisions, inputDrafts]);

  const currentItemComplete = useMemo(() => {
    if (!activeItem) {
      return false;
    }
    return isInteractionComplete(
      activeItem.group,
      activeItem.interaction,
      approvalDecisions,
      inputDrafts,
    );
  }, [activeItem, approvalDecisions, inputDrafts]);

  const nextIncompleteInActiveGroup = useMemo(() => {
    if (!activeItem || !activeGroup) {
      return null;
    }
    return findNextIncompleteInGroup(
      activeGroup,
      activeItem.key,
      approvalDecisions,
      inputDrafts,
    );
  }, [
    activeGroup,
    activeItem,
    approvalDecisions,
    findNextIncompleteInGroup,
    inputDrafts,
  ]);

  const primaryActionMode: "next" | "submit" =
    currentItemComplete && nextIncompleteInActiveGroup ? "next" : "submit";
  const primaryActionDisabled =
    !activeGroup ||
    activeGroup.submitting ||
    (primaryActionMode === "submit" && groupProgress.missing > 0);

  const handlePrimaryAction = useCallback(() => {
    if (!activeItem || !activeGroup || activeGroup.submitting) {
      return;
    }
    if (primaryActionMode === "next" && nextIncompleteInActiveGroup) {
      setActiveItemKey(nextIncompleteInActiveGroup.key);
      return;
    }
    if (groupProgress.missing > 0) {
      return;
    }
    const payload = buildGroupSubmissionPayload(
      activeGroup,
      approvalDecisions,
      inputDrafts,
    );
    void onSubmitGroup(activeGroup, payload.approvals, payload.inputs);
  }, [
    activeGroup,
    activeItem,
    approvalDecisions,
    groupProgress.missing,
    inputDrafts,
    nextIncompleteInActiveGroup,
    onSubmitGroup,
    primaryActionMode,
  ]);

  const handleSkipCurrentInput = useCallback(() => {
    if (
      !activeItem ||
      !activeGroup ||
      activeGroup.submitting ||
      activeItem.interaction.type !== "user_input" ||
      !activeItem.interaction.input_payload
    ) {
      return;
    }
    const inputId = activeItem.interaction.input_payload.input_request_id;
    const key = draftKey(activeGroup.runId, inputId);
    const nextDrafts: Record<string, InputDraft> = {
      ...inputDrafts,
      [key]: {
        otherSelected: true,
        otherText: SKIP_USER_INPUT_TEXT,
        selectedOptions: [],
      },
    };
    setInputDrafts(nextDrafts);

    const nextIncomplete = findNextIncompleteInGroup(
      activeGroup,
      activeItem.key,
      approvalDecisions,
      nextDrafts,
    );
    if (nextIncomplete) {
      setActiveItemKey(nextIncomplete.key);
      return;
    }
    const payload = buildGroupSubmissionPayload(
      activeGroup,
      approvalDecisions,
      nextDrafts,
      { inputRequestId: inputId, text: SKIP_USER_INPUT_TEXT },
    );
    void onSubmitGroup(activeGroup, payload.approvals, payload.inputs);
  }, [
    activeGroup,
    activeItem,
    approvalDecisions,
    findNextIncompleteInGroup,
    inputDrafts,
    onSubmitGroup,
  ]);

  const handleOtherInputKeyDown = useCallback(
    (event: ReactKeyboardEvent<HTMLTextAreaElement>) => {
      if (event.key !== "Enter") {
        return;
      }
      if (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) {
        return;
      }
      if (event.shiftKey || event.altKey) {
        return;
      }
      event.preventDefault();
      if (!primaryActionDisabled) {
        handlePrimaryAction();
      }
    },
    [handlePrimaryAction, primaryActionDisabled],
  );

  // 全局键盘快捷键：焦点不在输入控件内时，数字键 1-9 选择对应选项、Enter 提交/下一项、Esc 折叠。
  useEffect(() => {
    if (!activeItem || !activeGroup || collapsed) {
      return;
    }
    const handleKeyDown = (event: KeyboardEvent) => {
      if (
        event.isComposing ||
        event.keyCode === 229 ||
        event.metaKey ||
        event.ctrlKey ||
        event.altKey
      ) {
        return;
      }
      if (event.key === "Escape") {
        event.preventDefault();
        setCollapsed(true);
        return;
      }
      if (
        activeGroup.submitting ||
        isKeyboardInteractiveElement(event.target)
      ) {
        return;
      }
      if (event.key === "Enter") {
        if (!primaryActionDisabled) {
          event.preventDefault();
          handlePrimaryAction();
        }
        return;
      }
      if (!/^[1-9]$/.test(event.key)) {
        return;
      }
      const optionNumber = Number(event.key);
      if (activeItem.interaction.type === "tool_approval") {
        if (optionNumber === 1) {
          event.preventDefault();
          selectApprovalDecision(
            activeGroup,
            activeItem.interaction,
            "approve",
          );
        } else if (optionNumber === 2) {
          event.preventDefault();
          selectApprovalDecision(
            activeGroup,
            activeItem.interaction,
            "reject",
          );
        }
        return;
      }
      if (
        activeItem.interaction.type === "user_input" &&
        activeItem.interaction.input_payload
      ) {
        const options = activeItem.interaction.input_payload.options ?? [];
        if (optionNumber >= 1 && optionNumber <= options.length) {
          event.preventDefault();
          selectInputOption(
            activeGroup,
            activeItem.interaction,
            options[optionNumber - 1],
          );
        } else if (optionNumber === options.length + 1) {
          event.preventDefault();
          activateOtherInput(activeGroup, activeItem.interaction);
        }
      }
    };
    window.addEventListener("keydown", handleKeyDown);
    return () => {
      window.removeEventListener("keydown", handleKeyDown);
    };
  }, [
    activateOtherInput,
    activeGroup,
    activeItem,
    collapsed,
    handlePrimaryAction,
    primaryActionDisabled,
    selectApprovalDecision,
    selectInputOption,
  ]);

  if (!activeItem || !activeGroup) {
    return null;
  }

  const isApproval =
    activeItem.interaction.type === "tool_approval" &&
    Boolean(activeItem.interaction.approval_payload);
  const isUserInput =
    activeItem.interaction.type === "user_input" &&
    Boolean(activeItem.interaction.input_payload);
  const approval = activeItem.interaction.approval_payload;
  const inputPayload = activeItem.interaction.input_payload;

  const sourceLabel =
    activeGroup.sourceKind === "subagent" && activeGroup.subagentName
      ? activeGroup.taskIndex
        ? `来自：#${activeGroup.taskIndex} ${activeGroup.subagentName}`
        : `来自：${activeGroup.subagentName}`
      : null;

  const titleText =
    isApproval && approval
      ? resolveToolDisplayName(approval)
      : isUserInput && inputPayload
        ? isSimpleQuestionText(inputPayload.question_text)
          ? inputPayload.question_text.trim()
          : "需要补充信息"
        : "等待处理";

  const collapsedSummary =
    flatItems.length > 1
      ? `共 ${flatItems.length} 项待处理：${isApproval && approval ? titleText : firstLineSummary(inputPayload?.question_text ?? "")}`
      : isApproval && approval
        ? `等待确认：${titleText}`
        : firstLineSummary(inputPayload?.question_text ?? "");

  if (collapsed) {
    return (
      <section
        aria-busy={activeGroup.submitting}
        aria-label="待处理交互"
        className="mb-2"
        id="interaction-dock-card"
      >
        <button
          aria-expanded={false}
          className={cn(
            "flex w-full items-center justify-between gap-3 rounded-2xl border border-border-default bg-canvas px-4 py-2.5 text-left shadow-xs transition-colors",
            "hover:border-border-strong hover:bg-subtle/60",
            "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
          )}
          onClick={() => setCollapsed(false)}
          type="button"
        >
          <span className="flex min-w-0 items-center gap-2.5">
            <span className="relative inline-flex shrink-0 items-center justify-center">
              {isApproval ? (
                <ShieldCheck
                  aria-hidden="true"
                  className="h-4 w-4 text-warning"
                />
              ) : (
                <HelpCircle aria-hidden="true" className="h-4 w-4 text-info" />
              )}
              <span
                aria-hidden="true"
                className={cn(
                  "absolute -top-0.5 -right-0.5 h-2 w-2 rounded-full ring-2 ring-canvas",
                  isApproval ? "bg-warning" : "bg-info",
                )}
              />
            </span>
            <span className="truncate text-sm font-medium text-text-primary">
              {collapsedSummary}
            </span>
            {sourceLabel ? (
              <Badge className="shrink-0" variant="warning">
                {sourceLabel}
              </Badge>
            ) : null}
          </span>
          <span className="flex shrink-0 items-center gap-2 text-xs text-text-secondary">
            {flatItems.length > 1 ? (
              <span className="tabular-nums">
                {currentIndex + 1} / {flatItems.length}
              </span>
            ) : null}
            <ChevronUp aria-hidden="true" className="h-4 w-4" />
          </span>
        </button>
      </section>
    );
  }

  const detailsExpanded = Boolean(detailsExpandedByKey[activeItem.key]);

  const toggleDetails = () => {
    setDetailsExpandedByKey((prev) => ({
      ...prev,
      [activeItem.key]: !prev[activeItem.key],
    }));
  };

  return (
    <section
      aria-busy={activeGroup.submitting}
      aria-label="待处理交互"
      className="mb-2 rounded-2xl border border-border-default bg-canvas shadow-sm"
      id="interaction-dock-card"
    >
      {/* 顶部标题栏：图标 + 标题 + 来源标签 + 分页切换 + 折叠按钮（无关闭按钮） */}
      <div className="flex items-start justify-between gap-3 px-4 pt-3.5 pb-2">
        <div className="flex min-w-0 flex-1 items-start gap-2.5">
          <span className="relative mt-0.5 inline-flex shrink-0 items-center justify-center">
            {isApproval ? (
              <ShieldCheck
                aria-hidden="true"
                className="h-4 w-4 text-text-secondary"
              />
            ) : (
              <HelpCircle
                aria-hidden="true"
                className="h-4 w-4 text-text-secondary"
              />
            )}
            <span
              aria-hidden="true"
              className={cn(
                "absolute -top-0.5 -right-0.5 h-2 w-2 rounded-full ring-2 ring-canvas",
                isApproval ? "bg-warning" : "bg-info",
              )}
            />
          </span>
          <div className="min-w-0 flex-1">
            <div className="flex flex-wrap items-center gap-2">
              <h2 className="text-sm font-semibold leading-snug text-text-primary">
                {titleText}
              </h2>
              {sourceLabel ? (
                <Badge variant="warning">{sourceLabel}</Badge>
              ) : null}
              {isUserInput && inputPayload?.allow_multiple ? (
                <Badge variant="info">可多选</Badge>
              ) : null}
            </div>
            {activeGroup.subagentTaskSummary ? (
              <p className="mt-0.5 truncate text-xs text-text-secondary">
                任务：{activeGroup.subagentTaskSummary}
              </p>
            ) : null}
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-1">
          {flatItems.length > 1 ? (
            <div
              aria-label="切换待处理项"
              className="mr-1 inline-flex items-center gap-0.5 rounded-lg border border-border-subtle bg-subtle/50 px-1 py-0.5"
              role="group"
            >
              <button
                aria-label="上一项"
                className="inline-flex h-6 w-6 items-center justify-center rounded-md text-text-secondary transition-colors hover:bg-canvas hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-ring-focus disabled:opacity-40"
                data-compact-control="true"
                disabled={currentIndex <= 0}
                onClick={() => {
                  if (currentIndex > 0) {
                    setActiveItemKey(flatItems[currentIndex - 1].key);
                  }
                }}
                type="button"
              >
                <ChevronLeft aria-hidden="true" className="h-3.5 w-3.5" />
              </button>
              <span className="min-w-[36px] text-center text-xs font-medium text-text-secondary tabular-nums">
                {currentIndex + 1} / {flatItems.length}
              </span>
              <button
                aria-label="下一项切换"
                className="inline-flex h-6 w-6 items-center justify-center rounded-md text-text-secondary transition-colors hover:bg-canvas hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-ring-focus disabled:opacity-40"
                data-compact-control="true"
                disabled={currentIndex >= flatItems.length - 1}
                onClick={() => {
                  if (currentIndex < flatItems.length - 1) {
                    setActiveItemKey(flatItems[currentIndex + 1].key);
                  }
                }}
                type="button"
              >
                <ChevronRight aria-hidden="true" className="h-3.5 w-3.5" />
              </button>
            </div>
          ) : null}

          <button
            aria-expanded={true}
            aria-label="收起待处理卡片"
            className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-text-tertiary transition-colors hover:bg-subtle hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-ring-focus"
            data-compact-control="true"
            onClick={() => setCollapsed(true)}
            type="button"
          >
            <ChevronDown aria-hidden="true" className="h-4 w-4" />
          </button>
        </div>
      </div>

      {/* 主体区：工具审批或用户输入 */}
      <div className="px-4 pb-3">
        {isApproval && approval ? (() => {
          const projectedSkill = approval.safe_skill_projection;
          const skillCall =
            Boolean(projectedSkill) || isSkillTool(approval.function_name);
          const projectedSandbox = approval.safe_sandbox_projection ?? null;
          const sandboxCall =
            !skillCall &&
            (Boolean(projectedSandbox) || isSandboxTool(approval.function_name));
          const formattedArguments = approval.formatted_arguments ?? [];
          const hasFormattedArguments = formattedArguments.length > 0;
          const hiddenArgumentCount = approval.hidden_argument_count ?? 0;
          const canApprove = canApproveInteraction(activeItem.interaction);
          const selectedDecision =
            approvalDecisions[draftKey(activeGroup.runId, approval.call_id)] ??
            null;
          const summary = approval.approval_summary?.trim() || null;

          return (
            <div className="space-y-2.5">
              {summary ? (
                <p className="text-sm leading-relaxed text-text-secondary">
                  {summary}
                </p>
              ) : null}

              {/* 分支 1：技能脚本严格使用 SafeSkillProjection 或阻断提示，绝不渲染原始 arguments */}
              {skillCall ? (
                projectedSkill ? (
                  <div>
                    <button
                      aria-expanded={detailsExpanded}
                      className="inline-flex items-center gap-1 rounded-md px-1.5 py-1 text-xs font-medium text-warning transition-colors hover:bg-warning-bg focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
                      data-compact-control="true"
                      onClick={toggleDetails}
                      type="button"
                    >
                      <ChevronDown
                        aria-hidden="true"
                        className={cn(
                          "h-3.5 w-3.5 transition-transform duration-150",
                          detailsExpanded && "rotate-180",
                        )}
                      />
                      {detailsExpanded ? "收起安全详情" : "查看安全详情"}
                    </button>
                    <SafeSkillProjection
                      projection={projectedSkill}
                      sessionId={sessionId}
                      showParameters={detailsExpanded}
                    />
                  </div>
                ) : (
                  <InlineAlert
                    description="服务端没有返回可审批的安全投影，页面不会读取或展示原始技能参数。请拒绝该调用，刷新后再重试。"
                    variant="warning"
                  />
                )
              ) : sandboxCall ? (
                /* 分支 2：沙盒脚本展示白名单参数与可展开完整代码 */
                projectedSandbox ? (
                  <div className="space-y-2">
                    {hasFormattedArguments ? (
                      <dl className="grid grid-cols-1 gap-x-6 gap-y-1.5 rounded-xl border border-border-subtle bg-subtle/40 px-3 py-2 sm:grid-cols-2">
                        {formattedArguments.map((arg) => (
                          <div
                            className="grid min-w-0 grid-cols-[minmax(68px,auto)_1fr] items-baseline gap-2"
                            key={arg.key}
                          >
                            <dt className="text-xs font-medium text-text-secondary">
                              {arg.label}
                            </dt>
                            <dd className="min-w-0 break-words text-xs text-text-primary">
                              {arg.value}
                            </dd>
                          </div>
                        ))}
                      </dl>
                    ) : null}
                    <SafeSandboxCodePreview projection={projectedSandbox} />
                    {hiddenArgumentCount > 0 ? (
                      <p className="text-[11px] text-text-tertiary">
                        另有 {hiddenArgumentCount} 个内部参数未向普通用户展示。
                      </p>
                    ) : null}
                  </div>
                ) : (
                  <InlineAlert
                    description="服务端没有返回完整的待执行脚本与审批签名，页面禁止批准执行。请拒绝该调用，刷新后再重试。"
                    variant="warning"
                  />
                )
              ) : hasFormattedArguments || hiddenArgumentCount > 0 ? (
                /* 分支 3：普通工具展示白名单 formatted_arguments（超过 4 项支持折叠） */
                <div className="space-y-1.5">
                  {formattedArguments.length > 4 ? (
                    <button
                      aria-expanded={detailsExpanded}
                      className="inline-flex items-center gap-1 rounded-md px-1.5 py-1 text-xs font-medium text-text-secondary transition-colors hover:bg-subtle hover:text-text-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
                      data-compact-control="true"
                      onClick={toggleDetails}
                      type="button"
                    >
                      <ChevronDown
                        aria-hidden="true"
                        className={cn(
                          "h-3.5 w-3.5 transition-transform duration-150",
                          detailsExpanded && "rotate-180",
                        )}
                      />
                      {detailsExpanded
                        ? "收起参数详情"
                        : `查看参数详情（共 ${formattedArguments.length} 项）`}
                    </button>
                  ) : null}
                  {hasFormattedArguments &&
                  (formattedArguments.length <= 4 || detailsExpanded) ? (
                    <dl className="grid grid-cols-1 gap-x-6 gap-y-1.5 rounded-xl border border-border-subtle bg-subtle/40 px-3 py-2 sm:grid-cols-2">
                      {formattedArguments.map((arg) => (
                        <div
                          className="grid min-w-0 grid-cols-[minmax(68px,auto)_1fr] items-baseline gap-2"
                          key={arg.key}
                        >
                          <dt className="text-xs font-medium text-text-secondary">
                            {arg.label}
                          </dt>
                          <dd className="min-w-0 break-words text-xs text-text-primary">
                            {arg.value}
                          </dd>
                        </div>
                      ))}
                    </dl>
                  ) : null}
                  {hiddenArgumentCount > 0 ? (
                    <p className="text-[11px] text-text-tertiary">
                      另有 {hiddenArgumentCount} 个内部参数未向普通用户展示。
                    </p>
                  ) : null}
                </div>
              ) : null}

              {/* 编号审批选项列表 */}
              <div
                aria-label="审批选项"
                className="space-y-1.5 pt-0.5"
                role="group"
              >
                <button
                  aria-pressed={selectedDecision === "approve"}
                  className={cn(
                    "flex w-full items-center gap-3 rounded-xl border px-3 py-2.5 text-left text-sm transition-colors",
                    "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
                    "disabled:cursor-not-allowed disabled:opacity-55",
                    selectedDecision === "approve"
                      ? "border-brand bg-brand-subtle/60 text-text-primary"
                      : "border-transparent bg-transparent text-text-primary hover:bg-subtle/70",
                  )}
                  disabled={activeGroup.submitting || !canApprove}
                  onClick={() =>
                    selectApprovalDecision(
                      activeGroup,
                      activeItem.interaction,
                      "approve",
                    )
                  }
                  type="button"
                >
                  <span
                    aria-hidden="true"
                    className={cn(
                      "inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-xs font-semibold tabular-nums transition-colors",
                      selectedDecision === "approve"
                        ? "bg-brand text-white"
                        : "bg-subtle text-text-secondary",
                    )}
                  >
                    1
                  </span>
                  <span className="min-w-0 flex-1 font-medium">
                    {canApprove ? "确认执行" : "确认执行（安全投影缺失，不可批准）"}
                  </span>
                  {selectedDecision === "approve" ? (
                    <Check
                      aria-hidden="true"
                      className="h-4 w-4 shrink-0 text-brand"
                    />
                  ) : null}
                </button>

                <button
                  aria-pressed={selectedDecision === "reject"}
                  className={cn(
                    "flex w-full items-center gap-3 rounded-xl border px-3 py-2.5 text-left text-sm transition-colors",
                    "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
                    "disabled:cursor-not-allowed disabled:opacity-55",
                    selectedDecision === "reject"
                      ? "border-danger-border bg-danger-bg/60 text-danger"
                      : "border-transparent bg-transparent text-text-primary hover:bg-subtle/70",
                  )}
                  disabled={activeGroup.submitting}
                  onClick={() =>
                    selectApprovalDecision(
                      activeGroup,
                      activeItem.interaction,
                      "reject",
                    )
                  }
                  type="button"
                >
                  <span
                    aria-hidden="true"
                    className={cn(
                      "inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-xs font-semibold tabular-nums transition-colors",
                      selectedDecision === "reject"
                        ? "bg-danger text-white"
                        : "bg-subtle text-text-secondary",
                    )}
                  >
                    2
                  </span>
                  <span className="min-w-0 flex-1 font-medium">拒绝执行</span>
                  {selectedDecision === "reject" ? (
                    <Check
                      aria-hidden="true"
                      className="h-4 w-4 shrink-0 text-danger"
                    />
                  ) : null}
                </button>
              </div>
            </div>
          );
        })() : isUserInput && inputPayload ? (() => {
          const inputId = inputPayload.input_request_id;
          const key = draftKey(activeGroup.runId, inputId);
          const draft = inputDrafts[key] ?? EMPTY_INPUT_DRAFT;
          const options = inputPayload.options ?? [];
          const allowMultiple = Boolean(inputPayload.allow_multiple);
          const showQuestionBody = !isSimpleQuestionText(
            inputPayload.question_text,
          );
          const otherNumber = options.length + 1;
          const otherFieldId = `dock-input-other-${activeGroup.runId}-${inputId}`;
          const isOtherActive =
            options.length === 0 || draft.otherSelected || Boolean(draft.otherText);

          return (
            <div className="space-y-2.5">
              {showQuestionBody ? (
                <div className="rounded-xl border border-border-subtle bg-subtle/40 px-3 py-2">
                  <MarkdownContent
                    className="text-sm"
                    text={inputPayload.question_text}
                  />
                </div>
              ) : null}

              <div
                aria-label={allowMultiple ? "多选选项" : "回答选项"}
                className="space-y-1.5"
                role="group"
              >
                {options.map((option, index) => {
                  const selected = draft.selectedOptions.includes(option);
                  return (
                    <button
                      aria-pressed={selected}
                      className={cn(
                        "flex w-full items-center gap-3 rounded-xl border px-3 py-2.5 text-left text-sm transition-colors",
                        "focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus",
                        "disabled:cursor-not-allowed disabled:opacity-55",
                        selected
                          ? "border-brand bg-brand-subtle/60 text-text-primary"
                          : "border-transparent bg-transparent text-text-primary hover:bg-subtle/70",
                      )}
                      disabled={activeGroup.submitting}
                      key={option}
                      onClick={() =>
                        selectInputOption(
                          activeGroup,
                          activeItem.interaction,
                          option,
                        )
                      }
                      type="button"
                    >
                      <span
                        aria-hidden="true"
                        className={cn(
                          "inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-xs font-semibold tabular-nums transition-colors",
                          selected
                            ? "bg-brand text-white"
                            : "bg-subtle text-text-secondary",
                        )}
                      >
                        {index + 1}
                      </span>
                      <span className="min-w-0 flex-1 leading-snug">
                        {option}
                      </span>
                      {selected ? (
                        <Check
                          aria-hidden="true"
                          className="h-4 w-4 shrink-0 text-brand"
                        />
                      ) : null}
                    </button>
                  );
                })}

                {/* 末行「其他（自定义回答）」内联输入框；无预设选项时作为唯一输入行 */}
                <div
                  className={cn(
                    "flex w-full items-start gap-3 rounded-xl border px-3 py-2 transition-colors",
                    isOtherActive
                      ? "border-brand bg-brand-subtle/35"
                      : "border-transparent hover:bg-subtle/70",
                  )}
                  onClick={() => {
                    if (!activeGroup.submitting) {
                      activateOtherInput(activeGroup, activeItem.interaction);
                    }
                  }}
                >
                  <span
                    aria-hidden="true"
                    className={cn(
                      "mt-0.5 inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-xs font-semibold tabular-nums transition-colors",
                      isOtherActive && draft.otherText.trim().length > 0
                        ? "bg-brand text-white"
                        : "bg-subtle text-text-secondary",
                    )}
                  >
                    {otherNumber}
                  </span>
                  <div className="min-w-0 flex-1">
                    <label className="sr-only" htmlFor={otherFieldId}>
                      {options.length > 0
                        ? "其他（自定义回答）"
                        : `回答：${inputPayload.question_text}`}
                    </label>
                    <textarea
                      className="block w-full resize-none bg-transparent py-0.5 text-sm leading-snug text-text-primary placeholder:text-text-tertiary focus:outline-none disabled:cursor-not-allowed disabled:opacity-60"
                      disabled={activeGroup.submitting}
                      id={otherFieldId}
                      onChange={(event) =>
                        updateOtherText(
                          activeGroup,
                          activeItem.interaction,
                          event.target.value,
                        )
                      }
                      onFocus={() => {
                        if (!draft.otherSelected && options.length > 0) {
                          activateOtherInput(
                            activeGroup,
                            activeItem.interaction,
                          );
                        }
                      }}
                      onKeyDown={handleOtherInputKeyDown}
                      placeholder={
                        options.length > 0
                          ? "其他（请输入你的回答）"
                          : "请输入你的回答…"
                      }
                      ref={otherInputRef}
                      rows={options.length > 0 ? 1 : 2}
                      value={draft.otherText}
                    />
                  </div>
                </div>
              </div>
            </div>
          );
        })() : null}

        {activeGroup.error ? (
          <div className="mt-2.5">
            <InlineAlert description={activeGroup.error} variant="danger" />
          </div>
        ) : null}
      </div>

      {/* 底部操作栏：本批次进度 + 跳过（仅用户输入） + 主操作按钮（下一项 / 提交） */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border-subtle px-4 py-2.5">
        <span className="text-xs text-text-tertiary tabular-nums">
          {groupProgress.total > 1
            ? `本批次已完成 ${groupProgress.completed} / ${groupProgress.total}`
            : null}
        </span>

        <div className="flex items-center gap-2">
          {isUserInput ? (
            <Button
              disabled={activeGroup.submitting}
              onClick={handleSkipCurrentInput}
              size="sm"
              type="button"
              variant="ghost"
            >
              跳过
            </Button>
          ) : null}

          <Button
            disabled={primaryActionDisabled}
            loading={activeGroup.submitting}
            onClick={handlePrimaryAction}
            size="sm"
            type="button"
            variant="primary"
          >
            <span>
              {activeGroup.submitting
                ? "正在提交…"
                : primaryActionMode === "next"
                  ? "下一项"
                  : "提交"}
            </span>
            {!activeGroup.submitting ? (
              <CornerDownLeft aria-hidden="true" className="h-3.5 w-3.5" />
            ) : null}
          </Button>
        </div>
      </div>
    </section>
  );
});
