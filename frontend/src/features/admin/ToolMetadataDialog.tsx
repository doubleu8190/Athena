import { Plus, Sparkles, Trash2 } from "lucide-react";
import {
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";

import {
  getAuthIdentityEpoch,
  isAuthIdentityCurrent,
} from "../../shared/api/client";
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
  Button,
  EMPTY_INLINE_CLASS,
  FIELD_CLASS,
  FIELD_INPUT_CLASS,
  FIELD_TEXTAREA_CLASS,
  FORM_STACK_CLASS,
  ICON_BUTTON_CLASS,
  ICON_BUTTON_DANGER_CLASS,
  InlineAlert,
  MODAL_WIDTH_XL,
  NOTICE_BRAND_CLASS,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  cn,
} from "../../shared/ui";
import { FieldError } from "../../shared/ui/FieldError";
import { Modal } from "../../shared/ui/Modal";
import { adminErrorMessage } from "./errorMessages";
import {
  useGenerateAdminToolResultSummaryTemplateMutation,
  useGenerateAdminToolSummaryTemplateMutation,
  useUpdateAdminToolMetadataMutation,
} from "./hooks";
import {
  APPROVAL_SUMMARY_TEMPLATE_MAX_LENGTH,
  RESULT_SUMMARY_TEMPLATE_MAX_LENGTH,
  TOOL_DISPLAY_NAME_MAX_LENGTH,
  approvalSummaryArgExpression,
  extractToolSchemaParamNames,
  resultSummaryFieldExpression,
  toolMetadataForm,
  validateToolMetadataForm,
  type AdminTool,
  type FieldErrors,
  type ToolMetadataField,
  type ToolMetadataFormValues,
  type ToolParameterLabelRow,
} from "./model";

let labelRowSeq = 0;

function newToolLabelRow(
  prefix: string,
  key = "",
  label = "",
): ToolParameterLabelRow {
  labelRowSeq += 1;
  return {
    id: `${prefix}-${labelRowSeq}`,
    key,
    label,
  };
}

interface ToolLabelEditorSectionProps {
  addLabel: string;
  description: string;
  emptyText: string;
  error?: string;
  errorId: string;
  extraAction?: ReactNode;
  keyLabelPrefix: string;
  keyPlaceholder: string;
  labelPrefix: string;
  labelPlaceholder: string;
  onAdd: () => void;
  onChangeRow: (rowId: string, patch: { key?: string; label?: string }) => void;
  onRemoveRow: (rowId: string) => void;
  pending: boolean;
  removeTitle: string;
  rows: ToolParameterLabelRow[];
  title: string;
  titleId: string;
}

/** 复用于入参白名单（parameter_labels）与出参白名单（result_labels）的键值标签行编辑器。 */
function ToolLabelEditorSection({
  addLabel,
  description,
  emptyText,
  error,
  errorId,
  extraAction,
  keyLabelPrefix,
  keyPlaceholder,
  labelPrefix,
  labelPlaceholder,
  onAdd,
  onChangeRow,
  onRemoveRow,
  pending,
  removeTitle,
  rows,
  title,
  titleId,
}: ToolLabelEditorSectionProps) {
  return (
    <section
      aria-labelledby={titleId}
      className="rounded-[10px] border border-border-default bg-subtle p-[13px]"
    >
      <header className="mb-2.5 flex flex-col items-start justify-between gap-2.5 sm:flex-row sm:items-center">
        <div>
          <h3 className="text-xs font-bold text-text-primary" id={titleId}>
            {title}
          </h3>
          <p className="mt-[3px] text-xs text-text-tertiary">{description}</p>
        </div>
        <div className="flex w-full flex-wrap items-center gap-2 sm:w-auto sm:justify-end">
          {extraAction}
          <Button
            disabled={pending}
            onClick={onAdd}
            size="sm"
            type="button"
            variant="outline"
          >
            <Plus
              aria-hidden="true"
              focusable="false"
              size={13}
              strokeWidth={1.7}
            />
            {addLabel}
          </Button>
        </div>
      </header>

      {rows.length === 0 ? (
        <p className={EMPTY_INLINE_CLASS}>{emptyText}</p>
      ) : (
        <div className="flex flex-col gap-[9px]">
          {rows.map((row, index) => (
            <div
              className="grid grid-cols-[minmax(0,1fr)_auto] items-start gap-2 rounded-[9px] border border-border-default bg-canvas p-2.5 sm:grid-cols-[minmax(0,0.9fr)_minmax(0,1.1fr)_auto] sm:items-end"
              key={row.id}
            >
              <label
                className={cn(FIELD_CLASS, "col-start-1 sm:col-start-auto")}
                htmlFor={`${row.id}-key`}
              >
                <span>
                  {keyLabelPrefix} {index + 1}
                </span>
                <input
                  autoComplete="off"
                  className={FIELD_INPUT_CLASS}
                  id={`${row.id}-key`}
                  onChange={(event) =>
                    onChangeRow(row.id, { key: event.target.value })
                  }
                  placeholder={keyPlaceholder}
                  spellCheck={false}
                  value={row.key}
                />
              </label>
              <label
                className={cn(
                  FIELD_CLASS,
                  "col-start-1 row-start-2 sm:col-start-auto sm:row-start-auto",
                )}
                htmlFor={`${row.id}-label`}
              >
                <span>
                  {labelPrefix} {index + 1}
                </span>
                <input
                  autoComplete="off"
                  className={FIELD_INPUT_CLASS}
                  id={`${row.id}-label`}
                  onChange={(event) =>
                    onChangeRow(row.id, { label: event.target.value })
                  }
                  placeholder={labelPlaceholder}
                  value={row.label}
                />
              </label>
              <button
                aria-label={`${removeTitle} ${row.key || index + 1}`}
                className={cn(
                  ICON_BUTTON_CLASS,
                  ICON_BUTTON_DANGER_CLASS,
                  "col-start-2 row-start-1 mt-[30px] sm:col-start-auto sm:row-start-auto sm:mt-0 sm:mb-[4.5px]",
                )}
                disabled={pending}
                onClick={() => onRemoveRow(row.id)}
                title={removeTitle}
                type="button"
              >
                <Trash2
                  aria-hidden="true"
                  focusable="false"
                  size={15}
                  strokeWidth={1.7}
                />
              </button>
            </div>
          ))}
        </div>
      )}
      <FieldError error={error} id={errorId} />
    </section>
  );
}

interface SummaryTemplateFieldSectionProps {
  canGenerate: boolean;
  error?: string;
  errorId: string;
  fieldLabel: string;
  generateAriaLabel: string;
  generateDisabledTitle: string;
  generateError: string | null;
  generatePending: boolean;
  helpId: string;
  inputId: string;
  insertActionLabel: string;
  maxLength: number;
  onAppendField: (fieldName: string) => void;
  onChange: (nextValue: string) => void;
  onRequestGenerate: () => void;
  pending: boolean;
  placeholder: string;
  rootVar: "args" | "result";
  schemaFields: string[];
  unavailableMessage: string;
  value: string;
}

/** 复用于审批摘要模板（args）与结果摘要模板（result）的受限 Thymeleaf 模板编辑区。 */
function SummaryTemplateFieldSection({
  canGenerate,
  error,
  errorId,
  fieldLabel,
  generateAriaLabel,
  generateDisabledTitle,
  generateError,
  generatePending,
  helpId,
  inputId,
  insertActionLabel,
  maxLength,
  onAppendField,
  onChange,
  onRequestGenerate,
  pending,
  placeholder,
  rootVar,
  schemaFields,
  unavailableMessage,
  value,
}: SummaryTemplateFieldSectionProps) {
  const sampleKey = rootVar === "args" ? "参数名" : "字段名";
  const sampleListKey = rootVar === "args" ? "列表参数" : "列表字段";
  return (
    <>
      <div className={FIELD_CLASS}>
        <div className="flex items-center justify-between gap-2">
          <label htmlFor={inputId}>{fieldLabel}</label>
          <Button
            aria-busy={generatePending || undefined}
            aria-label={generateAriaLabel}
            disabled={pending || generatePending || !canGenerate}
            onClick={onRequestGenerate}
            size="sm"
            title={canGenerate ? undefined : generateDisabledTitle}
            type="button"
            variant="outline"
          >
            <Sparkles
              aria-hidden="true"
              focusable="false"
              size={13}
              strokeWidth={1.7}
            />
            {generatePending ? "生成中…" : "智能生成"}
          </Button>
        </div>
        <textarea
          aria-describedby={error ? errorId : helpId}
          aria-invalid={Boolean(error)}
          className={FIELD_TEXTAREA_CLASS}
          id={inputId}
          maxLength={maxLength}
          onChange={(event) => onChange(event.target.value)}
          placeholder={placeholder}
          rows={3}
          value={value}
        />
        <small id={helpId}>
          使用 Thymeleaf 文本表达式：
          <code>{`[(\${fmt(${rootVar}['${sampleKey}'])})]`}</code>{" "}
          输出格式化后的字段，
          <code>
            {`[# th:if="\${${rootVar}['${sampleKey}'] == true}"]加急[/]`}
          </code>{" "}
          按条件展示，
          <code>
            {`[# th:each="item : \${${rootVar}['${sampleListKey}']}"][(\${fmt(item)})][/]`}
          </code>{" "}
          循环列表；<code>{`{${sampleKey}}`}</code>{" "}
          简写不再解析，纯文本方括号请使用“【】”。留空保存将清空模板（最多{" "}
          {maxLength} 字）。
        </small>
        {!canGenerate ? (
          <p className="text-xs text-text-tertiary" role="status">
            {unavailableMessage}
          </p>
        ) : null}
        {schemaFields.length > 0 ? (
          <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
            <span className="text-xs text-text-tertiary">
              {insertActionLabel}
            </span>
            {schemaFields.map((fieldName) => (
              <button
                className="inline-flex items-center rounded-md border border-border-default bg-subtle px-2 py-0.5 font-mono text-xs text-text-secondary transition-colors hover:border-brand-border hover:bg-brand-subtle hover:text-brand"
                key={fieldName}
                onClick={() => onAppendField(fieldName)}
                type="button"
              >
                {fieldName}
              </button>
            ))}
          </div>
        ) : null}
      </div>
      <FieldError error={error} id={errorId} />
      {generateError ? (
        <InlineAlert size="compact" variant="danger">
          {generateError}
        </InlineAlert>
      ) : null}
    </>
  );
}

export interface ToolMetadataDialogProps {
  onClose: () => void;
  open: boolean;
  tool: AdminTool;
}

export function ToolMetadataDialog({
  onClose,
  open,
  tool,
}: ToolMetadataDialogProps) {
  const formId = useId();
  const [values, setValues] = useState<ToolMetadataFormValues>(() =>
    toolMetadataForm(tool),
  );
  const [errors, setErrors] = useState<FieldErrors<ToolMetadataField>>({});
  const [requestError, setRequestError] = useState<string | null>(null);
  const [generateError, setGenerateError] = useState<string | null>(null);
  const [generateResultError, setGenerateResultError] = useState<string | null>(
    null,
  );
  const [confirmGenerateTarget, setConfirmGenerateTarget] = useState<
    "approval" | "result" | null
  >(null);
  const submitLock = useRef(false);
  const generateLock = useRef(false);
  const generateResultLock = useRef(false);
  const generateAbortRef = useRef<AbortController | null>(null);
  const generateResultAbortRef = useRef<AbortController | null>(null);
  const mutation = useUpdateAdminToolMetadataMutation(tool.tool_id);
  const { reset: resetMutation } = mutation;
  const pending = mutation.isPending;
  const generateMutation = useGenerateAdminToolSummaryTemplateMutation(
    tool.tool_id,
  );
  const { reset: resetGenerateMutation } = generateMutation;
  const generatePending = generateMutation.isPending;
  const generateResultMutation =
    useGenerateAdminToolResultSummaryTemplateMutation(tool.tool_id);
  const { reset: resetGenerateResultMutation } = generateResultMutation;
  const generateResultPending = generateResultMutation.isPending;

  const schemaParamNames = useMemo(
    () => extractToolSchemaParamNames(tool.input_schema),
    [tool.input_schema],
  );
  const schemaResultFieldNames = useMemo(
    () => extractToolSchemaParamNames(tool.output_schema),
    [tool.output_schema],
  );
  const canGenerateTemplate =
    Boolean(tool.description.trim()) || schemaParamNames.length > 0;
  const canGenerateResultTemplate = schemaResultFieldNames.length > 0;

  useEffect(() => {
    if (open) {
      setValues(toolMetadataForm(tool));
      setErrors({});
      setRequestError(null);
      setGenerateError(null);
      setGenerateResultError(null);
      setConfirmGenerateTarget(null);
      resetMutation();
      resetGenerateMutation();
      resetGenerateResultMutation();
      submitLock.current = false;
      generateLock.current = false;
      generateResultLock.current = false;
      generateAbortRef.current?.abort();
      generateAbortRef.current = null;
      generateResultAbortRef.current?.abort();
      generateResultAbortRef.current = null;
    }
    return () => {
      generateAbortRef.current?.abort();
      generateAbortRef.current = null;
      generateResultAbortRef.current?.abort();
      generateResultAbortRef.current = null;
    };
  }, [
    open,
    resetGenerateMutation,
    resetGenerateResultMutation,
    resetMutation,
    tool,
  ]);

  const missingSchemaParams = useMemo(() => {
    const existingKeys = new Set(
      values.parameter_labels.map((row) => row.key.trim()).filter(Boolean),
    );
    return schemaParamNames.filter((name) => !existingKeys.has(name));
  }, [schemaParamNames, values.parameter_labels]);
  const missingSchemaResultFields = useMemo(() => {
    const existingKeys = new Set(
      values.result_labels.map((row) => row.key.trim()).filter(Boolean),
    );
    return schemaResultFieldNames.filter((name) => !existingKeys.has(name));
  }, [schemaResultFieldNames, values.result_labels]);

  const close = () => {
    if (!pending) {
      generateAbortRef.current?.abort();
      generateResultAbortRef.current?.abort();
      onClose();
    }
  };

  const handleImportSchemaParams = () => {
    if (missingSchemaParams.length === 0) {
      return;
    }
    setValues((current) => ({
      ...current,
      parameter_labels: [
        ...current.parameter_labels,
        ...missingSchemaParams.map((name) =>
          newToolLabelRow("tool-param", name, ""),
        ),
      ],
    }));
    setErrors((current) => ({ ...current, parameter_labels: undefined }));
    setRequestError(null);
  };

  const handleImportSchemaResults = () => {
    if (missingSchemaResultFields.length === 0) {
      return;
    }
    setValues((current) => ({
      ...current,
      result_labels: [
        ...current.result_labels,
        ...missingSchemaResultFields.map((name) =>
          newToolLabelRow("tool-result", name, ""),
        ),
      ],
    }));
    setErrors((current) => ({ ...current, result_labels: undefined }));
    setRequestError(null);
  };

  const addLabelRow = (field: "parameter_labels" | "result_labels") => {
    const prefix = field === "parameter_labels" ? "tool-param" : "tool-result";
    setValues((current) => ({
      ...current,
      [field]: [...current[field], newToolLabelRow(prefix)],
    }));
    setErrors((current) => ({ ...current, [field]: undefined }));
    setRequestError(null);
  };

  const updateLabelRow = (
    field: "parameter_labels" | "result_labels",
    rowId: string,
    patch: { key?: string; label?: string },
  ) => {
    setValues((current) => ({
      ...current,
      [field]: current[field].map((item) =>
        item.id === rowId ? { ...item, ...patch } : item,
      ),
    }));
    setErrors((current) => ({ ...current, [field]: undefined }));
    setRequestError(null);
  };

  const removeLabelRow = (
    field: "parameter_labels" | "result_labels",
    rowId: string,
  ) => {
    setValues((current) => ({
      ...current,
      [field]: current[field].filter((item) => item.id !== rowId),
    }));
    setErrors((current) => ({ ...current, [field]: undefined }));
    setRequestError(null);
  };

  const handleAppendPlaceholder = (
    target: "approval" | "result",
    fieldName: string,
  ) => {
    const placeholder =
      target === "approval"
        ? approvalSummaryArgExpression(fieldName)
        : resultSummaryFieldExpression(fieldName);
    const formField =
      target === "approval"
        ? "approval_summary_template"
        : "result_summary_template";
    setValues((current) => {
      const currentText = current[formField];
      const separator =
        currentText && !/\s$/u.test(currentText) ? " " : "";
      return {
        ...current,
        [formField]: `${currentText}${separator}${placeholder}`,
      };
    });
    setErrors((current) => ({
      ...current,
      [formField]: undefined,
    }));
    if (target === "approval") {
      setGenerateError(null);
    } else {
      setGenerateResultError(null);
    }
    setRequestError(null);
  };

  const handleSubmit = async () => {
    if (
      submitLock.current ||
      pending ||
      generatePending ||
      generateResultPending
    ) {
      return;
    }
    setGenerateError(null);
    setGenerateResultError(null);
    const result = validateToolMetadataForm(values);
    setErrors(result.errors);
    if (!result.input) {
      return;
    }
    submitLock.current = true;
    setRequestError(null);
    try {
      await mutation.mutateAsync({
        identityEpoch: getAuthIdentityEpoch(),
        input: result.input,
      });
      onClose();
    } catch (failure) {
      setRequestError(adminErrorMessage(failure));
    } finally {
      submitLock.current = false;
    }
  };

  const runGenerate = async (target: "approval" | "result") => {
    const isApproval = target === "approval";
    const lockRef = isApproval ? generateLock : generateResultLock;
    const abortRef = isApproval ? generateAbortRef : generateResultAbortRef;
    const canGenerate = isApproval
      ? canGenerateTemplate
      : canGenerateResultTemplate;
    const targetPending = isApproval ? generatePending : generateResultPending;
    if (lockRef.current || pending || targetPending || !canGenerate) {
      return;
    }
    const identityEpoch = getAuthIdentityEpoch();
    lockRef.current = true;
    if (isApproval) {
      setGenerateError(null);
    } else {
      setGenerateResultError(null);
    }
    setRequestError(null);
    const controller = new AbortController();
    abortRef.current = controller;
    try {
      const result = isApproval
        ? await generateMutation.mutateAsync({
            identityEpoch,
            signal: controller.signal,
          })
        : await generateResultMutation.mutateAsync({
            identityEpoch,
            signal: controller.signal,
          });
      if (controller.signal.aborted || !isAuthIdentityCurrent(identityEpoch)) {
        return;
      }
      if (typeof result.template !== "string") {
        const fallback = isApproval
          ? "智能生成审批摘要模板失败，请稍后重试或手动编写。"
          : "智能生成结果摘要模板失败，请稍后重试或手动编写。";
        if (isApproval) {
          setGenerateError(fallback);
        } else {
          setGenerateResultError(fallback);
        }
        return;
      }
      const template = result.template;
      const formField = isApproval
        ? "approval_summary_template"
        : "result_summary_template";
      setValues((current) => ({
        ...current,
        [formField]: template,
      }));
      setErrors((current) => ({
        ...current,
        [formField]: undefined,
      }));
    } catch (failure) {
      if (
        controller.signal.aborted ||
        (failure instanceof Error && failure.name === "AbortError")
      ) {
        return;
      }
      if (!isAuthIdentityCurrent(identityEpoch)) {
        return;
      }
      const message = adminErrorMessage(failure);
      if (isApproval) {
        setGenerateError(message);
      } else {
        setGenerateResultError(message);
      }
    } finally {
      if (abortRef.current === controller) {
        abortRef.current = null;
        lockRef.current = false;
      }
    }
  };

  const handleRequestGenerate = (target: "approval" | "result") => {
    const isApproval = target === "approval";
    const canGenerate = isApproval
      ? canGenerateTemplate
      : canGenerateResultTemplate;
    const targetPending = isApproval ? generatePending : generateResultPending;
    if (pending || targetPending || !canGenerate) {
      return;
    }
    if (isApproval) {
      setGenerateError(null);
    } else {
      setGenerateResultError(null);
    }
    const existingText = isApproval
      ? values.approval_summary_template
      : values.result_summary_template;
    if (existingText.trim()) {
      setConfirmGenerateTarget(target);
      return;
    }
    void runGenerate(target);
  };

  const fieldId = (name: string) => `${formId}-${name}`;

  return (
    <Modal
      closeDisabled={pending}
      description={`配置工具 ${tool.remote_name}（${tool.function_name}）在审批卡片与工具列表中的业务展示信息。`}
      footer={
        <>
          <Button
            disabled={pending}
            onClick={close}
            type="button"
            variant="outline"
          >
            取消
          </Button>
          <Button
            disabled={pending || generatePending || generateResultPending}
            form={formId}
            type="submit"
            variant="primary"
          >
            {pending ? "正在保存…" : "保存业务展示"}
          </Button>
        </>
      }
      onClose={close}
      open={open}
      panelClassName={MODAL_WIDTH_XL}
      title="编辑工具业务展示"
    >
      <form
        className={FORM_STACK_CLASS}
        id={formId}
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          void handleSubmit();
        }}
      >
        <fieldset
          className={cn(FORM_STACK_CLASS, "m-0 border-0 p-0")}
          disabled={pending}
        >
          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("side-effect-level")}>
              副作用等级（评测隔离）
            </label>
            <Select
              disabled={pending}
              onValueChange={(next) => {
                setValues((current) => ({
                  ...current,
                  side_effect_level:
                    next === "READ_ONLY" || next === "WRITE" ? next : "UNKNOWN",
                }));
              }}
              value={values.side_effect_level}
            >
              <SelectTrigger id={fieldId("side-effect-level")}>
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="UNKNOWN">
                  未标注（UNKNOWN · 评测默认拦截）
                </SelectItem>
                <SelectItem value="READ_ONLY">
                  只读（READ_ONLY · 评测 READ_ONLY_LIVE 放行）
                </SelectItem>
                <SelectItem value="WRITE">
                  写操作（WRITE · 评测必须 Mock）
                </SelectItem>
              </SelectContent>
            </Select>
          </div>
          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("display-name")}>中文展示名（可选）</label>
            <input
              aria-describedby={
                errors.display_name
                  ? fieldId("display-name-error")
                  : fieldId("display-name-help")
              }
              aria-invalid={Boolean(errors.display_name)}
              autoComplete="off"
              className={FIELD_INPUT_CLASS}
              data-autofocus
              id={fieldId("display-name")}
              maxLength={TOOL_DISPLAY_NAME_MAX_LENGTH}
              onChange={(event) => {
                setValues((current) => ({
                  ...current,
                  display_name: event.target.value,
                }));
                setErrors((current) => ({
                  ...current,
                  display_name: undefined,
                }));
                setRequestError(null);
              }}
              placeholder="例如：创建报销审批单"
              value={values.display_name}
            />
            <small id={fieldId("display-name-help")}>
              留空保存将清空中文展示名，并回退显示远端工具名（最多{" "}
              {TOOL_DISPLAY_NAME_MAX_LENGTH} 字）。
            </small>
          </div>
          <FieldError
            error={errors.display_name}
            id={fieldId("display-name-error")}
          />

          <SummaryTemplateFieldSection
            canGenerate={canGenerateTemplate}
            error={errors.approval_summary_template}
            errorId={fieldId("summary-template-error")}
            fieldLabel="审批摘要模板（可选）"
            generateAriaLabel="智能生成审批摘要模板"
            generateDisabledTitle="缺少工具描述与参数 Schema，无法生成"
            generateError={generateError}
            generatePending={generatePending}
            helpId={fieldId("summary-template-help")}
            inputId={fieldId("summary-template")}
            insertActionLabel="点击插入参数输出表达式："
            maxLength={APPROVAL_SUMMARY_TEMPLATE_MAX_LENGTH}
            onAppendField={(paramName) =>
              handleAppendPlaceholder("approval", paramName)
            }
            onChange={(nextValue) => {
              setValues((current) => ({
                ...current,
                approval_summary_template: nextValue,
              }));
              setErrors((current) => ({
                ...current,
                approval_summary_template: undefined,
              }));
              setGenerateError(null);
              setRequestError(null);
            }}
            onRequestGenerate={() => handleRequestGenerate("approval")}
            pending={pending}
            placeholder="例如：向 [(${fmt(args['payee'])})] 发起 [(${fmt(args['amount'])})] 元付款"
            rootVar="args"
            schemaFields={schemaParamNames}
            unavailableMessage="缺少工具描述与参数 Schema，无法自动生成"
            value={values.approval_summary_template}
          />

          <ToolLabelEditorSection
            addLabel="添加参数"
            description="将工具入参键名映射为审批卡片与步骤详情中的中文标签，并同时作为普通用户的入参展示白名单；仅已配置字段会向普通用户展示，未配置参数将自动隐藏。"
            emptyText="暂未配置参数中文标签。可点击“添加参数”或从 Schema 一键带入。"
            error={errors.parameter_labels}
            errorId={fieldId("param-labels-error")}
            extraAction={
              schemaParamNames.length > 0 ? (
                <Button
                  disabled={pending || missingSchemaParams.length === 0}
                  onClick={handleImportSchemaParams}
                  size="sm"
                  type="button"
                  variant="outline"
                >
                  <Sparkles
                    aria-hidden="true"
                    focusable="false"
                    size={13}
                    strokeWidth={1.7}
                  />
                  一键带入 Schema 参数
                </Button>
              ) : null
            }
            keyLabelPrefix="参数键名"
            keyPlaceholder="例如：payee"
            labelPrefix="中文标签"
            labelPlaceholder="例如：收款人"
            onAdd={() => addLabelRow("parameter_labels")}
            onChangeRow={(rowId, patch) =>
              updateLabelRow("parameter_labels", rowId, patch)
            }
            onRemoveRow={(rowId) => removeLabelRow("parameter_labels", rowId)}
            pending={pending}
            removeTitle="移除参数"
            rows={values.parameter_labels}
            title="参数中文标签"
            titleId={fieldId("param-labels-title")}
          />

          <SummaryTemplateFieldSection
            canGenerate={canGenerateResultTemplate}
            error={errors.result_summary_template}
            errorId={fieldId("result-summary-template-error")}
            fieldLabel="结果摘要模板（可选）"
            generateAriaLabel="智能生成结果摘要模板"
            generateDisabledTitle="缺少结果字段 Schema，无法自动生成"
            generateError={generateResultError}
            generatePending={generateResultPending}
            helpId={fieldId("result-summary-template-help")}
            inputId={fieldId("result-summary-template")}
            insertActionLabel="点击插入结果字段输出表达式："
            maxLength={RESULT_SUMMARY_TEMPLATE_MAX_LENGTH}
            onAppendField={(fieldName) =>
              handleAppendPlaceholder("result", fieldName)
            }
            onChange={(nextValue) => {
              setValues((current) => ({
                ...current,
                result_summary_template: nextValue,
              }));
              setErrors((current) => ({
                ...current,
                result_summary_template: undefined,
              }));
              setGenerateResultError(null);
              setRequestError(null);
            }}
            onRequestGenerate={() => handleRequestGenerate("result")}
            pending={pending}
            placeholder="例如：审批单号：[(${fmt(result['order_no'])})]，状态：[(${fmt(result['status'])})]"
            rootVar="result"
            schemaFields={schemaResultFieldNames}
            unavailableMessage="缺少结果字段 Schema，无法自动生成"
            value={values.result_summary_template}
          />

          <ToolLabelEditorSection
            addLabel="添加结果字段"
            description="默认隐藏全部原始出参；仅已配置字段会从工具返回的结构化结果中按白名单向普通用户展示。"
            emptyText="暂未配置可展示结果字段，默认隐藏全部原始出参。可点击“添加结果字段”或从 Schema 一键带入。"
            error={errors.result_labels}
            errorId={fieldId("result-labels-error")}
            extraAction={
              schemaResultFieldNames.length > 0 ? (
                <Button
                  disabled={pending || missingSchemaResultFields.length === 0}
                  onClick={handleImportSchemaResults}
                  size="sm"
                  type="button"
                  variant="outline"
                >
                  <Sparkles
                    aria-hidden="true"
                    focusable="false"
                    size={13}
                    strokeWidth={1.7}
                  />
                  一键带入 Schema 结果字段
                </Button>
              ) : null
            }
            keyLabelPrefix="结果字段键名"
            keyPlaceholder="例如：order_no"
            labelPrefix="结果中文标签"
            labelPlaceholder="例如：审批单号"
            onAdd={() => addLabelRow("result_labels")}
            onChangeRow={(rowId, patch) =>
              updateLabelRow("result_labels", rowId, patch)
            }
            onRemoveRow={(rowId) => removeLabelRow("result_labels", rowId)}
            pending={pending}
            removeTitle="移除结果字段"
            rows={values.result_labels}
            title="可展示结果字段（出参白名单）"
            titleId={fieldId("result-labels-title")}
          />
        </fieldset>

        {pending ? (
          <p className={NOTICE_BRAND_CLASS} role="status">
            正在保存工具业务展示元信息…
          </p>
        ) : null}
        {requestError ? (
          <InlineAlert size="compact" variant="danger">
            {requestError}
          </InlineAlert>
        ) : null}
      </form>
      <AlertDialog
        onOpenChange={(nextOpen) => {
          if (!nextOpen) {
            setConfirmGenerateTarget(null);
          }
        }}
        open={confirmGenerateTarget !== null}
      >
        <AlertDialogContent
          data-modal-escape-owner={
            confirmGenerateTarget !== null ? "self" : undefined
          }
          onKeyDown={(event) => {
            if (event.key === "Escape") {
              event.preventDefault();
              setConfirmGenerateTarget(null);
            }
          }}
        >
          <AlertDialogHeader>
            <AlertDialogTitle>
              {confirmGenerateTarget === "result"
                ? "覆盖已有结果摘要模板"
                : "覆盖已有审批摘要模板"}
            </AlertDialogTitle>
            <AlertDialogDescription>
              {confirmGenerateTarget === "result"
                ? "当前输入框已有结果摘要模板内容，智能生成后将覆盖现有内容。是否继续？"
                : "当前输入框已有审批摘要模板内容，智能生成后将覆盖现有内容。是否继续？"}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>取消</AlertDialogCancel>
            <AlertDialogAction
              onClick={() => {
                if (confirmGenerateTarget) {
                  void runGenerate(confirmGenerateTarget);
                }
                setConfirmGenerateTarget(null);
              }}
            >
              继续生成
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </Modal>
  );
}
