const BLANK_LINE = /^[ \t]*$/;
const FENCE_OPEN = /^ {0,3}(`{3,}|~{3,})(.*)$/;
const FENCE_CLOSE = /^ {0,3}(`{3,}|~{3,})[ \t]*$/;
const LIST_ITEM_START = /^ {0,3}(?:[-+*]|\d{1,9}[.)])(?:[ \t]+|$)/;
const INDENTED_CODE_LINE = /^(?: {4}|\t)/;
const TOP_LEVEL_REFERENCE_DEFINITION = /^ {0,3}\[(?!\^)[^\]\n]+\]:/;

const RAW_HTML_BLOCKS: ReadonlyArray<{ start: RegExp; close: RegExp }> = [
  {
    start: /^ {0,3}<(?:script|pre|style|textarea)(?:[ \t>]|$)/i,
    close: /<\/(?:script|pre|style|textarea)>/i,
  },
  { start: /^ {0,3}<!--/, close: /-->/ },
  { start: /^ {0,3}<\?/, close: /\?>/ },
  { start: /^ {0,3}<![A-Za-z]/, close: />/ },
  { start: /^ {0,3}<!\[CDATA\[/, close: /\]\]>/ },
];

interface OpenFence {
  character: string;
  length: number;
}

function isIndented(line: string): boolean {
  return line.startsWith(" ") || line.startsWith("\t");
}

function openingFence(line: string): OpenFence | null {
  const match = FENCE_OPEN.exec(line);
  if (!match) {
    return null;
  }
  const marker = match[1];
  if (marker[0] === "`" && match[2].includes("`")) {
    return null;
  }
  return { character: marker[0], length: marker.length };
}

function closesFence(line: string, fence: OpenFence): boolean {
  const match = FENCE_CLOSE.exec(line);
  return (
    match !== null &&
    match[1][0] === fence.character &&
    match[1].length >= fence.length
  );
}

interface ContainerFence {
  fence: OpenFence;
  indent: number;
}

function indentationWidth(line: string): number {
  let width = 0;
  for (const character of line) {
    if (character === " ") {
      width += 1;
    } else if (character === "\t") {
      width += 4 - (width % 4);
    } else {
      break;
    }
  }
  return width;
}

function listContentIndent(line: string): number {
  const match = /^( *)([-+*]|\d{1,9}[.)])([ \t]+|$)/.exec(line);
  if (!match) {
    return 0;
  }
  const gap = indentationWidth(match[3]);
  const padding = gap === 0 ? 1 : gap <= 4 ? gap : 1;
  return match[1].length + match[2].length + padding;
}

function containerOpeningFence(line: string): ContainerFence | null {
  let rest = line;
  let indent = 0;
  const leading = /^[ \t]*/.exec(rest)?.[0].length ?? 0;
  indent += indentationWidth(rest.slice(0, leading));
  rest = rest.slice(leading);
  while (true) {
    const marker = /^(?:[-+*]|\d{1,9}[.)])[ \t]+/.exec(rest);
    if (!marker) {
      break;
    }
    indent += marker[0].length;
    rest = rest.slice(marker[0].length);
  }
  const match = /^(`{3,}|~{3,})(.*)$/.exec(rest);
  if (!match) {
    return null;
  }
  const marker = match[1];
  if (marker[0] === "`" && match[2].includes("`")) {
    return null;
  }
  return {
    fence: { character: marker[0], length: marker.length },
    indent,
  };
}

function closesContainerFence(
  line: string,
  fence: OpenFence,
  indent: number,
): boolean {
  if (indentationWidth(line) < indent) {
    return false;
  }
  const match = /^[ \t]*(`{3,}|~{3,})[ \t]*$/.exec(line);
  return (
    match !== null &&
    match[1][0] === fence.character &&
    match[1].length >= fence.length
  );
}

function openingRawHtmlBlock(line: string): RegExp | null {
  for (const block of RAW_HTML_BLOCKS) {
    if (block.start.test(line) && !block.close.test(line)) {
      return block.close;
    }
  }
  return null;
}

/**
 * 将累积的流式 Markdown 切分为可独立渲染的块，已确认的块在后续追加时保持文本不变。
 * 仅在空行之后、且后续行不会延续上一块（列表项、缩进延续、未闭合围栏、未闭合 HTML 块）
 * 时切分，保证分块渲染与整篇渲染的 DOM 一致。
 */
export function splitMarkdownBlocks(text: string): string[] {
  const boundaries: number[] = [];
  let fence: OpenFence | null = null;
  let containerFence: OpenFence | null = null;
  let containerFenceIndent = 0;
  let inList = false;
  let listIndent = 0;
  let indentedCode = false;
  let pendingBoundary: number | null = null;
  let rawHtmlBlockClose: RegExp | null = null;
  let lineStart = 0;

  while (lineStart < text.length) {
    const newlineIndex = text.indexOf("\n", lineStart);
    const lineEnd = newlineIndex === -1 ? text.length : newlineIndex;
    let line = text.slice(lineStart, lineEnd);
    if (line.endsWith("\r")) {
      line = line.slice(0, -1);
    }
    const nextLineStart = newlineIndex === -1 ? text.length : newlineIndex + 1;

    if (fence) {
      if (closesFence(line, fence)) {
        fence = null;
      }
      lineStart = nextLineStart;
      continue;
    }

    if (containerFence) {
      if (closesContainerFence(line, containerFence, containerFenceIndent)) {
        containerFence = null;
        lineStart = nextLineStart;
        continue;
      }
      if (
        BLANK_LINE.test(line) ||
        indentationWidth(line) >= containerFenceIndent
      ) {
        lineStart = nextLineStart;
        continue;
      }
      // 列表项内的未闭合围栏随列表结束而终止，此时尾随空行的归属依赖后续文本，本处不切分。
      containerFence = null;
      containerFenceIndent = 0;
      inList = false;
      listIndent = 0;
      pendingBoundary = null;
    }

    if (rawHtmlBlockClose) {
      if (rawHtmlBlockClose.test(line)) {
        rawHtmlBlockClose = null;
      }
      lineStart = nextLineStart;
      continue;
    }

    if (BLANK_LINE.test(line)) {
      pendingBoundary ??= lineStart;
      lineStart = nextLineStart;
      continue;
    }

    if (pendingBoundary !== null) {
      const continuesList = inList && LIST_ITEM_START.test(line);
      if (!isIndented(line) && !continuesList) {
        // 缩进代码块之后的空行还会影响紧随列表标记的解释，收缩一块到后续内容核实。
        if (pendingBoundary > 0 && !indentedCode) {
          boundaries.push(lineStart);
          inList = false;
          listIndent = 0;
          indentedCode = false;
        }
      }
      pendingBoundary = null;
    }

    rawHtmlBlockClose = openingRawHtmlBlock(line);
    const startsListItem = LIST_ITEM_START.test(line);
    if (startsListItem) {
      inList = true;
      listIndent = listContentIndent(line);
    }

    fence = openingFence(line);
    if (!fence && inList) {
      const containerOpening = containerOpeningFence(line);
      if (containerOpening) {
        containerFence = containerOpening.fence;
        containerFenceIndent = startsListItem
          ? containerOpening.indent
          : listIndent;
        listIndent = containerFenceIndent;
      }
    }
    indentedCode = INDENTED_CODE_LINE.test(line);
    lineStart = nextLineStart;
  }

  if (boundaries.length === 0) {
    return [text];
  }

  const blocks: string[] = [];
  let blockStart = 0;
  for (const boundary of boundaries) {
    blocks.push(text.slice(blockStart, boundary));
    blockStart = boundary;
  }
  blocks.push(text.slice(blockStart));
  return blocks.filter((block) => block.length > 0);
}

function hasFootnoteSyntaxOutsideCode(text: string): boolean {
  if (!text.includes("[^")) {
    return false;
  }
  let fence: OpenFence | null = null;
  let lineStart = 0;

  while (lineStart < text.length) {
    const newlineIndex = text.indexOf("\n", lineStart);
    const lineEnd = newlineIndex === -1 ? text.length : newlineIndex;
    let line = text.slice(lineStart, lineEnd);
    if (line.endsWith("\r")) {
      line = line.slice(0, -1);
    }
    lineStart = newlineIndex === -1 ? text.length : newlineIndex + 1;

    if (fence) {
      if (closesFence(line, fence)) {
        fence = null;
      }
      continue;
    }
    const opened = openingFence(line);
    if (opened) {
      fence = opened;
      continue;
    }
    if (lineHasFootnoteOutsideInlineCode(line)) {
      return true;
    }
  }
  return false;
}

function lineHasFootnoteOutsideInlineCode(line: string): boolean {
  if (!line.includes("[^")) {
    return false;
  }

  let backtickRunsByLength: Map<number, number[]> | null = null;
  let backtickCursors: Map<number, number> | null = null;
  if (line.includes("`")) {
    backtickRunsByLength = new Map();
    backtickCursors = new Map();
    let pos = 0;
    while (pos < line.length) {
      if (line.charCodeAt(pos) === 96 /* ` */) {
        const start = pos;
        let len = 1;
        while (pos + len < line.length && line.charCodeAt(pos + len) === 96) {
          len += 1;
        }
        let starts = backtickRunsByLength.get(len);
        if (!starts) {
          starts = [];
          backtickRunsByLength.set(len, starts);
          backtickCursors.set(len, 0);
        }
        starts.push(start);
        pos += len;
      } else {
        pos += 1;
      }
    }
  }

  let i = 0;
  while (i < line.length) {
    const ch = line.charCodeAt(i);
    if (ch === 96 /* ` */ && backtickRunsByLength && backtickCursors) {
      let tickCount = 1;
      while (i + tickCount < line.length && line.charCodeAt(i + tickCount) === 96) {
        tickCount += 1;
      }
      const starts = backtickRunsByLength.get(tickCount);
      let cursor = backtickCursors.get(tickCount) ?? 0;
      if (starts) {
        while (cursor < starts.length && starts[cursor] <= i) {
          cursor += 1;
        }
        backtickCursors.set(tickCount, cursor);
        if (cursor < starts.length) {
          i = starts[cursor] + tickCount;
          backtickCursors.set(tickCount, cursor + 1);
          continue;
        }
      }
      // 未闭合反引号按普通字符处理，继续扫描同行后续内容
      i += tickCount;
      continue;
    }
    if (ch === 91 /* [ */ && i + 2 < line.length && line.charCodeAt(i + 1) === 94 /* ^ */) {
      const closeBracket = line.indexOf("]", i + 2);
      if (closeBracket === -1) {
        return false;
      }
      if (closeBracket > i + 2) {
        return true;
      }
      // 空括号 [^] 不是合法脚注，继续扫描同行后续内容
      i = closeBracket + 1;
      continue;
    }
    i += 1;
  }
  return false;
}

interface ReferenceDefinitionScan {
  definitions: string[];
  definitionOnly: boolean;
}

function scanLeadingReferenceDefinitions(
  block: string,
  allowUnterminatedLastLine: boolean,
): ReferenceDefinitionScan {
  const hasTrailingNewline = block.endsWith("\n");
  const lines = block.split("\n").map((line) => (line.endsWith("\r") ? line.slice(0, -1) : line));
  let index = 0;
  while (index < lines.length && BLANK_LINE.test(lines[index])) {
    index += 1;
  }
  const definitions: string[] = [];
  while (index < lines.length && TOP_LEVEL_REFERENCE_DEFINITION.test(lines[index])) {
    const isUnterminatedFinalLine =
      !allowUnterminatedLastLine && !hasTrailingNewline && index === lines.length - 1;
    if (isUnterminatedFinalLine) {
      break;
    }
    definitions.push(lines[index]);
    index += 1;
  }
  while (index < lines.length && BLANK_LINE.test(lines[index])) {
    index += 1;
  }
  return { definitions, definitionOnly: definitions.length > 0 && index === lines.length };
}

export function prepareMarkdownBlocks(text: string): string[] {
  // 引用定义可影响前后所有块，脚注编号与尾注位置依赖整篇范围。
  if (hasFootnoteSyntaxOutsideCode(text)) {
    return [text];
  }
  const blocks = splitMarkdownBlocks(text);
  const lastIndex = blocks.length - 1;
  const scans = blocks.map((block, index) =>
    scanLeadingReferenceDefinitions(block, index < lastIndex),
  );
  const definitions = scans.flatMap((scan) => scan.definitions);
  if (definitions.length === 0) {
    return blocks;
  }
  const renderBlocks = blocks.filter((_, index) => !scans[index].definitionOnly);
  if (renderBlocks.length === 0) {
    return [text];
  }
  const definitionPrefix = `${definitions.join("\n")}\n\n`;
  return renderBlocks.map((block) => `${definitionPrefix}${block}`);
}
