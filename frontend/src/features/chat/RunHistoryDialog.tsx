import { useInfiniteQuery, type InfiniteData, type QueryKey } from "@tanstack/react-query";

import { formatDateTime } from "../../shared/lib/format";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "../../shared/ui";
import { listRuns } from "./api";
import { RUN_STATUS_LABELS, type RunListResponse } from "./model";
import { chatKeys } from "./queryKeys";
import { ReasoningAccordion } from "./ReasoningAccordion";

export function RunHistoryDialog({
  open,
  onOpenChange,
  sessionId,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  sessionId: string;
}) {
  const history = useInfiniteQuery<RunListResponse, Error, InfiniteData<RunListResponse>, QueryKey, string>({
    enabled: open,
    getNextPageParam: (page) => page.next_cursor ?? undefined,
    initialPageParam: "",
    queryFn: ({ pageParam }) => listRuns(sessionId, 15, pageParam || undefined),
    queryKey: chatKeys.runHistory(sessionId),
  });
  const runs = history.data?.pages.flatMap((page) => page.items) ?? [];

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>执行历史</DialogTitle>
          <DialogDescription>查看本次会话中各次任务的状态和已保存的思考过程。</DialogDescription>
        </DialogHeader>
        <DialogBody className="space-y-3 overflow-y-auto">
          {history.isPending ? <p className="text-sm text-text-secondary">正在加载执行历史…</p> : null}
          {history.isError ? (
            <Button onClick={() => void history.refetch()} size="xs" variant="outline">
              重试加载执行历史
            </Button>
          ) : null}
          {!history.isPending && !history.isError && runs.length === 0 ? (
            <p className="text-sm text-text-secondary">本会话还没有执行记录。</p>
          ) : null}
          {runs.map((run) => (
            <section className="space-y-2 rounded-lg border border-border-subtle p-3" key={run.id}>
              <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
                <span className="font-medium">{RUN_STATUS_LABELS[run.status]}</span>
                <time className="text-text-secondary" dateTime={run.created_at}>{formatDateTime(run.created_at)}</time>
              </div>
              {run.has_reasoning ? (
                <ReasoningAccordion hasReasoning runId={run.id} sessionId={sessionId} />
              ) : null}
            </section>
          ))}
          {history.hasNextPage ? (
            <Button disabled={history.isFetching} onClick={() => void history.fetchNextPage()} size="xs" variant="outline">
              加载更早记录
            </Button>
          ) : null}
        </DialogBody>
      </DialogContent>
    </Dialog>
  );
}
