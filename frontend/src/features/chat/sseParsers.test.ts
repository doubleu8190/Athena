import { describe, expect, it } from "vitest";

import { isRecord, parseEventData } from "./sseParsers";

describe("SSE 纯解析层（sseParsers）边界与容错", () => {
  it("isRecord 与 parseEventData 拒绝非对象、数组与损坏 JSON", () => {
    expect(isRecord({ ok: true })).toBe(true);
    expect(isRecord(null)).toBe(false);
    expect(isRecord([])).toBe(false);
    expect(isRecord("text")).toBe(false);

    expect(parseEventData('{"payload":{"text":"你好"}}')).toEqual({
      payload: { text: "你好" },
    });
    expect(parseEventData("[1,2,3]")).toBeNull();
    expect(parseEventData('"plain"')).toBeNull();
    expect(parseEventData("null")).toBeNull();
    expect(parseEventData("{broken-json")).toBeNull();
  });

  it("处理空字符串、数字、布尔值与嵌套对象边界", () => {
    expect(isRecord(undefined)).toBe(false);
    expect(isRecord(42)).toBe(false);
    expect(isRecord(true)).toBe(false);
    expect(parseEventData("")).toBeNull();
    expect(parseEventData("123")).toBeNull();
    expect(parseEventData("false")).toBeNull();
    expect(parseEventData('{"a":{"b":[1,2]},"c":null}')).toEqual({
      a: { b: [1, 2] },
      c: null,
    });
  });
});
