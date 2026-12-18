import { render } from "@testing-library/react";
import type { ComponentProps } from "react";
import { describe, expect, it, vi } from "vitest";

const parseState = vi.hoisted(() => ({ count: 0 }));

vi.mock("react-markdown", async (importOriginal) => {
  const actual = await importOriginal<typeof import("react-markdown")>();
  const { createElement } = await import("react");
  const CountingMarkdown = (
    props: ComponentProps<typeof actual.default>,
  ) => {
    parseState.count += 1;
    return createElement(actual.default, props);
  };
  return { ...actual, default: CountingMarkdown };
});

import { MarkdownContent } from "./MarkdownContent";

describe("流式 Markdown 增量解析", () => {
  it("追加文本时已闭合块不重新解析，仅解析末尾活跃块", () => {
    parseState.count = 0;
    const view = render(<MarkdownContent streaming text="第一段" />);
    expect(parseState.count).toBe(1);

    view.rerender(<MarkdownContent streaming text="第一段继续" />);
    expect(parseState.count).toBe(2);

    view.rerender(<MarkdownContent streaming text={"第一段继续\n\n"} />);
    expect(parseState.count).toBe(3);

    view.rerender(
      <MarkdownContent streaming text={"第一段继续\n\n第二段"} />,
    );
    expect(parseState.count).toBe(4);

    view.rerender(
      <MarkdownContent streaming text={"第一段继续\n\n第二段继续"} />,
    );
    expect(parseState.count).toBe(5);

    view.rerender(
      <MarkdownContent streaming text={"第一段继续\n\n第二段继续\n\n"} />,
    );
    expect(parseState.count).toBe(6);

    view.rerender(
      <MarkdownContent streaming text={"第一段继续\n\n第二段继续\n\n第三段"} />,
    );
    expect(parseState.count).toBe(7);
  });

  it("关闭流式模式后回到整篇单次解析", () => {
    parseState.count = 0;
    const view = render(
      <MarkdownContent streaming text={"第一段\n\n第二段"} />,
    );
    expect(parseState.count).toBe(2);

    view.rerender(<MarkdownContent streaming text={"第一段\n\n第二段继续"} />);
    expect(parseState.count).toBe(3);

    view.rerender(<MarkdownContent text={"第一段\n\n第二段继续"} />);
    expect(parseState.count).toBe(4);
  });
});
