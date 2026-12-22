import type { ApiSchemas } from "../../shared/api/client";
import {
  CONTROL_CHARACTER_PATTERN,
  DEFAULT_HTTPS_URL_MAX_LENGTH,
  parseInteger,
  parseRatio,
  unicodeLength,
  validateHttpsUrl,
  type FieldErrors,
} from "./modelShared";

export const PROVIDER_NAME_MAX_LENGTH = 120;
export const MODEL_PROFILE_NAME_MAX_LENGTH = 120;
export const MODEL_BASE_URL_MAX_LENGTH = DEFAULT_HTTPS_URL_MAX_LENGTH;
export const MODEL_NAME_MAX_LENGTH = 200;
export const SCENARIO_LABEL_MAX_LENGTH = 64;
export const SCENARIO_DESCRIPTION_MAX_LENGTH = 255;
export const API_KEY_MAX_LENGTH = 16_384;
export const CONTEXT_WINDOW_TOKEN_LIMIT_MAX = 1_048_576;
export const OUTPUT_TOKEN_LIMIT_MAX = 1_000_000;
export const TIMEOUT_SECONDS_MAX = 3_600;
export const MAX_CONCURRENCY = 128;
export const MAX_RPM_LIMIT = 100_000;

// 直连 OpenAPI 管理端供应商、模型配置与上下文压缩策略契约。
export type LlmProtocol = ApiSchemas["LlmProtocol"];
export const LLM_PROTOCOLS: readonly LlmProtocol[] = [
  "chat_completions",
  "anthropic_messages",
] as const;

export type LlmProviderDriver = ApiSchemas["LlmProviderDriverResponse"];
export type LlmProviderDriverListResponse =
  ApiSchemas["LlmProviderDriverListResponse"];
export type LlmProvider = ApiSchemas["LlmProviderResponse"];
export type LlmProviderListResponse = ApiSchemas["LlmProviderListResponse"];
export type LlmProviderCreateInput = ApiSchemas["LlmProviderCreateRequest"];
export type LlmProviderUpdateInput = ApiSchemas["LlmProviderUpdateRequest"];
export type LlmProviderSyncSummary = ApiSchemas["LlmProviderSyncSummary"];
export type LlmProviderCreateResponse = ApiSchemas["LlmProviderCreateResponse"];

export type ModelProfile = ApiSchemas["ModelProfileResponse"];
export type TokenizerEncoding = ModelProfile["tokenizer_encoding"];
export const TOKENIZER_ENCODINGS: readonly TokenizerEncoding[] = [
  "o200k_base",
  "cl100k_base",
] as const;

export type ModelProfileListResponse = ApiSchemas["ModelProfileListResponse"];
export type ModelProfileCreateInput = ApiSchemas["ModelProfileCreateRequest"];
export type ModelProfileUpdateInput = ApiSchemas["ModelProfileUpdateRequest"];
export type CompressionPolicy = ApiSchemas["CompressionPolicyResponse"];
export type CompressionPolicyInput = ApiSchemas["CompressionPolicyRequest"];

export interface ModelProfileListParams {
  providerId?: string | null;
  enabled?: boolean | null;
}

export interface LlmProviderFormValues {
  name: string;
  driver_key: string;
  api_key: string;
  base_url: string;
  catalog_base_url: string;
  auto_sync_models: boolean;
}

export type LlmProviderField = keyof LlmProviderFormValues;

export interface ModelProfileFormValues {
  provider_id: string;
  name: string;
  protocol: LlmProtocol;
  model: string;
  context_window_tokens: string;
  tokenizer_encoding: TokenizerEncoding;
  supports_stream: boolean;
  supports_tools: boolean;
  supports_parallel_tool_calls: boolean;
  supports_vision: boolean;
  visible_to_users: boolean;
  scenario_label: string;
  scenario_description: string;
  max_output_tokens: string;
  request_timeout_seconds: string;
  execution_timeout_seconds: string;
  max_concurrency: string;
  max_rpm: string;
  temperature: string;
}

export type ModelProfileField = keyof ModelProfileFormValues;

export interface CompressionPolicyFormValues {
  compression_model_profile_id: string;
  trigger_tokens: string;
  trigger_ratio: string;
  target_ratio: string;
  recent_ratio: string;
  recent_token_cap: string;
  summary_ratio: string;
  summary_token_cap: string;
}

export type CompressionPolicyField = keyof CompressionPolicyFormValues;

interface CompressionBudgetInput {
  trigger_tokens: number | null;
  trigger_ratio?: number | null;
  target_ratio?: number | null;
  recent_ratio: number | null;
  recent_token_cap: number | null;
  summary_ratio: number | null;
  summary_token_cap: number | null;
}

export interface CompressionPolicyBudgets {
  recent: number | null;
  summary: number | null;
}

function validateApiKey(apiKey: string): string | undefined {
  const apiKeyPayloadBytes = new TextEncoder().encode(
    JSON.stringify({ api_key: apiKey }),
  ).length;
  if (
    !apiKey ||
    apiKey.includes("\0") ||
    apiKeyPayloadBytes > API_KEY_MAX_LENGTH
  ) {
    return "API Key 不能为空、不能包含 NUL 字符，且加密内容不能超过 16 KiB。";
  }
  return undefined;
}

/** 校验供应商创建/编辑表单（创建必填 API Key；编辑留空保留原加密凭据）。 */
function validateProviderFields(
  values: LlmProviderFormValues,
  driver: LlmProviderDriver | undefined,
  mode: "create" | "edit",
): {
  errors: FieldErrors<LlmProviderField>;
  name: string;
  apiKey: string;
  baseUrl: string | null;
  catalogBaseUrl: string | null;
} {
  const errors: FieldErrors<LlmProviderField> = {};
  const name = values.name.trim();
  const apiKey = values.api_key.trim();
  const baseUrlRaw = values.base_url.trim();
  const catalogBaseUrlRaw = values.catalog_base_url.trim();

  if (
    !name ||
    unicodeLength(name) > PROVIDER_NAME_MAX_LENGTH ||
    CONTROL_CHARACTER_PATTERN.test(name)
  ) {
    errors.name = "供应商名称需为 1–120 个字符，且不能包含控制字符。";
  }

  if (mode === "create" && !values.driver_key.trim()) {
    errors.driver_key = "请选择供应商驱动。";
  }

  if (mode === "create" || apiKey.length > 0) {
    const keyError = validateApiKey(apiKey);
    if (keyError) {
      errors.api_key = keyError;
    }
  }

  if (driver?.requires_base_url && !baseUrlRaw) {
    errors.base_url = "当前驱动必须填写 HTTPS Base URL。";
  } else if (baseUrlRaw) {
    const urlError = validateHttpsUrl(baseUrlRaw, MODEL_BASE_URL_MAX_LENGTH);
    if (urlError) {
      errors.base_url = urlError;
    }
  }

  if (catalogBaseUrlRaw) {
    const catalogUrlError = validateHttpsUrl(
      catalogBaseUrlRaw,
      MODEL_BASE_URL_MAX_LENGTH,
    );
    if (catalogUrlError) {
      errors.catalog_base_url = catalogUrlError;
    }
  }

  return {
    errors,
    name,
    apiKey,
    baseUrl: baseUrlRaw || null,
    catalogBaseUrl: catalogBaseUrlRaw || null,
  };
}

export function validateProviderCreateForm(
  values: LlmProviderFormValues,
  driver: LlmProviderDriver | undefined,
): {
  errors: FieldErrors<LlmProviderField>;
  input: LlmProviderCreateInput | null;
} {
  const result = validateProviderFields(values, driver, "create");
  if (Object.keys(result.errors).length > 0) {
    return { errors: result.errors, input: null };
  }
  return {
    errors: result.errors,
    input: {
      name: result.name,
      driver_key: values.driver_key.trim(),
      api_key: result.apiKey,
      base_url: result.baseUrl,
      catalog_base_url: result.catalogBaseUrl,
      auto_sync_models: values.auto_sync_models,
    },
  };
}

export function validateProviderEditForm(
  values: LlmProviderFormValues,
  driver: LlmProviderDriver | undefined,
  expectedVersion: number,
): {
  errors: FieldErrors<LlmProviderField>;
  input: LlmProviderUpdateInput | null;
} {
  const result = validateProviderFields(values, driver, "edit");
  if (Object.keys(result.errors).length > 0) {
    return { errors: result.errors, input: null };
  }
  return {
    errors: result.errors,
    input: {
      expected_version: expectedVersion,
      name: result.name,
      base_url: result.baseUrl,
      catalog_base_url: result.catalogBaseUrl,
      ...(result.apiKey ? { api_key: result.apiKey } : {}),
    },
  };
}

export function defaultProviderForm(
  defaultDriverKey = "",
): LlmProviderFormValues {
  return {
    name: "",
    driver_key: defaultDriverKey,
    api_key: "",
    base_url: "",
    catalog_base_url: "",
    auto_sync_models: true,
  };
}

export function providerForm(provider: LlmProvider): LlmProviderFormValues {
  return {
    name: provider.name,
    driver_key: provider.driver_key,
    api_key: "",
    base_url: provider.base_url ?? "",
    catalog_base_url: provider.catalog_base_url ?? "",
    auto_sync_models: true,
  };
}

interface ValidatedModelProfileCommon {
  name: string;
  protocol: LlmProtocol;
  model: string;
  context_window_tokens: number;
  tokenizer_encoding: TokenizerEncoding;
  supports_stream: boolean;
  supports_tools: boolean;
  supports_parallel_tool_calls: boolean;
  supports_vision: boolean;
  visible_to_users: boolean;
  scenario_label: string | null;
  scenario_description: string | null;
  max_output_tokens: number;
  request_timeout_seconds: number;
  execution_timeout_seconds: number;
  max_concurrency: number;
  max_rpm: number | null;
  temperature: number | null;
}

/** 统一校验模型配置表单（供应商级管理 api_key 与 base_url；Anthropic temperature 上限 1.0）。 */
function validateModelProfileFields(
  values: ModelProfileFormValues,
  requireProviderId: boolean,
): {
  errors: FieldErrors<ModelProfileField>;
  validated: ValidatedModelProfileCommon | null;
} {
  const errors: FieldErrors<ModelProfileField> = {};
  const name = values.name.trim();
  const model = values.model.trim();
  const contextTokens = parseInteger(values.context_window_tokens);
  const maxOutputTokens = parseInteger(values.max_output_tokens);
  const requestTimeout = parseInteger(values.request_timeout_seconds);
  const executionTimeout = parseInteger(values.execution_timeout_seconds);
  const maxConcurrency = parseInteger(values.max_concurrency);
  const maxRpmTrimmed = values.max_rpm.trim();
  const maxRpm = maxRpmTrimmed ? parseInteger(maxRpmTrimmed) : null;
  const temperature = values.temperature.trim()
    ? Number(values.temperature)
    : null;
  const maxTemperature = values.protocol === "anthropic_messages" ? 1 : 2;
  const scenarioLabel = values.scenario_label.trim();
  const scenarioDescription = values.scenario_description.trim();

  if (requireProviderId && !values.provider_id.trim()) {
    errors.provider_id = "请选择所属供应商。";
  }
  if (
    !name ||
    unicodeLength(name) > MODEL_PROFILE_NAME_MAX_LENGTH ||
    CONTROL_CHARACTER_PATTERN.test(name)
  ) {
    errors.name = "名称需为 1–120 个字符，且不能包含控制字符。";
  }
  if (
    !model ||
    unicodeLength(model) > MODEL_NAME_MAX_LENGTH ||
    CONTROL_CHARACTER_PATTERN.test(model)
  ) {
    errors.model = "模型标识需为 1–200 个字符。";
  }
  if (
    CONTROL_CHARACTER_PATTERN.test(values.scenario_label) ||
    unicodeLength(scenarioLabel) > SCENARIO_LABEL_MAX_LENGTH
  ) {
    errors.scenario_label = `场景标签不能包含控制字符，且不超过 ${SCENARIO_LABEL_MAX_LENGTH} 个字符。`;
  }
  if (
    CONTROL_CHARACTER_PATTERN.test(values.scenario_description) ||
    unicodeLength(scenarioDescription) > SCENARIO_DESCRIPTION_MAX_LENGTH
  ) {
    errors.scenario_description = `场景说明不能包含控制字符，且不超过 ${SCENARIO_DESCRIPTION_MAX_LENGTH} 个字符。`;
  }
  if (
    contextTokens === null ||
    contextTokens < 1 ||
    contextTokens > CONTEXT_WINDOW_TOKEN_LIMIT_MAX
  ) {
    errors.context_window_tokens = "上下文窗口需为 1–1,048,576 的整数。";
  }
  if (
    maxOutputTokens === null ||
    maxOutputTokens < 1 ||
    maxOutputTokens > OUTPUT_TOKEN_LIMIT_MAX ||
    (contextTokens !== null && maxOutputTokens > contextTokens)
  ) {
    errors.max_output_tokens = "最大输出需为正整数且不能超过上下文窗口。";
  }
  if (values.supports_parallel_tool_calls && !values.supports_tools) {
    errors.supports_parallel_tool_calls = "启用并行工具调用前必须先启用工具支持。";
  }
  if (
    requestTimeout === null ||
    requestTimeout < 1 ||
    requestTimeout > TIMEOUT_SECONDS_MAX
  ) {
    errors.request_timeout_seconds = "请求超时需为 1–3,600 秒。";
  }
  if (
    executionTimeout === null ||
    executionTimeout < 1 ||
    executionTimeout > TIMEOUT_SECONDS_MAX
  ) {
    errors.execution_timeout_seconds = "执行超时需为 1–3,600 秒。";
  }
  if (
    maxConcurrency === null ||
    maxConcurrency < 1 ||
    maxConcurrency > MAX_CONCURRENCY
  ) {
    errors.max_concurrency = "最大并发需为 1–128。";
  }
  if (
    maxRpmTrimmed &&
    (maxRpm === null || maxRpm < 1 || maxRpm > MAX_RPM_LIMIT)
  ) {
    errors.max_rpm = "每分钟最大请求数需为 1–100,000 的整数，或留空。";
  }
  if (
    temperature !== null &&
    (!Number.isFinite(temperature) ||
      temperature < 0 ||
      temperature > maxTemperature)
  ) {
    errors.temperature = `当前协议下 temperature 需在 0–${maxTemperature} 之间，或留空。`;
  }

  if (Object.keys(errors).length > 0) {
    return { errors, validated: null };
  }
  return {
    errors,
    validated: {
      name,
      protocol: values.protocol,
      model,
      context_window_tokens: contextTokens as number,
      tokenizer_encoding: values.tokenizer_encoding,
      supports_stream: values.supports_stream,
      supports_tools: values.supports_tools,
      supports_parallel_tool_calls:
        values.supports_tools && values.supports_parallel_tool_calls,
      supports_vision: values.supports_vision,
      visible_to_users: values.visible_to_users,
      scenario_label: scenarioLabel || null,
      scenario_description: scenarioDescription || null,
      max_output_tokens: maxOutputTokens as number,
      request_timeout_seconds: requestTimeout as number,
      execution_timeout_seconds: executionTimeout as number,
      max_concurrency: maxConcurrency as number,
      max_rpm: maxRpm,
      temperature,
    },
  };
}

/** 校验模型配置表单，合法时组装创建入参。 */
export function validateModelProfileForm(values: ModelProfileFormValues): {
  errors: FieldErrors<ModelProfileField>;
  input: ModelProfileCreateInput | null;
} {
  const { errors, validated } = validateModelProfileFields(values, true);
  if (!validated) {
    return { errors, input: null };
  }
  return {
    errors,
    input: {
      ...validated,
      provider_id: values.provider_id.trim(),
    },
  };
}

/** 校验编辑模型配置表单（不传 provider_id、base_url 或 api_key）。 */
export function validateModelProfileEditForm(
  values: ModelProfileFormValues,
  expectedVersion: number,
): {
  errors: FieldErrors<ModelProfileField>;
  input: ModelProfileUpdateInput | null;
} {
  const { errors, validated } = validateModelProfileFields(values, false);
  if (!validated) {
    return { errors, input: null };
  }
  return {
    errors,
    input: {
      ...validated,
      expected_version: expectedVersion,
    },
  };
}

/** 校验上下文压缩策略表单，确保所选模型已启用且比例之和小于 1。 */
export function validateCompressionPolicyForm(
  values: CompressionPolicyFormValues,
  enabledProfiles: ModelProfile[],
): {
  errors: FieldErrors<CompressionPolicyField>;
  input: CompressionPolicyInput | null;
} {
  const errors: FieldErrors<CompressionPolicyField> = {};
  const triggerTokens = parseInteger(values.trigger_tokens);
  const triggerRatio = parseRatio(values.trigger_ratio);
  const targetRatio = parseRatio(values.target_ratio);
  const recent = parseRatio(values.recent_ratio);
  const recentTokenCap = parseInteger(values.recent_token_cap);
  const summary = parseRatio(values.summary_ratio);
  const summaryTokenCap = parseInteger(values.summary_token_cap);
  const selected = enabledProfiles.find(
    (profile) =>
      profile.id === values.compression_model_profile_id && profile.enabled,
  );

  if (!selected) {
    errors.compression_model_profile_id = "请选择一个当前已启用的模型版本。";
  }
  if (triggerTokens === null || triggerTokens <= 0) {
    errors.trigger_tokens = "触发 Token 必须为正整数。";
  }
  if (triggerRatio === null || triggerRatio <= 0 || triggerRatio >= 1) {
    errors.trigger_ratio = "触发比例必须大于 0 且小于 1。";
  }
  if (
    targetRatio === null ||
    targetRatio <= 0 ||
    targetRatio >= 1 ||
    (triggerRatio !== null && targetRatio >= triggerRatio)
  ) {
    errors.target_ratio = "目标回落比例必须大于 0 且小于触发比例。";
  }
  if (recent === null || recent <= 0 || recent >= 1) {
    errors.recent_ratio = "近期原文比例必须大于 0 且小于 1。";
  }
  if (recentTokenCap === null || recentTokenCap <= 0) {
    errors.recent_token_cap = "近期原文 Token 上限必须为正整数。";
  }
  if (summary === null || summary <= 0 || summary >= 1) {
    errors.summary_ratio = "摘要比例必须大于 0 且小于 1。";
  }
  if (summaryTokenCap === null || summaryTokenCap <= 0) {
    errors.summary_token_cap = "摘要 Token 上限必须为正整数。";
  }
  if (recent !== null && summary !== null && recent + summary >= 1) {
    errors.summary_ratio = "近期原文与摘要比例之和必须小于 1。";
  }

  if (Object.keys(errors).length > 0 || !selected) {
    return { errors, input: null };
  }
  return {
    errors,
    input: {
      compression_model_profile_id: selected.id,
      trigger_tokens: triggerTokens as number,
      trigger_ratio: triggerRatio as number,
      target_ratio: targetRatio as number,
      recent_ratio: recent as number,
      recent_token_cap: recentTokenCap as number,
      summary_ratio: summary as number,
      summary_token_cap: summaryTokenCap as number,
    },
  };
}

function deriveTokenBudget(
  triggerTokens: number | null,
  ratio: number | null,
  tokenCap: number | null,
): number | null {
  return triggerTokens === null || ratio === null || tokenCap === null
    ? null
    : Math.min(triggerTokens * ratio, tokenCap);
}

/** 计算压缩策略在当前触发阈值与上限约束下的实际 Token 预算。 */
export function compressionPolicyBudgets(
  policy: CompressionBudgetInput,
): CompressionPolicyBudgets {
  return {
    recent: deriveTokenBudget(
      policy.trigger_tokens,
      policy.recent_ratio,
      policy.recent_token_cap,
    ),
    summary: deriveTokenBudget(
      policy.trigger_tokens,
      policy.summary_ratio,
      policy.summary_token_cap,
    ),
  };
}

/** 从压缩策略表单字符串值实时推导 Token 预算预览。 */
export function compressionPolicyFormBudgets(
  values: CompressionPolicyFormValues,
): CompressionPolicyBudgets {
  return compressionPolicyBudgets({
    trigger_tokens: parseInteger(values.trigger_tokens),
    recent_ratio: parseRatio(values.recent_ratio),
    recent_token_cap: parseInteger(values.recent_token_cap),
    summary_ratio: parseRatio(values.summary_ratio),
    summary_token_cap: parseInteger(values.summary_token_cap),
  });
}

/** 生成新建模型配置表单的默认初始值。 */
export function defaultModelProfileForm(
  defaultProviderId = "",
  defaultProtocol: LlmProtocol = "chat_completions",
): ModelProfileFormValues {
  return {
    provider_id: defaultProviderId,
    name: "",
    protocol: defaultProtocol,
    model: "",
    context_window_tokens: "128000",
    tokenizer_encoding: "o200k_base",
    supports_stream: true,
    supports_tools: true,
    supports_parallel_tool_calls: false,
    supports_vision: false,
    visible_to_users: true,
    scenario_label: "",
    scenario_description: "",
    max_output_tokens: "8192",
    request_timeout_seconds: "120",
    execution_timeout_seconds: "300",
    max_concurrency: "4",
    max_rpm: "",
    temperature: "",
  };
}

/** 将现有模型配置映射为编辑表单初始值。 */
export function modelProfileForm(
  profile: ModelProfile,
): ModelProfileFormValues {
  return {
    provider_id: profile.provider_id,
    name: profile.name,
    protocol: profile.protocol,
    model: profile.model,
    context_window_tokens: String(profile.context_window_tokens),
    tokenizer_encoding: profile.tokenizer_encoding,
    supports_stream: profile.supports_stream,
    supports_tools: profile.supports_tools,
    supports_parallel_tool_calls: profile.supports_parallel_tool_calls,
    supports_vision: profile.supports_vision,
    visible_to_users: profile.visible_to_users,
    scenario_label: profile.scenario_label ?? "",
    scenario_description: profile.scenario_description ?? "",
    max_output_tokens: String(profile.max_output_tokens),
    request_timeout_seconds: String(profile.request_timeout_seconds),
    execution_timeout_seconds: String(profile.execution_timeout_seconds),
    max_concurrency: String(profile.max_concurrency),
    max_rpm:
      profile.max_rpm === null || profile.max_rpm === undefined
        ? ""
        : String(profile.max_rpm),
    temperature: profile.temperature === null ? "" : String(profile.temperature),
  };
}

/** 将服务端压缩策略对象映射为可编辑表单初始值。 */
export function compressionPolicyForm(
  policy: CompressionPolicy,
): CompressionPolicyFormValues {
  return {
    compression_model_profile_id: policy.compression_model_profile_id ?? "",
    trigger_tokens:
      policy.trigger_tokens === null ? "262144" : String(policy.trigger_tokens),
    trigger_ratio:
      policy.trigger_ratio === null || policy.trigger_ratio === undefined
        ? "0.75"
        : String(policy.trigger_ratio),
    target_ratio:
      policy.target_ratio === null || policy.target_ratio === undefined
        ? "0.55"
        : String(policy.target_ratio),
    recent_ratio:
      policy.recent_ratio === null ? "0.2" : String(policy.recent_ratio),
    recent_token_cap:
      policy.recent_token_cap === null
        ? "32768"
        : String(policy.recent_token_cap),
    summary_ratio:
      policy.summary_ratio === null ? "0.1" : String(policy.summary_ratio),
    summary_token_cap:
      policy.summary_token_cap === null
        ? "8192"
        : String(policy.summary_token_cap),
  };
}

/** 仅同时启用（含所属供应商启用）且支持流式与工具调用的模型才可设为默认对话模型。 */
export function modelCanBeDefault(profile: ModelProfile): boolean {
  return (
    profile.enabled &&
    profile.provider_enabled &&
    profile.supports_stream &&
    profile.supports_tools
  );
}
