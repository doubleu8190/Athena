import { useState } from "react";
import { useNavigate, useParams } from "react-router-dom";

import {
  Badge,
  EmptyState,
  Tabs,
  TabsList,
  TabsTrigger,
} from "../../shared/ui";
import { ApprovalTicketDetailDrawer } from "./ApprovalTicketDetailDrawer";
import { useApprovalInbox } from "./hooks";
import type { ApprovalInboxTab, ApprovalTicketSummary } from "./model";

export function ApprovalsInboxPage() {
  const navigate = useNavigate();
  const { ticketId: routeTicketId } = useParams<{ ticketId?: string }>();
  const [tab, setTab] = useState<ApprovalInboxTab>("pending");
  const [selectedId, setSelectedId] = useState<string | null>(
    routeTicketId ?? null,
  );
  const inboxQuery = useApprovalInbox(tab);

  const activeTicketId = routeTicketId ?? selectedId;
  const items = inboxQuery.data?.items ?? [];

  const handleOpenTicket = (ticket: ApprovalTicketSummary) => {
    setSelectedId(ticket.id);
    navigate(`/approvals/${encodeURIComponent(ticket.id)}`);
  };

  const handleCloseDrawer = () => {
    setSelectedId(null);
    if (routeTicketId) {
      navigate("/approvals");
    }
  };

  return (
    <div className="mx-auto w-full max-w-5xl px-6 py-8">
      <div className="mb-6 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-xl font-semibold text-text-primary">审批待办</h1>
          <p className="mt-1 text-sm text-text-secondary">
            统一处理跨角色工具审批、计划审阅与人工确认票据。
          </p>
        </div>
        {inboxQuery.data && inboxQuery.data.pending_count > 0 ? (
          <Badge variant="warning">
            待处理 {inboxQuery.data.pending_count}
          </Badge>
        ) : null}
      </div>

      <Tabs
        onValueChange={(value) => setTab(value as ApprovalInboxTab)}
        value={tab}
      >
        <TabsList>
          <TabsTrigger value="pending">待我处理</TabsTrigger>
          <TabsTrigger value="initiated">我发起的</TabsTrigger>
          <TabsTrigger value="resolved">已处理</TabsTrigger>
        </TabsList>
      </Tabs>

      <div className="mt-4 space-y-2.5">
        {inboxQuery.isLoading ? (
          <p className="py-8 text-center text-sm text-text-secondary">
            正在加载票据列表…
          </p>
        ) : items.length === 0 ? (
          <EmptyState
            description="当前分类下暂无审批票据。"
            title="暂无记录"
          />
        ) : (
          items.map((ticket) => (
            <button
              className="flex w-full items-center justify-between gap-4 rounded-xl border border-border-subtle bg-canvas px-4 py-3 text-left transition-colors hover:bg-subtle/50"
              key={ticket.id}
              onClick={() => handleOpenTicket(ticket)}
              type="button"
            >
              <div className="min-w-0 space-y-1">
                <div className="flex items-center gap-2">
                  <span className="truncate text-sm font-medium text-text-primary">
                    {ticket.tool_name || ticket.interrupt_type}
                  </span>
                  <Badge variant="neutral">{ticket.interrupt_type}</Badge>
                  {ticket.approval_mode === "ALL" ? (
                    <Badge variant="info">会签</Badge>
                  ) : null}
                </div>
                <p className="truncate text-xs text-text-secondary">
                  {ticket.summary_for_initiator || `票据 ${ticket.id}`}
                </p>
              </div>
              <div className="shrink-0 text-right">
                <Badge
                  variant={ticket.status === "PENDING" ? "warning" : "neutral"}
                >
                  {ticket.status}
                </Badge>
                {ticket.expires_at ? (
                  <p className="mt-1 text-[11px] text-text-tertiary">
                    截止 {ticket.expires_at.slice(0, 19).replace("T", " ")}
                  </p>
                ) : null}
              </div>
            </button>
          ))
        )}
      </div>

      <ApprovalTicketDetailDrawer
        onClose={handleCloseDrawer}
        ticketId={activeTicketId}
      />
    </div>
  );
}
