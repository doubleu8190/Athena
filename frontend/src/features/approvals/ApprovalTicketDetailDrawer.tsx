import { useEffect, useState } from "react";
import { toast } from "sonner";

import {
  Badge,
  Button,
  Input,
  Sheet,
  SheetContent,
  SheetHeader,
  SheetTitle,
  Textarea,
} from "../../shared/ui";
import { EditableSchemaForm } from "./EditableSchemaForm";
import { useApprovalTicketDetail, useSubmitApprovalDecision } from "./hooks";

export interface ApprovalTicketDetailDrawerProps {
  ticketId: string | null;
  onClose: () => void;
}

export function ApprovalTicketDetailDrawer({
  onClose,
  ticketId,
}: ApprovalTicketDetailDrawerProps) {
  const detailQuery = useApprovalTicketDetail(ticketId);
  const decisionMutation = useSubmitApprovalDecision(ticketId ?? "");
  const [editedValues, setEditedValues] = useState<Record<string, unknown>>({});
  const [comment, setComment] = useState("");
  const [reassignTarget, setReassignTarget] = useState("");

  const detail = detailQuery.data;

  useEffect(() => {
    if (!detail) {
      setEditedValues({});
      return;
    }
    const baseArgs =
      (detail.payload?.effective_arguments as Record<string, unknown>) ??
      (detail.payload?.proposed_arguments as Record<string, unknown>) ??
      {};
    const editableProps =
      (detail.editable_schema?.properties as Record<string, unknown>) ?? {};
    const initial: Record<string, unknown> = {};
    for (const key of Object.keys(editableProps)) {
      if (key in baseArgs) {
        initial[key] = baseArgs[key];
      } else if (key in (detail.payload ?? {})) {
        initial[key] = detail.payload[key];
      }
    }
    setEditedValues(initial);
    setComment("");
    setReassignTarget("");
  }, [detail]);

  const handleAction = async (
    action: "APPROVE" | "EDIT_APPROVE" | "REJECT" | "REASSIGN",
  ) => {
    if (!ticketId) return;
    try {
      await decisionMutation.mutateAsync({
        action,
        comment: comment.trim() || undefined,
        edited_payload: action === "EDIT_APPROVE" ? editedValues : undefined,
        target_actor_id:
          action === "REASSIGN" ? reassignTarget.trim() : undefined,
      });
      toast.success("审批操作已提交");
      onClose();
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "提交审批失败");
    }
  };

  const originalArgs =
    (detail?.payload?.proposed_arguments as Record<string, unknown>) ?? {};
  const hasEditableProps =
    detail?.editable_schema?.properties &&
    typeof detail.editable_schema.properties === "object" &&
    Object.keys(detail.editable_schema.properties as Record<string, unknown>)
      .length > 0;

  return (
    <Sheet onOpenChange={(open) => !open && onClose()} open={Boolean(ticketId)}>
      <SheetContent className="w-full max-w-xl overflow-y-auto">
        <SheetHeader>
          <SheetTitle className="flex items-center gap-2">
            <span>审批票据详情</span>
            {detail ? (
              <Badge variant={detail.status === "PENDING" ? "warning" : "neutral"}>
                {detail.status}
              </Badge>
            ) : null}
          </SheetTitle>
        </SheetHeader>

        {detailQuery.isLoading ? (
          <p className="py-6 text-sm text-text-secondary">正在加载详情…</p>
        ) : !detail ? (
          <p className="py-6 text-sm text-text-tertiary">未找到对应票据。</p>
        ) : (
          <div className="mt-4 space-y-5 text-sm">
            <div className="space-y-1 rounded-lg border border-border-subtle bg-canvas p-3 text-xs">
              <div className="flex justify-between">
                <span className="text-text-tertiary">票据 ID</span>
                <span className="font-mono text-text-primary">{detail.id}</span>
              </div>
              <div className="flex justify-between">
                <span className="text-text-tertiary">类型 / 模式</span>
                <span className="text-text-primary">
                  {detail.interrupt_type} / {detail.approval_mode}
                </span>
              </div>
              <div className="flex justify-between">
                <span className="text-text-tertiary">发起人</span>
                <span className="font-mono text-text-primary">
                  {detail.initiator_id}
                </span>
              </div>
              {detail.approval_mode === "ALL" ? (
                <div className="flex justify-between">
                  <span className="text-text-tertiary">会签进度</span>
                  <span className="text-text-primary">
                    {detail.approved_actor_ids.length} /{" "}
                    {detail.required_actor_ids.length}
                  </span>
                </div>
              ) : null}
            </div>

            {detail.summary_for_initiator ? (
              <div className="rounded-lg border border-border-subtle bg-subtle/40 px-3 py-2 text-xs text-text-secondary">
                {detail.summary_for_initiator}
              </div>
            ) : null}

            <section className="space-y-2">
              <h3 className="text-xs font-semibold text-text-primary">
                原始载荷
              </h3>
              <pre className="max-h-48 overflow-auto rounded-lg border border-border-subtle bg-subtle/40 p-3 font-mono text-[11px] text-text-primary">
                {JSON.stringify(detail.payload, null, 2)}
              </pre>
            </section>

            {detail.is_self_actionable ? (
              <>
                {hasEditableProps ? (
                  <section className="space-y-2">
                    <h3 className="text-xs font-semibold text-text-primary">
                      可编辑参数
                    </h3>
                    <EditableSchemaForm
                      disabled={decisionMutation.isPending}
                      editableSchema={detail.editable_schema}
                      onChange={setEditedValues}
                      originalArguments={originalArgs}
                      value={editedValues}
                    />
                  </section>
                ) : null}

                <section className="space-y-2">
                  <h3 className="text-xs font-semibold text-text-primary">
                    审批意见 / 驳回原因
                  </h3>
                  <Textarea
                    disabled={decisionMutation.isPending}
                    onChange={(e) => setComment(e.target.value)}
                    placeholder="填写意见或驳回原因"
                    rows={2}
                    value={comment}
                  />
                </section>

                <div className="flex flex-wrap gap-2">
                  <Button
                    disabled={decisionMutation.isPending}
                    onClick={() => handleAction("APPROVE")}
                    size="sm"
                  >
                    通过
                  </Button>
                  {hasEditableProps ? (
                    <Button
                      disabled={decisionMutation.isPending}
                      onClick={() => handleAction("EDIT_APPROVE")}
                      size="sm"
                      variant="secondary"
                    >
                      修改参数并通过
                    </Button>
                  ) : null}
                  <Button
                    disabled={decisionMutation.isPending}
                    onClick={() => handleAction("REJECT")}
                    size="sm"
                    variant="danger"
                  >
                    驳回
                  </Button>
                </div>

                <div className="flex items-center gap-2 border-t border-border-subtle pt-3">
                  <Input
                    onChange={(e) => setReassignTarget(e.target.value)}
                    placeholder="转派目标用户 ID"
                    value={reassignTarget}
                  />
                  <Button
                    disabled={
                      decisionMutation.isPending || !reassignTarget.trim()
                    }
                    onClick={() => handleAction("REASSIGN")}
                    size="sm"
                    variant="secondary"
                  >
                    转派
                  </Button>
                </div>
              </>
            ) : null}

            <section className="space-y-2 border-t border-border-subtle pt-3">
              <h3 className="text-xs font-semibold text-text-primary">
                流转历史
              </h3>
              {detail.actions.length === 0 ? (
                <p className="text-xs text-text-tertiary">暂无流转记录。</p>
              ) : (
                <ul className="space-y-1.5 text-xs">
                  {detail.actions.map((act) => (
                    <li
                      className="rounded-md border border-border-subtle bg-canvas px-2.5 py-1.5"
                      key={act.id}
                    >
                      <div className="flex items-center justify-between">
                        <span className="font-medium text-text-primary">
                          {act.action_type} · {act.actor_id}
                        </span>
                        <span className="text-[11px] text-text-tertiary">
                          {act.created_at}
                        </span>
                      </div>
                      {act.comment ? (
                        <p className="mt-1 text-text-secondary">{act.comment}</p>
                      ) : null}
                    </li>
                  ))}
                </ul>
              )}
            </section>
          </div>
        )}
      </SheetContent>
    </Sheet>
  );
}
