type JsonRecord = Record<string, unknown>;

export function isRecord(value: unknown): value is JsonRecord {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** 解析单帧 SSE JSON 负载；语法损坏或非对象结构时返回 null 交由上层触发断流恢复。 */
export function parseEventData(raw: string): JsonRecord | null {
  try {
    const parsed: unknown = JSON.parse(raw);
    return isRecord(parsed) ? parsed : null;
  } catch {
    return null;
  }
}
