import { describe, expect, it } from "vitest";

import { prepareMarkdownBlocks, splitMarkdownBlocks } from "./markdownBlocks";

describe("流式 Markdown 分块", () => {
  it("按空行切分段落，已闭合块的文本在后续追加时保持不变", () => {
    const first = splitMarkdownBlocks("第一段\n\n第二段");
    expect(first).toEqual(["第一段\n\n", "第二段"]);

    const grown = splitMarkdownBlocks("第一段\n\n第二段继续");
    expect(grown[0]).toBe(first[0]);
    expect(grown[1]).toBe("第二段继续");

    const extended = splitMarkdownBlocks("第一段\n\n第二段继续\n\n第三段");
    expect(extended[0]).toBe(first[0]);
    expect(extended[1]).toBe("第二段继续\n\n");
    expect(extended[2]).toBe("第三段");
  });

  it("围栏代码块内的空行不切分，闭合后的后续段落才形成新块", () => {
    const document =
      "前\n\n```ts\nconst a = 1;\n\nconst b = 2;\n```\n\n后";
    expect(splitMarkdownBlocks(document)).toEqual([
      "前\n\n",
      "```ts\nconst a = 1;\n\nconst b = 2;\n```\n\n",
      "后",
    ]);

    const partial = "前\n\n```ts\nconst a = 1;\n\nconst b";
    expect(splitMarkdownBlocks(partial)).toEqual([
      "前\n\n",
      "```ts\nconst a = 1;\n\nconst b",
    ]);

    const tildeFence = "前\n\n~~~\n甲\n\n乙\n~~~\n\n后";
    expect(splitMarkdownBlocks(tildeFence)).toEqual([
      "前\n\n",
      "~~~\n甲\n\n乙\n~~~\n\n",
      "后",
    ]);
  });

  it("列表跨空行延续时不切分，列表结束后恢复切分", () => {
    expect(splitMarkdownBlocks("- 甲\n\n- 乙\n\n段落\n")).toEqual([
      "- 甲\n\n- 乙\n\n",
      "段落\n",
    ]);
    expect(splitMarkdownBlocks("1. 甲\n\n2. 乙\n\n段落")).toEqual([
      "1. 甲\n\n2. 乙\n\n",
      "段落",
    ]);
    expect(splitMarkdownBlocks("- 甲\n\n  延续段落\n\n段落")).toEqual([
      "- 甲\n\n  延续段落\n\n",
      "段落",
    ]);
  });

  it("引用、表格、缩进代码与 Setext 标题维持完整块边界", () => {
    expect(splitMarkdownBlocks("> 甲\n>\n> 乙\n\n段落")).toEqual([
      "> 甲\n>\n> 乙\n\n",
      "段落",
    ]);
    expect(
      splitMarkdownBlocks("| 甲 | 乙 |\n| --- | --- |\n| 1 | 2 |\n\n段落"),
    ).toEqual([
      "| 甲 | 乙 |\n| --- | --- |\n| 1 | 2 |\n\n",
      "段落",
    ]);
    expect(
      splitMarkdownBlocks("    code a\n\n    code b\n\n段落\n\n后续"),
    ).toEqual(["    code a\n\n    code b\n\n段落\n\n", "后续"]);
    expect(splitMarkdownBlocks("标题\n===\n\n段落")).toEqual([
      "标题\n===\n\n",
      "段落",
    ]);
  });

  it("列表项内的围栏按内容缩进识别闭合，未闭合时随容器结束退化整块", () => {
    expect(splitMarkdownBlocks("- ```\n  code\n  ```\n\n段落")).toEqual([
      "- ```\n  code\n  ```\n\n",
      "段落",
    ]);
    expect(splitMarkdownBlocks("- ```\n   \n\ntext")).toEqual([
      "- ```\n   \n\ntext",
    ]);
  });

  it("无空行文本不切分，开头的空行归入首个块", () => {
    expect(splitMarkdownBlocks("单行段落")).toEqual(["单行段落"]);
    expect(splitMarkdownBlocks("\n\n段落\n\n第二段")).toEqual([
      "\n\n段落\n\n",
      "第二段",
    ]);
    expect(splitMarkdownBlocks("")).toEqual([""]);
  });

  it("行首 HTML、自动链接与引用式链接定义不再退化为整篇解析", () => {
    expect(splitMarkdownBlocks("<div>\n\n内容\n</div>")).toEqual([
      "<div>\n\n",
      "内容\n</div>",
    ]);

    const reference = "[参考]: https://example.com\n\n[参考]";
    expect(splitMarkdownBlocks(reference)).toEqual([
      "[参考]: https://example.com\n\n",
      "[参考]",
    ]);

    const htmlAfterParagraph = "前\n\n<div>\n\n后";
    expect(splitMarkdownBlocks(htmlAfterParagraph)).toEqual([
      "前\n\n",
      "<div>\n\n",
      "后",
    ]);

    expect(splitMarkdownBlocks("前\n\n<br>\n\n后")).toEqual([
      "前\n\n",
      "<br>\n\n",
      "后",
    ]);
    expect(splitMarkdownBlocks("前\n\n<https://example.com>\n\n后")).toEqual([
      "前\n\n",
      "<https://example.com>\n\n",
      "后",
    ]);

    const script = "前\n\n<script>\n\nconst x = 1;\n\n</script>\n\n后";
    expect(splitMarkdownBlocks(script)).toEqual([
      "前\n\n",
      "<script>\n\nconst x = 1;\n\n</script>\n\n",
      "后",
    ]);

    const htmlInFence = "前\n\n```html\n<div>\n\n代码\n```\n\n后";
    expect(splitMarkdownBlocks(htmlInFence)).toHaveLength(3);
  });

  it("脚注检测正确处理未闭合反引号与前置空括号边界", () => {
    const unclosedTickWithFootnote = "前 ` 未闭合 [^1]\n\n[^1]: 注释";
    expect(prepareMarkdownBlocks(unclosedTickWithFootnote)).toEqual([
      unclosedTickWithFootnote,
    ]);

    const emptyBracketThenFootnote = "[^] [^1]\n\n[^1]: 注释";
    expect(prepareMarkdownBlocks(emptyBracketThenFootnote)).toEqual([
      emptyBracketThenFootnote,
    ]);

    const closedTickFootnote = "前 `[^1]` 后\n\n第二段";
    expect(prepareMarkdownBlocks(closedTickFootnote)).toEqual([
      "前 `[^1]` 后\n\n",
      "第二段",
    ]);

    const emptyBracketOnly = "前 [^] 后\n\n第二段";
    expect(prepareMarkdownBlocks(emptyBracketOnly)).toEqual([
      "前 [^] 后\n\n",
      "第二段",
    ]);

    const mismatchedTickLength = "前 `` 未闭合 ` [^1]\n\n[^1]: 注释";
    expect(prepareMarkdownBlocks(mismatchedTickLength)).toEqual([
      mismatchedTickLength,
    ]);
  });

  it("有序列表后的引用定义前置后不保留块尾空白换行", () => {
    expect(prepareMarkdownBlocks("3. 三\n  \n[foo]: https://example.com")).toEqual([
      "[foo]: https://example.com\n\n3. 三",
    ]);
  });
});
