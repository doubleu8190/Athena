import {
  FileImage,
  FileSpreadsheet,
  FileText,
  Layers,
} from "lucide-react";
import { useEffect, useState } from "react";

import { formatBytes, formatDateTime } from "../../shared/lib/format";
import {
  Badge,
  Button,
  InlineAlert,
  NOTICE_BRAND_CLASS,
  Sheet,
  SheetBody,
  SheetContent,
  SheetDescription,
  SheetFooter,
  SheetHeader,
  SheetTitle,
  TEXT_BUTTON_CLASS,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from "../../shared/ui";
import { EmptyState } from "../../shared/ui/EmptyState";
import { MarkdownContent } from "../../shared/ui/MarkdownContent";
import { downloadKnowledgeSource } from "./api";
import { formatKnowledgeLocators } from "./display";
import { knowledgeErrorMessage, versionErrorMessage } from "./errorMessages";
import { useKnowledgeVersionChunks } from "./hooks";
import { KnowledgePagination } from "./KnowledgePagination";
import { KnowledgeSourceButton } from "./KnowledgeSourceButton";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import {
  formatKnowledgeSourceBadge,
  resolveKnowledgePreviewKind,
  type KnowledgeDocument,
  type KnowledgeVersion,
} from "./model";

const CHUNKS_PAGE_SIZE = 20;

interface KnowledgeDocumentPreviewSheetProps {
  baseId: string;
  document: KnowledgeDocument | null;
  onOpenChange: (open: boolean) => void;
  open: boolean;
  version: KnowledgeVersion | null;
}

type SourcePreviewState =
  | { kind: "idle" }
  | { kind: "loading" }
  | { kind: "error"; message: string }
  | { kind: "blob"; url: string }
  | { kind: "text"; text: string };

async function readBlobAsText(blob: Blob): Promise<string> {
  if (typeof blob.text === "function") {
    return blob.text();
  }
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () =>
      resolve(typeof reader.result === "string" ? reader.result : "");
    reader.onerror = () => reject(new Error("无法读取文档文本内容。"));
    reader.readAsText(blob, "utf-8");
  });
}

export function KnowledgeDocumentPreviewSheet({
  baseId,
  document,
  onOpenChange,
  open,
  version,
}: KnowledgeDocumentPreviewSheetProps) {
  const [activeTab, setActiveTab] = useState<"content" | "chunks">("content");
  const [markdownMode, setMarkdownMode] = useState<"rendered" | "raw">(
    "rendered",
  );
  const [chunksPage, setChunksPage] = useState(1);
  const [reloadNonce, setReloadNonce] = useState(0);
  const [sourceState, setSourceState] = useState<SourcePreviewState>({
    kind: "idle",
  });

  const activeVersion = version ?? document?.latest_version ?? null;
  const documentId = document?.id ?? "";
  const activeVersionId = activeVersion?.id ?? "";
  const previewKind = resolveKnowledgePreviewKind(
    activeVersion,
    document?.title,
  );
  const sourceBadge = formatKnowledgeSourceBadge(activeVersion);
  const needsSourceFetch =
    open &&
    Boolean(documentId && activeVersionId) &&
    activeTab === "content" &&
    (previewKind === "image" ||
      previewKind === "pdf" ||
      previewKind === "markdown" ||
      previewKind === "text");

  const chunksEnabled =
    open &&
    Boolean(document && activeVersion) &&
    activeVersion?.status === "ready" &&
    (activeTab === "chunks" ||
      (activeTab === "content" && previewKind === "office"));

  const chunksQuery = useKnowledgeVersionChunks(
    baseId,
    document?.id ?? "",
    activeVersion?.id ?? "",
    { page: chunksPage, pageSize: CHUNKS_PAGE_SIZE },
    chunksEnabled,
  );

  useEffect(() => {
    setActiveTab("content");
    setMarkdownMode("rendered");
    setChunksPage(1);
  }, [document?.id, activeVersion?.id, open]);

  useEffect(() => {
    if (!needsSourceFetch || !documentId || !activeVersionId) {
      setSourceState({ kind: "idle" });
      return;
    }

    let cancelled = false;
    let createdObjectUrl: string | null = null;
    setSourceState({ kind: "loading" });

    void downloadKnowledgeSource(baseId, documentId, activeVersionId)
      .then(async (downloaded) => {
        if (cancelled) {
          return;
        }
        if (previewKind === "image" || previewKind === "pdf") {
          createdObjectUrl = URL.createObjectURL(downloaded.blob);
          setSourceState({ kind: "blob", url: createdObjectUrl });
          return;
        }
        const text = await readBlobAsText(downloaded.blob);
        if (!cancelled) {
          setSourceState({ kind: "text", text });
        }
      })
      .catch((failure: unknown) => {
        if (!cancelled) {
          setSourceState({
            kind: "error",
            message: knowledgeErrorMessage(failure),
          });
        }
      });

    return () => {
      cancelled = true;
      if (createdObjectUrl) {
        URL.revokeObjectURL(createdObjectUrl);
      }
    };
  }, [
    activeVersionId,
    baseId,
    documentId,
    needsSourceFetch,
    previewKind,
    reloadNonce,
  ]);

  const HeaderIcon =
    previewKind === "image"
      ? FileImage
      : previewKind === "office"
        ? FileSpreadsheet
        : FileText;

  return (
    <Sheet onOpenChange={onOpenChange} open={open && Boolean(document)}>
      <SheetContent
        className="w-[740px] max-w-[95vw]"
        data-testid="knowledge-preview-sheet"
        side="right"
      >
        {document ? (
          <>
            <SheetHeader>
              <SheetTitle className="flex min-w-0 items-center gap-2 pr-2">
                <HeaderIcon
                  aria-hidden="true"
                  className="h-4 w-4 shrink-0 text-brand"
                />
                <span className="min-w-0 truncate" title={document.title}>
                  {document.title}
                </span>
              </SheetTitle>
              <SheetDescription asChild>
                <div className="flex flex-wrap items-center gap-2 text-xs text-text-secondary">
                  <KnowledgeStateBadge state={activeVersion?.status ?? null} />
                  {sourceBadge ? (
                    <Badge variant="neutral">{sourceBadge}</Badge>
                  ) : null}
                  {activeVersion?.source_size_bytes !== null &&
                  activeVersion?.source_size_bytes !== undefined ? (
                    <span className="font-mono tabular-nums text-text-tertiary">
                      {formatBytes(activeVersion.source_size_bytes)}
                    </span>
                  ) : null}
                  {activeVersion ? (
                    <span className="font-mono text-text-tertiary">
                      版本创建于 {formatDateTime(activeVersion.created_at)}
                    </span>
                  ) : null}
                </div>
              </SheetDescription>
            </SheetHeader>

            <div className="flex shrink-0 items-center justify-between gap-3 border-b border-border-subtle px-5 py-2.5">
              <Tabs
                onValueChange={(nextValue) => {
                  setActiveTab(nextValue === "chunks" ? "chunks" : "content");
                }}
                value={activeTab}
                variant="segmented"
              >
                <TabsList aria-label="文档预览视图">
                  <TabsTrigger value="content">内容预览</TabsTrigger>
                  <TabsTrigger value="chunks">
                    <Layers
                      aria-hidden="true"
                      className="h-3.5 w-3.5"
                      strokeWidth={1.7}
                    />
                    检索分片
                    {activeVersion?.status === "ready"
                      ? `（${activeVersion.chunk_count}）`
                      : ""}
                  </TabsTrigger>
                </TabsList>
              </Tabs>

              {activeTab === "content" &&
              previewKind === "markdown" &&
              sourceState.kind === "text" ? (
                <div
                  aria-label="Markdown 展示模式"
                  className="flex items-center gap-1 rounded-lg border border-border-default bg-subtle p-0.5"
                  role="group"
                >
                  <button
                    aria-pressed={markdownMode === "rendered"}
                    className="rounded-md px-2 py-1 text-xs font-medium text-text-secondary aria-[pressed=true]:bg-canvas aria-[pressed=true]:text-text-primary aria-[pressed=true]:shadow-xs"
                    onClick={() => setMarkdownMode("rendered")}
                    type="button"
                  >
                    渲染
                  </button>
                  <button
                    aria-pressed={markdownMode === "raw"}
                    className="rounded-md px-2 py-1 text-xs font-medium text-text-secondary aria-[pressed=true]:bg-canvas aria-[pressed=true]:text-text-primary aria-[pressed=true]:shadow-xs"
                    onClick={() => setMarkdownMode("raw")}
                    type="button"
                  >
                    纯文本
                  </button>
                </div>
              ) : null}
            </div>

            <SheetBody className="flex flex-col gap-3">
              {!activeVersion ? (
                <EmptyState
                  compact
                  description="该文档当前没有可预览的版本记录。"
                  icon="book"
                  title="暂无版本"
                />
              ) : (
                <Tabs
                  className="flex min-h-0 flex-1 flex-col"
                  value={activeTab}
                >
                  <TabsContent className="mt-0 flex-1" value="content">
                    {previewKind === "office" ? (
                      <div className="flex flex-col gap-3">
                        <InlineAlert
                          description="Office 文档当前展示后端解析后的文本分片，完整排版与图表请点击下方「下载原件」在本地打开查看。"
                          title="解析文本预览"
                          variant="info"
                        />
                        {activeVersion.status === "ready" ? (
                          <ChunkListContent
                            error={chunksQuery.error}
                            isError={chunksQuery.isError}
                            isPending={chunksQuery.isPending}
                            items={chunksQuery.data?.items ?? []}
                            onPageChange={setChunksPage}
                            onRetry={() => void chunksQuery.refetch()}
                            page={chunksPage}
                            pageSize={
                              chunksQuery.data?.page_size ?? CHUNKS_PAGE_SIZE
                            }
                            total={chunksQuery.data?.total ?? 0}
                          />
                        ) : (
                          <VersionNotReadyNotice version={activeVersion} />
                        )}
                      </div>
                    ) : previewKind === "unknown" ? (
                      <InlineAlert
                        description="该文件格式暂不支持在线预览，请点击下方「下载原件」在本地打开查看。"
                        title="暂不支持在线预览"
                        variant="info"
                      />
                    ) : sourceState.kind === "loading" ||
                      sourceState.kind === "idle" ? (
                      <p className={NOTICE_BRAND_CLASS} role="status">
                        正在加载预览内容…
                      </p>
                    ) : sourceState.kind === "error" ? (
                      <InlineAlert
                        action={
                          <button
                            className={TEXT_BUTTON_CLASS}
                            onClick={() =>
                              setReloadNonce((current) => current + 1)
                            }
                            type="button"
                          >
                            重试
                          </button>
                        }
                        size="compact"
                        variant="danger"
                      >
                        {sourceState.message}
                      </InlineAlert>
                    ) : previewKind === "image" &&
                      sourceState.kind === "blob" ? (
                      <div className="flex min-h-[240px] items-center justify-center rounded-lg border border-border-default bg-subtle p-4">
                        <img
                          alt={document.title}
                          className="max-h-[68vh] max-w-full rounded object-contain"
                          src={sourceState.url}
                        />
                      </div>
                    ) : previewKind === "pdf" &&
                      sourceState.kind === "blob" ? (
                      <iframe
                        className="h-[68vh] w-full rounded-lg border border-border-default bg-subtle"
                        src={sourceState.url}
                        title={document.title}
                      />
                    ) : previewKind === "markdown" &&
                      sourceState.kind === "text" &&
                      markdownMode === "rendered" ? (
                      <div className="rounded-lg border border-border-default bg-canvas p-4">
                        <MarkdownContent text={sourceState.text} />
                      </div>
                    ) : sourceState.kind === "text" ? (
                      <pre className="m-0 overflow-x-auto rounded-lg border border-border-default bg-subtle p-4 font-sans text-sm leading-[1.7] whitespace-pre-wrap break-words text-text-primary">
                        {sourceState.text}
                      </pre>
                    ) : null}
                  </TabsContent>

                  <TabsContent className="mt-0 flex-1" value="chunks">
                    {activeVersion.status === "ready" ? (
                      <ChunkListContent
                        error={chunksQuery.error}
                        isError={chunksQuery.isError}
                        isPending={chunksQuery.isPending}
                        items={chunksQuery.data?.items ?? []}
                        onPageChange={setChunksPage}
                        onRetry={() => void chunksQuery.refetch()}
                        page={chunksPage}
                        pageSize={
                          chunksQuery.data?.page_size ?? CHUNKS_PAGE_SIZE
                        }
                        total={chunksQuery.data?.total ?? 0}
                      />
                    ) : (
                      <VersionNotReadyNotice version={activeVersion} />
                    )}
                  </TabsContent>
                </Tabs>
              )}
            </SheetBody>

            <SheetFooter className="justify-between">
              <span className="truncate text-xs text-text-tertiary">
                {activeVersion?.source_filename ?? "纯文本资料"}
              </span>
              <div className="flex flex-wrap items-center gap-2">
                {activeVersion ? (
                  <KnowledgeSourceButton
                    baseId={baseId}
                    documentId={document.id}
                    versionId={activeVersion.id}
                  />
                ) : null}
                <Button
                  onClick={() => onOpenChange(false)}
                  size="sm"
                  type="button"
                  variant="outline"
                >
                  关闭
                </Button>
              </div>
            </SheetFooter>
          </>
        ) : null}
      </SheetContent>
    </Sheet>
  );
}

function VersionNotReadyNotice({ version }: { version: KnowledgeVersion }) {
  if (version.status === "failed") {
    return (
      <InlineAlert
        description={versionErrorMessage(version.error_code)}
        title="该版本处理失败，暂无可展示的分片"
        variant="danger"
      />
    );
  }
  return (
    <InlineAlert
      description="后端正在解析并生成检索分片，完成后即可在此查看。"
      title="版本尚未就绪"
      variant="info"
    />
  );
}

interface ChunkListContentProps {
  error: unknown;
  isError: boolean;
  isPending: boolean;
  items: Array<{
    content: string;
    id: string;
    locator: Record<string, unknown>;
    ordinal: number;
  }>;
  onPageChange: (page: number) => void;
  onRetry: () => void;
  page: number;
  pageSize: number;
  total: number;
}

function ChunkListContent({
  error,
  isError,
  isPending,
  items,
  onPageChange,
  onRetry,
  page,
  pageSize,
  total,
}: ChunkListContentProps) {
  if (isPending) {
    return (
      <p className={NOTICE_BRAND_CLASS} role="status">
        正在加载检索分片…
      </p>
    );
  }
  if (isError) {
    return (
      <InlineAlert
        action={
          <button
            className={TEXT_BUTTON_CLASS}
            onClick={onRetry}
            type="button"
          >
            重试
          </button>
        }
        size="compact"
        variant="danger"
      >
        {knowledgeErrorMessage(error)}
      </InlineAlert>
    );
  }
  if (items.length === 0) {
    return (
      <EmptyState
        compact
        description="该版本未生成任何检索分片。"
        icon="book"
        title="暂无分片"
      />
    );
  }
  return (
    <div className="flex flex-col gap-2.5">
      {items.map((chunk) => (
        <article
          className="rounded-lg border border-border-default bg-canvas p-3"
          key={chunk.id}
        >
          <header className="mb-1.5 flex flex-wrap items-center justify-between gap-2">
            <Badge className="font-mono tabular-nums" variant="neutral">
              #{chunk.ordinal + 1}
            </Badge>
            <span className="font-mono text-xs text-text-tertiary">
              {formatKnowledgeLocators([chunk.locator])}
            </span>
          </header>
          <pre className="m-0 font-sans text-xs leading-[1.7] whitespace-pre-wrap break-words text-text-primary">
            {chunk.content}
          </pre>
        </article>
      ))}
      <KnowledgePagination
        ariaLabel="分片分页"
        className="rounded-lg border border-border-default"
        itemUnit="个分片"
        onPageChange={onPageChange}
        page={page}
        pageSize={pageSize}
        total={total}
      />
    </div>
  );
}
