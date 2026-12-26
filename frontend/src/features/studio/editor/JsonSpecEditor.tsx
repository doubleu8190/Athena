import { useEffect, useState } from "react";

import { Button } from "../../../shared/ui/Button";
import type { GraphSpec } from "../types";

export interface JsonSpecEditorProps {
  spec: GraphSpec;
  readOnly?: boolean;
  onApply: (nextSpec: GraphSpec) => void;
}

export function JsonSpecEditor({
  spec,
  readOnly = false,
  onApply,
}: JsonSpecEditorProps) {
  const [text, setText] = useState(() => JSON.stringify(spec, null, 2));
  const [parseError, setParseError] = useState<string | null>(null);

  useEffect(() => {
    setText(JSON.stringify(spec, null, 2));
    setParseError(null);
  }, [spec]);

  function handleApply() {
    try {
      const parsed = JSON.parse(text) as GraphSpec;
      setParseError(null);
      onApply(parsed);
    } catch (err) {
      setParseError(err instanceof Error ? err.message : "JSON 解析失败");
    }
  }

  return (
    <div className="flex h-full flex-col gap-2 rounded-xl border border-border-subtle bg-canvas p-3">
      <div className="flex items-center justify-between">
        <span className="text-xs font-semibold text-text-primary">
          GraphSpec JSON 源码
        </span>
        {!readOnly && (
          <Button onClick={handleApply} size="sm" variant="secondary">
            同步到画布
          </Button>
        )}
      </div>
      {parseError && (
        <div
          className="rounded-lg border border-red-200 bg-red-50 px-2.5 py-1.5 text-xs text-red-700"
          role="alert"
        >
          {parseError}
        </div>
      )}
      <textarea
        aria-label="GraphSpec JSON"
        className="min-h-[380px] flex-1 rounded-lg border border-border-subtle bg-surface-subtle/30 p-3 font-mono text-xs text-text-primary"
        onChange={(e) => setText(e.target.value)}
        readOnly={readOnly}
        value={text}
      />
    </div>
  );
}
