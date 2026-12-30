import { formatDateTime } from "../../shared/lib/format";
import type {
  McpHttpConfig,
  McpServer,
  ModelProfile,
} from "./model";

export function protocolLabel(protocol: ModelProfile["protocol"]): string {
  switch (protocol) {
    case "chat_completions":
      return "OpenAI Chat";
    case "anthropic_messages":
      return "Anthropic Messages";
  }
}

export function syncStatusLabel(syncStatus: ModelProfile["sync_status"]): string {
  return syncStatus === "missing_upstream" ? "上游已下线" : "正常";
}

export function syncSourceLabel(syncSource: ModelProfile["sync_source"]): string {
  return syncSource === "synced" ? "目录同步" : "手动添加";
}

export function modelCapabilities(profile: ModelProfile): string[] {
  const capabilities: string[] = [];
  if (profile.supports_stream) {
    capabilities.push("流式");
  }
  if (profile.supports_tools) {
    capabilities.push("工具");
  }
  if (
    profile.supports_tools &&
    profile.supports_parallel_tool_calls
  ) {
    capabilities.push("并行工具");
  }
  if (profile.supports_vision) {
    capabilities.push("识图");
  }
  return capabilities;
}

export function formatRatio(value: number | null): string {
  return value === null ? "—" : `${(value * 100).toFixed(2)}%`;
}

export function formatTokenCount(value: number | null): string {
  return value === null
    ? "—"
    : `${value.toLocaleString("zh-CN", {
        maximumFractionDigits: 2,
      })} Token`;
}

export function mcpConfigSummary(server: McpServer): string {
  return (server.config as McpHttpConfig).url;
}

export function mcpTransportLabel(_server: McpServer): string {
  return "HTTPS";
}

export function discoveredAtLabel(server: McpServer): string {
  return server.tools_discovered_at
    ? `发现于 ${formatDateTime(server.tools_discovered_at)}`
    : "后端尚无成功发现时间";
}

export function secretMetadataLabel(server: McpServer): string {
  if (server.secrets.length === 0) {
    return "无已保存 Secret";
  }
  return server.secrets
    .map(
      (secret) =>
        `${secret.name}${secret.has_value ? "（已保存值）" : "（无值）"}`,
    )
    .join("、");
}

