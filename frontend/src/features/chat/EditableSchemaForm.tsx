import { Lock } from "lucide-react";
import { useMemo } from "react";

import { Input, Textarea } from "../../shared/ui";

interface SchemaProperty {
  description?: string;
  title?: string;
  type?: string;
}

export interface EditableSchemaFormProps {
  editableSchema: Record<string, unknown>;
  originalArguments: Record<string, unknown>;
  value: Record<string, unknown>;
  onChange: (next: Record<string, unknown>) => void;
  disabled?: boolean;
}

function readProperties(
  schema: Record<string, unknown>,
): Record<string, SchemaProperty> {
  const raw = schema.properties;
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return {};
  }
  return raw as Record<string, SchemaProperty>;
}

/**
 * 基于 editable_schema 动态渲染可编辑参数表单。
 * 未出现在 editable_schema.properties 中的原始参数标记为系统锁定只读项。
 */
export function EditableSchemaForm({
  disabled = false,
  editableSchema,
  onChange,
  originalArguments,
  value,
}: EditableSchemaFormProps) {
  const properties = useMemo(
    () => readProperties(editableSchema),
    [editableSchema],
  );
  const editableKeys = Object.keys(properties);
  const lockedKeys = Object.keys(originalArguments).filter(
    (key) => !(key in properties),
  );

  const updateField = (key: string, nextVal: unknown) => {
    onChange({
      ...value,
      [key]: nextVal,
    });
  };

  if (editableKeys.length === 0 && lockedKeys.length === 0) {
    return (
      <p className="text-xs text-text-tertiary">该票据无可编辑字段。</p>
    );
  }

  return (
    <div className="space-y-3">
      {lockedKeys.length > 0 ? (
        <div className="rounded-lg border border-border-subtle bg-subtle/50 p-3">
          <div className="mb-2 flex items-center gap-1.5 text-xs font-medium text-text-secondary">
            <Lock aria-hidden="true" className="h-3.5 w-3.5" />
            <span>系统锁定字段（不可修改）</span>
          </div>
          <dl className="grid grid-cols-1 gap-1.5 text-xs sm:grid-cols-2">
            {lockedKeys.map((key) => (
              <div className="flex items-center justify-between gap-2" key={key}>
                <dt className="font-mono text-text-tertiary">{key}</dt>
                <dd className="truncate font-mono text-text-primary">
                  {String(originalArguments[key] ?? "")}
                </dd>
              </div>
            ))}
          </dl>
        </div>
      ) : null}

      {editableKeys.map((key) => {
        const meta = properties[key] ?? {};
        const label = meta.title || key;
        const fieldVal = key in value ? value[key] : originalArguments[key];
        const fieldType = meta.type ?? "string";

        if (fieldType === "array" || fieldType === "object") {
          const textVal =
            typeof fieldVal === "string"
              ? fieldVal
              : JSON.stringify(fieldVal ?? (fieldType === "array" ? [] : {}), null, 2);
          return (
            <label className="block space-y-1" key={key}>
              <span className="text-xs font-medium text-text-primary">
                {label}
              </span>
              {meta.description ? (
                <p className="text-[11px] text-text-tertiary">
                  {meta.description}
                </p>
              ) : null}
              <Textarea
                className="font-mono text-xs"
                disabled={disabled}
                onChange={(e) => {
                  const raw = e.target.value;
                  try {
                    updateField(key, JSON.parse(raw));
                  } catch {
                    updateField(key, raw);
                  }
                }}
                rows={4}
                value={textVal}
              />
            </label>
          );
        }

        if (fieldType === "number" || fieldType === "integer") {
          return (
            <label className="block space-y-1" key={key}>
              <span className="text-xs font-medium text-text-primary">
                {label}
              </span>
              {meta.description ? (
                <p className="text-[11px] text-text-tertiary">
                  {meta.description}
                </p>
              ) : null}
              <Input
                disabled={disabled}
                onChange={(e) => {
                  const n = Number(e.target.value);
                  updateField(key, Number.isFinite(n) ? n : e.target.value);
                }}
                type="number"
                value={fieldVal === undefined || fieldVal === null ? "" : String(fieldVal)}
              />
            </label>
          );
        }

        return (
          <label className="block space-y-1" key={key}>
            <span className="text-xs font-medium text-text-primary">
              {label}
            </span>
            {meta.description ? (
              <p className="text-[11px] text-text-tertiary">
                {meta.description}
              </p>
            ) : null}
            <Input
              disabled={disabled}
              onChange={(e) => updateField(key, e.target.value)}
              type="text"
              value={fieldVal === undefined || fieldVal === null ? "" : String(fieldVal)}
            />
          </label>
        );
      })}
    </div>
  );
}
