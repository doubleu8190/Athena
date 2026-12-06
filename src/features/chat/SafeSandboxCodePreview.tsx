import { ChevronDown, Code2 } from "lucide-react";
import { useState } from "react";

import { Badge, cn } from "../../shared/ui";
import type { SafeSandboxApprovalProjection } from "./model";

const COLLAPSED_MAX_LINES = 12;
const COLLAPSED_MAX_CHARS = 500;

interface SafeSandboxCodePreviewProps {
  projection: SafeSandboxApprovalProjection;
}

/**
 * 沙盒即时脚本完整代码审阅器：
 * - 完整保留服务端下发的换行、缩进与制表符，绝不在 500 字符处截断真实脚本；
 * - 长脚本默认展示前 12 行（或前 500 字符）并提供无障碍「展开完整代码」入口；
 * - 展示 SHA-256 指纹前缀，与审批提交时携带的 expected_script_sha256 强绑定。
 */
export function SafeSandboxCodePreview({
  projection,
}: SafeSandboxCodePreviewProps) {
  const [expanded, setExpanded] = useState(false);

  const lines = projection.script.split("\n");
  const isCollapsible =
    lines.length > COLLAPSED_MAX_LINES ||
    projection.script.length > COLLAPSED_MAX_CHARS;

  let displayedCode = projection.script;
  if (isCollapsible && !expanded) {
    const slicedLines = lines.slice(0, COLLAPSED_MAX_LINES).join("\n");
    displayedCode =
      slicedLines.length > COLLAPSED_MAX_CHARS
        ? slicedLines.slice(0, COLLAPSED_MAX_CHARS)
        : slicedLines;
  }

  const shortHash = projection.script_sha256
    ? projection.script_sha256.slice(0, 12)
    : "";

  return (
    <div className="space-y-2 rounded-lg border border-warning-border/70 bg-canvas/95 p-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2">
          <span className="inline-flex items-center gap-1 text-xs font-semibold text-text-primary">
            <Code2 aria-hidden="true" className="h-3.5 w-3.5 text-warning" />
            待执行脚本代码
          </span>
          <Badge variant="neutral">{projection.runtime}</Badge>
          <span className="text-[11px] text-text-tertiary tabular-nums">
            共 {projection.line_count} 行 · {projection.char_count} 字符
          </span>
          {shortHash ? (
            <span
              className="font-mono text-[11px] text-text-tertiary"
              title={`SHA-256: ${projection.script_sha256}`}
            >
              SHA-256: {shortHash}
            </span>
          ) : null}
        </div>

        {isCollapsible ? (
          <button
            aria-expanded={expanded}
            className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-xs font-medium text-warning transition-colors hover:bg-warning-bg focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring-focus"
            data-compact-control="true"
            onClick={() => setExpanded((value) => !value)}
            type="button"
          >
            <ChevronDown
              aria-hidden="true"
              className={cn(
                "h-3.5 w-3.5 transition-transform duration-150",
                expanded && "rotate-180",
              )}
            />
            {expanded
              ? "收起完整代码"
              : `展开完整代码（共 ${projection.line_count} 行）`}
          </button>
        ) : null}
      </div>

      <pre className="max-h-96 overflow-auto rounded-md border border-border-subtle bg-subtle/80 p-3 font-mono text-xs leading-relaxed whitespace-pre text-text-primary">
        <code>{displayedCode}</code>
      </pre>

      {isCollapsible && !expanded ? (
        <p className="text-[11px] text-text-tertiary">
          当前为预览片段，点击上方「展开完整代码」可审阅全部{" "}
          {projection.line_count} 行脚本。审批决定将与完整脚本的 SHA-256
          签名绑定。
        </p>
      ) : null}
    </div>
  );
}
