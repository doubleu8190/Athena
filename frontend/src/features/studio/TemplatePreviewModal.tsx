import { X } from "lucide-react";

import { Badge } from "../../shared/ui/Badge";
import { Button } from "../../shared/ui/Button";
import { GraphCanvas } from "./editor/GraphCanvas";
import { summarizeTemplate } from "./templates";
import type { StudioGraphTemplate } from "./types";

export interface TemplatePreviewModalProps {
  template: StudioGraphTemplate;
  onClose: () => void;
  onUseTemplate: (template: StudioGraphTemplate) => void;
}

export function TemplatePreviewModal({
  template,
  onClose,
  onUseTemplate,
}: TemplatePreviewModalProps) {
  const summary = summarizeTemplate(template);

  return (
    <div
      aria-labelledby="template-preview-title"
      aria-modal="true"
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4"
      role="dialog"
    >
      <div className="flex max-h-[90vh] w-full max-w-4xl flex-col overflow-hidden rounded-2xl border border-border-subtle bg-canvas shadow-xl">
        <div className="flex items-start justify-between gap-3 border-b border-border-subtle px-5 py-4">
          <div>
            <div className="flex flex-wrap items-center gap-2">
              <h2
                className="text-sm font-semibold text-text-primary"
                id="template-preview-title"
              >
                {template.name}
              </h2>
              <Badge variant="neutral">{summary.nodeCount} 节点</Badge>
              {summary.patternTags.map((tag) => (
                <Badge key={tag} variant="brand">
                  {tag}
                </Badge>
              ))}
            </div>
            <p className="mt-1 text-xs text-text-secondary">
              {template.description}
            </p>
          </div>
          <button
            aria-label="关闭预览"
            className="rounded-lg p-1 text-text-secondary hover:bg-surface-subtle hover:text-text-primary"
            onClick={onClose}
            type="button"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="grid min-h-0 flex-1 grid-cols-1 gap-4 overflow-y-auto p-5 lg:grid-cols-[1fr_260px]">
          <div className="min-h-[360px]">
            <GraphCanvas compact readOnly spec={template.spec} />
          </div>

          <div className="flex flex-col gap-4 text-xs">
            <section>
              <div className="mb-1.5 font-medium text-text-primary">
                状态通道（Channels）
              </div>
              {summary.channelNames.length === 0 ? (
                <div className="text-text-secondary">无显式通道</div>
              ) : (
                <div className="flex flex-wrap gap-1.5">
                  {summary.channelNames.map((name) => (
                    <span
                      className="rounded-md bg-surface-subtle px-2 py-0.5 font-mono text-[11px] text-text-secondary"
                      key={name}
                    >
                      {name}
                    </span>
                  ))}
                </div>
              )}
            </section>

            <section>
              <div className="mb-1.5 font-medium text-text-primary">
                节点说明
              </div>
              <ul className="flex flex-col gap-2">
                {template.spec.nodes.map((node) => (
                  <li
                    className="rounded-lg border border-border-subtle bg-surface-subtle/30 px-2.5 py-2"
                    key={node.id}
                  >
                    <div className="font-medium text-text-primary">
                      {node.label || node.id}
                    </div>
                    <div className="mt-0.5 font-mono text-[10px] text-text-secondary">
                      {node.id} · {node.type}
                    </div>
                  </li>
                ))}
              </ul>
            </section>
          </div>
        </div>

        <div className="flex justify-end gap-2 border-t border-border-subtle px-5 py-3">
          <Button onClick={onClose} size="sm" variant="secondary">
            关闭
          </Button>
          <Button onClick={() => onUseTemplate(template)} size="sm">
            基于此模板创建
          </Button>
        </div>
      </div>
    </div>
  );
}
