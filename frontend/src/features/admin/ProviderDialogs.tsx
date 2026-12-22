import { useEffect, useId, useMemo, useRef, useState } from "react";

import {
  Button,
  CHECKBOX_INPUT_CLASS,
  CHECKBOX_LABEL_CLASS,
  CONFIRM_COPY_CLASS,
  FIELD_CLASS,
  FIELD_INPUT_CLASS,
  FORM_STACK_CLASS,
  InlineAlert,
  MODAL_WIDTH_LG,
  NOTICE_BRAND_CLASS,
  TEXT_BUTTON_CLASS,
  cn,
} from "../../shared/ui";
import { FieldError } from "../../shared/ui/FieldError";
import { Modal } from "../../shared/ui/Modal";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "../../shared/ui/Select";
import { protocolLabel } from "./display";
import {
  adminErrorMessage,
  isProviderVersionConflict,
} from "./errorMessages";
import {
  useCreateLlmProviderMutation,
  useDeleteLlmProviderMutation,
  useUpdateLlmProviderMutation,
} from "./hooks";
import {
  defaultProviderForm,
  providerForm,
  validateProviderCreateForm,
  validateProviderEditForm,
  type FieldErrors,
  type LlmProvider,
  type LlmProviderCreateResponse,
  type LlmProviderDriver,
  type LlmProviderField,
  type LlmProviderFormValues,
} from "./model";

interface ProviderFormDialogProps {
  drivers: LlmProviderDriver[];
  onClose: () => void;
  onCreated?: (response: LlmProviderCreateResponse) => void;
  onRefreshProviders?: () => Promise<unknown>;
  open: boolean;
  provider?: LlmProvider | null;
}

function ProviderFormDialog({
  drivers,
  onClose,
  onCreated,
  onRefreshProviders,
  open,
  provider,
}: ProviderFormDialogProps) {
  const editing = Boolean(provider);
  const formId = useId();
  const defaultDriverKey = drivers[0]?.key ?? "";
  const [values, setValues] = useState<LlmProviderFormValues>(() =>
    provider ? providerForm(provider) : defaultProviderForm(defaultDriverKey),
  );
  const [errors, setErrors] = useState<FieldErrors<LlmProviderField>>({});
  const [requestError, setRequestError] = useState<string | null>(null);
  const [versionConflict, setVersionConflict] = useState(false);
  const [loadedVersionKey, setLoadedVersionKey] = useState<string | null>(null);
  const submitLock = useRef(false);

  const createMutation = useCreateLlmProviderMutation();
  const updateMutation = useUpdateLlmProviderMutation(provider?.id ?? "");
  const { reset: resetCreateMutation } = createMutation;
  const { reset: resetUpdateMutation } = updateMutation;
  const pending = createMutation.isPending || updateMutation.isPending;

  const selectedDriver = useMemo(
    () => drivers.find((d) => d.key === values.driver_key),
    [drivers, values.driver_key],
  );

  useEffect(() => {
    if (!open) {
      setLoadedVersionKey(null);
      submitLock.current = false;
      return;
    }
    setErrors({});
    setRequestError(null);
    setVersionConflict(false);
    resetCreateMutation();
    resetUpdateMutation();
    submitLock.current = false;
    if (!provider) {
      setValues(defaultProviderForm(defaultDriverKey));
      setLoadedVersionKey("create");
    }
  }, [defaultDriverKey, open, provider, resetCreateMutation, resetUpdateMutation]);

  useEffect(() => {
    if (!open || !provider) {
      return;
    }
    const nextKey = `${provider.id}:${provider.version}`;
    if (loadedVersionKey !== nextKey) {
      setValues(providerForm(provider));
      setLoadedVersionKey(nextKey);
      setErrors({});
      setRequestError(null);
      setVersionConflict(false);
    }
  }, [loadedVersionKey, open, provider]);

  const close = () => {
    if (!pending) {
      onClose();
    }
  };

  const update = <Field extends LlmProviderField>(
    field: Field,
    value: LlmProviderFormValues[Field],
  ) => {
    setValues((current) => ({ ...current, [field]: value }));
    setErrors((current) => ({ ...current, [field]: undefined }));
    setRequestError(null);
  };

  const handleRefreshLatest = async () => {
    setRequestError(null);
    setVersionConflict(false);
    setLoadedVersionKey(null);
    if (onRefreshProviders) {
      await onRefreshProviders();
    }
  };

  const handleSubmit = async () => {
    if (submitLock.current || pending) {
      return;
    }
    if (editing && provider) {
      const result = validateProviderEditForm(
        values,
        selectedDriver,
        provider.version,
      );
      setErrors(result.errors);
      if (!result.input) {
        return;
      }
      submitLock.current = true;
      setRequestError(null);
      setVersionConflict(false);
      try {
        await updateMutation.mutateAsync(result.input);
        onClose();
      } catch (failure) {
        if (isProviderVersionConflict(failure)) {
          setVersionConflict(true);
        }
        setRequestError(adminErrorMessage(failure));
      } finally {
        submitLock.current = false;
      }
      return;
    }

    const result = validateProviderCreateForm(values, selectedDriver);
    setErrors(result.errors);
    if (!result.input) {
      return;
    }
    submitLock.current = true;
    setRequestError(null);
    try {
      const response = await createMutation.mutateAsync(result.input);
      onCreated?.(response);
      onClose();
    } catch (failure) {
      setRequestError(adminErrorMessage(failure));
    } finally {
      submitLock.current = false;
    }
  };

  const fieldId = (name: string) => `${formId}-${name}`;
  const defaultBaseUrlHint = selectedDriver
    ? selectedDriver.default_base_urls[selectedDriver.default_protocol] ??
      Object.values(selectedDriver.default_base_urls)[0] ??
      ""
    : "";

  return (
    <Modal
      closeDisabled={pending}
      description={
        editing
          ? "修改供应商名称、服务端点或轮换 API Key。留空 API Key 将保留原加密凭据。"
          : "登记上游 LLM 供应商与 API Key；保存后该供应商下所有模型将共用此凭据与端点。"
      }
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
            disabled={pending || (!editing && drivers.length === 0)}
            form={formId}
            type="submit"
            variant="primary"
          >
            {pending
              ? editing
                ? "正在保存修改…"
                : "正在注册供应商…"
              : editing
                ? "保存修改"
                : "注册供应商"}
          </Button>
        </>
      }
      onClose={close}
      open={open}
      panelClassName={MODAL_WIDTH_LG}
      title={editing ? `编辑供应商「${provider?.name ?? ""}」` : "注册 LLM 供应商"}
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
            <label htmlFor={fieldId("name")}>供应商名称</label>
            <input
              aria-describedby={
                errors.name ? fieldId("name-error") : undefined
              }
              aria-invalid={Boolean(errors.name)}
              autoComplete="off"
              className={FIELD_INPUT_CLASS}
              data-autofocus
              id={fieldId("name")}
              onChange={(event) => update("name", event.target.value)}
              placeholder="例如：OpenCode Go 生产环境"
              value={values.name}
            />
            <FieldError error={errors.name} id={fieldId("name-error")} />
          </div>

          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("driver_key")}>供应商驱动</label>
            <Select
              disabled={pending || editing}
              onValueChange={(value) => update("driver_key", value)}
              value={values.driver_key}
            >
              <SelectTrigger
                aria-label="供应商驱动"
                id={fieldId("driver_key")}
              >
                <SelectValue placeholder="请选择供应商驱动" />
              </SelectTrigger>
              <SelectContent>
                {drivers.map((driver) => (
                  <SelectItem key={driver.key} value={driver.key}>
                    {driver.display_name}（{driver.key}）
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
            {selectedDriver ? (
              <small>
                支持协议：
                {selectedDriver.supported_protocols
                  .map((p) => protocolLabel(p))
                  .join(" / ")}
                {selectedDriver.auth_hint
                  ? ` · ${selectedDriver.auth_hint}`
                  : ""}
              </small>
            ) : null}
            <FieldError
              error={errors.driver_key}
              id={fieldId("driver_key-error")}
            />
          </div>

          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("api_key")}>
              {editing ? "API Key（可选，留空保留原加密凭据）" : "API Key"}
            </label>
            <input
              aria-describedby={
                errors.api_key ? fieldId("api_key-error") : fieldId("api_key-help")
              }
              aria-invalid={Boolean(errors.api_key)}
              autoComplete="off"
              className={FIELD_INPUT_CLASS}
              id={fieldId("api_key")}
              onChange={(event) => update("api_key", event.target.value)}
              placeholder={editing ? "留空保留原加密凭据" : undefined}
              spellCheck={false}
              type="password"
              value={values.api_key}
            />
            <small id={fieldId("api_key-help")}>
              {editing
                ? "留空不提交该字段；输入新值将轮换此供应商下所有模型的调用凭据。"
                : "API Key 加密存储，创建后不会再次回显。"}
            </small>
            <FieldError error={errors.api_key} id={fieldId("api_key-error")} />
          </div>

          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("base_url")}>
              {selectedDriver?.requires_base_url
                ? "HTTPS Base URL（必填）"
                : "HTTPS Base URL（可选，留空使用驱动默认值）"}
            </label>
            <input
              aria-describedby={
                errors.base_url
                  ? fieldId("base_url-error")
                  : fieldId("base_url-help")
              }
              aria-invalid={Boolean(errors.base_url)}
              autoComplete="url"
              className={FIELD_INPUT_CLASS}
              id={fieldId("base_url")}
              onChange={(event) => update("base_url", event.target.value)}
              placeholder={defaultBaseUrlHint || "https://api.example.com/v1"}
              value={values.base_url}
            />
            <small id={fieldId("base_url-help")}>
              {editing
                ? "修改 Base URL 将级联生效于该供应商下所有模型配置。"
                : defaultBaseUrlHint
                  ? `驱动默认地址：${defaultBaseUrlHint}`
                  : "必须使用 HTTPS，不能包含账号、查询参数或 URL 片段。"}
            </small>
            <FieldError error={errors.base_url} id={fieldId("base_url-error")} />
          </div>

          <div className={FIELD_CLASS}>
            <label htmlFor={fieldId("catalog_base_url")}>
              模型目录拉取地址 Catalog Base URL（可选）
            </label>
            <input
              aria-describedby={
                errors.catalog_base_url
                  ? fieldId("catalog_base_url-error")
                  : undefined
              }
              aria-invalid={Boolean(errors.catalog_base_url)}
              autoComplete="url"
              className={FIELD_INPUT_CLASS}
              id={fieldId("catalog_base_url")}
              onChange={(event) =>
                update("catalog_base_url", event.target.value)
              }
              placeholder={
                selectedDriver?.default_catalog_base_url ??
                "留空复用 Base URL 或驱动默认目录地址"
              }
              value={values.catalog_base_url}
            />
            <FieldError
              error={errors.catalog_base_url}
              id={fieldId("catalog_base_url-error")}
            />
          </div>

          {!editing ? (
            <label className={CHECKBOX_LABEL_CLASS}>
              <input
                checked={values.auto_sync_models}
                className={CHECKBOX_INPUT_CLASS}
                onChange={(event) =>
                  update("auto_sync_models", event.target.checked)
                }
                type="checkbox"
              />
              <span>注册后自动同步上游模型目录</span>
            </label>
          ) : null}
        </fieldset>

        {editing && provider ? (
          <p className="text-xs leading-[1.65] text-text-tertiary">
            本次提交的 expected_version：{provider.version}
          </p>
        ) : null}
        {pending ? (
          <p className={NOTICE_BRAND_CLASS} role="status">
            {editing ? "正在保存供应商配置…" : "正在注册供应商…"}
          </p>
        ) : null}
        {requestError ? (
          <InlineAlert
            action={
              versionConflict ? (
                <button
                  className={TEXT_BUTTON_CLASS}
                  onClick={() => void handleRefreshLatest()}
                  type="button"
                >
                  刷新最新配置
                </button>
              ) : undefined
            }
            size="compact"
            variant="danger"
          >
            {requestError}
          </InlineAlert>
        ) : null}
      </form>
    </Modal>
  );
}

interface ProviderCreateDialogProps {
  drivers: LlmProviderDriver[];
  onClose: () => void;
  onCreated: (response: LlmProviderCreateResponse) => void;
  open: boolean;
}

export function ProviderCreateDialog({
  drivers,
  onClose,
  onCreated,
  open,
}: ProviderCreateDialogProps) {
  return (
    <ProviderFormDialog
      drivers={drivers}
      onClose={onClose}
      onCreated={onCreated}
      open={open}
    />
  );
}

interface ProviderEditDialogProps {
  drivers: LlmProviderDriver[];
  onClose: () => void;
  onRefreshProviders: () => Promise<unknown>;
  open: boolean;
  provider: LlmProvider;
}

export function ProviderEditDialog({
  drivers,
  onClose,
  onRefreshProviders,
  open,
  provider,
}: ProviderEditDialogProps) {
  return (
    <ProviderFormDialog
      drivers={drivers}
      onClose={onClose}
      onRefreshProviders={onRefreshProviders}
      open={open}
      provider={provider}
    />
  );
}

interface DeleteProviderDialogProps {
  onClose: () => void;
  open: boolean;
  provider: LlmProvider;
}

export function DeleteProviderDialog({
  onClose,
  open,
  provider,
}: DeleteProviderDialogProps) {
  const [requestError, setRequestError] = useState<string | null>(null);
  const mutation = useDeleteLlmProviderMutation();
  const { reset: resetMutation } = mutation;

  useEffect(() => {
    if (open) {
      setRequestError(null);
      resetMutation();
    }
  }, [open, provider.id, resetMutation]);

  const close = () => {
    if (!mutation.isPending) {
      onClose();
    }
  };

  const handleDelete = async () => {
    setRequestError(null);
    try {
      await mutation.mutateAsync(provider.id);
      onClose();
    } catch (failure) {
      setRequestError(adminErrorMessage(failure));
    }
  };

  return (
    <Modal
      closeDisabled={mutation.isPending}
      description="删除供应商将同时删除其下所有模型配置。"
      footer={
        <>
          <Button
            disabled={mutation.isPending}
            onClick={close}
            type="button"
            variant="outline"
          >
            取消
          </Button>
          <Button
            disabled={mutation.isPending}
            onClick={() => void handleDelete()}
            type="button"
            variant="danger"
          >
            {mutation.isPending ? "正在删除…" : "确认删除"}
          </Button>
        </>
      }
      onClose={close}
      open={open}
      title={`删除供应商「${provider.name}」`}
    >
      <p className={CONFIRM_COPY_CLASS}>
        确认删除供应商 <code>{provider.name}</code>（当前包含 {provider.total_models} 个模型）吗？若其下存在被系统默认模型、压缩策略或活跃子智能体引用的模型，后端将拒绝删除。
      </p>
      {requestError ? (
        <div className="mt-3">
          <InlineAlert size="compact" variant="danger">
            {requestError}
          </InlineAlert>
        </div>
      ) : null}
    </Modal>
  );
}
