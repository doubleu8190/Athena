import { describe, expect, it } from "vitest";

import { upsertMessagesIntoInfiniteData } from "./useSessionChatController";
import { makeMessage } from "../../test/fixtures";

describe("会话消息缓存合并", () => {
  it("按 sequence 去重并保留翻页游标", () => {
    const current = {
      pageParams: [undefined],
      pages: [
        {
          items: [
            makeMessage({ id: "msg-3", sequence: 3, session_id: "sess-1" }),
            makeMessage({ id: "msg-2", sequence: 2, session_id: "sess-1" }),
          ],
          next_before_sequence: null,
        },
      ],
    };
    const incoming = [
      makeMessage({ id: "msg-3", sequence: 3, session_id: "sess-1", parts: [{ type: "text", text: "更新后的文本" }] }),
      makeMessage({ id: "msg-4", sequence: 4, session_id: "sess-1" }),
    ];

    const merged = upsertMessagesIntoInfiniteData(current, incoming);
    expect(merged?.pages[0]?.items.map((item) => item.sequence)).toEqual([2, 3, 4]);
    expect(merged?.pages[0]?.next_before_sequence).toBeNull();
    expect(merged?.pages[0]?.items.find((item) => item.sequence === 3)?.parts).toEqual([
      { type: "text", text: "更新后的文本" },
    ]);
  });

  it("跨多页按 id/sequence 就地更新旧页消息，不覆写已有页的 next_before_sequence", () => {
    const current = {
      pageParams: [undefined, 3],
      pages: [
        {
          items: [
            makeMessage({ id: "msg-3", sequence: 3, session_id: "sess-1" }),
          ],
          next_before_sequence: 2,
        },
        {
          items: [
            makeMessage({ id: "msg-1", sequence: 1, session_id: "sess-1" }),
            makeMessage({ id: "msg-2", sequence: 2, session_id: "sess-1" }),
          ],
          next_before_sequence: null,
        },
      ],
    };
    const incoming = [
      makeMessage({
        id: "msg-2",
        sequence: 2,
        session_id: "sess-1",
        parts: [{ type: "text", text: "旧页已更新" }],
      }),
      makeMessage({ id: "msg-4", sequence: 4, session_id: "sess-1" }),
    ];

    const merged = upsertMessagesIntoInfiniteData(current, incoming, 99);
    expect(merged?.pages[0]?.items.map((item) => item.sequence)).toEqual([3, 4]);
    expect(merged?.pages[0]?.next_before_sequence).toBe(2);
    expect(merged?.pages[1]?.items.find((item) => item.id === "msg-2")?.parts).toEqual([
      { type: "text", text: "旧页已更新" },
    ]);
    expect(merged?.pages[1]?.next_before_sequence).toBeNull();
  });

  it("空缓存首次写入采用 fallbackNextBeforeSequence，空 incoming 原样返回", () => {
    const incoming = [
      makeMessage({ id: "msg-2", sequence: 2, session_id: "sess-1" }),
      makeMessage({ id: "msg-1", sequence: 1, session_id: "sess-1" }),
    ];
    const seeded = upsertMessagesIntoInfiniteData(undefined, incoming, 1);
    expect(seeded?.pages[0]?.items.map((item) => item.sequence)).toEqual([1, 2]);
    expect(seeded?.pages[0]?.next_before_sequence).toBe(1);

    expect(upsertMessagesIntoInfiniteData(seeded, [], 999)).toBe(seeded);
  });
});
