import { render } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { MarkdownContent } from "./MarkdownContent";

const POOL = [
  "",
  "段落一",
  "段落二",
  "- 列表项",
  "  - 子项",
  "- 列表项二",
  "1. 第一",
  "2. 第二",
  "  延续段落",
  "    缩进代码",
  "```",
  "```ts",
  "~~~",
  "const x = 1;",
  "> 引用一",
  ">",
  "> 引用二",
  "| 甲 | 乙 |",
  "| --- | --- |",
  "| 1 | 2 |",
  "标题",
  "===",
  "---",
  "# 标题",
  "- [ ] 待办",
  "  ```",
  "  ```",
  "    code",
  "\tcode",
  "<div>",
  "</div>",
  "<!-- 注释 -->",
  "[foo]: https://example.com",
  "[foo]",
  "text <em>inline</em>",
  "***",
  "1) 一",
  "+ 加号",
  "    - 深层",
  "   - 深层子项",
  "    - 四层",
  "    ```",
  "    > 引用代码",
  "    | 甲 | 乙 |",
  "    | --- | --- |",
  "  - [x] 已办",
  "- [x] 已办",
  "  > 引用嵌套",
  "<span>行内</span>",
  "<script>",
  "</script>",
  "<pre>",
  "</pre>",
  "</textarea>",
  "<foo>",
  "&lt;div&gt;",
  "````",
  "````js",
  "~~~js",
  "`code",
  "跟随 lazy",
  "  ",
  "   ",
  "> - 列表",
  ">   - 嵌套",
  "> ```",
  "> 代码",
  "- ```",
  "  代码",
  "\t",
  "* * *",
  "___",
  "3. 三",
  "9999999999. 十位数字",
  "\\# 转义",
  "[^1]: 脚注",
  "引用[^1]",
  "![图](https://example.com/a.png)",
  "[链接](https://example.com)",
  "  [ref]: https://example.com",
  "> [ref]: https://example.com",
  "-   item",
  "-     code",
  "10.     code",
  "   1. item",
  "   - item",
  "\t- item",
  "- \titem",
  "-   ```",
  "-     ```",
  "10.     ```",
  "\t```",
  "\t\t```",
  "  \t```",
  " \t- item",
  "   10. item",
  "      ```",
  "       ```",
  " - 一",
  "- 一  ",
  "## 标题",
  "### 标题 ###",
  "  \t- 嵌套",
];

function nextRandom(state: { seed: number }): number {
  state.seed = (state.seed * 1664525 + 1013904223) >>> 0;
  return state.seed / 0x100000000;
}

describe("流式 Markdown 分块一致性", () => {
  it("有序列表后的引用式链接定义与整篇渲染保持一致", () => {
    const document = "3. 三\n  \n[foo]: https://example.com";
    const full = render(<MarkdownContent text={document} />);
    const expected = full.container.innerHTML;
    full.unmount();
    const streaming = render(<MarkdownContent streaming text={document} />);
    expect(streaming.container.innerHTML).toBe(expected);
  });

  it("固定随机样本的分块渲染与整篇渲染 DOM 一致", () => {
    const state = { seed: 20261218 };
    const failures: string[] = [];
    for (let round = 0; round < 2000; round += 1) {
      const length = 1 + Math.floor(nextRandom(state) * 8);
      const lines: string[] = [];
      for (let index = 0; index < length; index += 1) {
        lines.push(POOL[Math.floor(nextRandom(state) * POOL.length)]);
      }
      const document = lines.join("\n");
      const full = render(<MarkdownContent text={document} />);
      const expected = full.container.innerHTML;
      full.unmount();
      const streaming = render(<MarkdownContent streaming text={document} />);
      const actual = streaming.container.innerHTML;
      streaming.unmount();
      if (actual !== expected) {
        failures.push(JSON.stringify(document));
      }
    }
    expect(failures).toEqual([]);
  }, 20_000);
});
