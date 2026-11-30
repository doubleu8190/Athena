package com.athena.knowledge.pipeline;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.llm.client.TokenCounter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 确定性知识库文本分块器：支持相邻短块合并、代码块隔离、表格表头重复及重叠窗口自然边界切分。
 */
@Component
public class TextChunker {

    public static final int CHUNK_TOKEN_LIMIT = 512;
    public static final int CHUNK_TOKEN_OVERLAP = 64;

    private static final Set<Character> SENTENCE_END_PUNCTUATION =
            Set.of('。', '！', '？', '；', '.', '!', '?', ';');
    private static final Set<Character> CLAUSE_AND_SPACE_SEPARATORS =
            Set.of('，', ',', ' ', '\t');
    private static final Set<String> IGNORED_CONTEXT_HEADINGS =
            Set.of("normal", "body text", "default paragraph font", "正文");
    private static final Pattern TABLE_PLACEHOLDER_HEADING =
            Pattern.compile("^table \\d+$", Pattern.CASE_INSENSITIVE);

    private final TokenCounter tokenCounter;

    public TextChunker(TokenCounter tokenCounter) {
        this.tokenCounter = tokenCounter;
    }

    /**
     * 单个输出分片（正文、定位信息与 token 计数）。
     */
    public record ChunkPiece(String content, ChunkLocator locator, int tokenCount) {}

    private record RegionKey(
            String kind,
            Integer page,
            String heading,
            Integer slide,
            String sheet,
            String mediaId) {}

    private record TableKey(String kind, String sheet, String shape) {}

    /**
     * 将解析得到的 TextBlock 列表切分为确定性分片集合。
     */
    public List<ChunkPiece> chunk(List<TextBlock> blocks) {
        List<ChunkPiece> output = new ArrayList<>();
        if (blocks == null || blocks.isEmpty()) {
            return output;
        }

        StringBuilder bufferText = new StringBuilder();
        int bufferTokens = 0;
        int bufferCount = 0;
        ChunkLocator bufferFirstLocator = null;
        ChunkLocator bufferLastLocator = null;
        RegionKey bufferRegion = null;
        TableKey bufferTableKey = null;
        TableKey currentTableKey = null;
        String currentTableHeader = null;
        int currentTableHeaderTokens = 0;

        for (TextBlock block : blocks) {
            if (block == null || block.text() == null) {
                continue;
            }
            String text = block.text().trim();
            if (text.isEmpty()) {
                continue;
            }
            ChunkLocator locator = block.locator();
            boolean isCode = "code".equals(block.kind());
            boolean isTableRow = "table_row".equals(block.kind()) || "xlsx".equals(locator.kind());

            // 1. 代码块严格隔离，不与前后正文合并
            if (isCode) {
                if (bufferCount > 0) {
                    output.add(
                            buildFlushedPiece(
                                    bufferText.toString(),
                                    bufferFirstLocator,
                                    bufferLastLocator,
                                    bufferCount,
                                    bufferTokens));
                    bufferText.setLength(0);
                    bufferTokens = 0;
                    bufferCount = 0;
                    bufferFirstLocator = null;
                    bufferLastLocator = null;
                    bufferRegion = null;
                    bufferTableKey = null;
                }
                currentTableKey = null;
                currentTableHeader = null;
                currentTableHeaderTokens = 0;

                int tokens = countTokens(text);
                if (tokens <= CHUNK_TOKEN_LIMIT) {
                    output.add(new ChunkPiece(text, locator, tokens));
                } else {
                    splitLongTextWithCursor(text, locator, output, "");
                }
                continue;
            }

            // 2. 表格行合并与表头重复逻辑
            if (isTableRow) {
                TableKey tKey = new TableKey(locator.kind(), locator.sheet(), locator.shape());
                if (!Objects.equals(currentTableKey, tKey)) {
                    currentTableKey = tKey;
                    currentTableHeader = text;
                    currentTableHeaderTokens = countTokens(text);
                }

                if (bufferCount > 0 && Objects.equals(bufferTableKey, tKey)) {
                    String candidate = bufferText + "\n" + text;
                    int candidateTokens = countTokens(candidate);
                    if (candidateTokens <= CHUNK_TOKEN_LIMIT) {
                        bufferText.append('\n').append(text);
                        bufferTokens = candidateTokens;
                        bufferCount++;
                        bufferLastLocator = locator;
                        continue;
                    }
                    // 当前表分片已满，刷出并开启带表头的新表分片
                    output.add(
                            buildFlushedPiece(
                                    bufferText.toString(),
                                    bufferFirstLocator,
                                    bufferLastLocator,
                                    bufferCount,
                                    bufferTokens));
                    bufferText.setLength(0);
                    bufferTokens = 0;
                    bufferCount = 0;
                    bufferFirstLocator = null;
                    bufferLastLocator = null;
                    bufferRegion = null;
                    bufferTableKey = null;

                    int rowTokens = countTokens(text);
                    if (currentTableHeader != null
                            && !currentTableHeader.equals(text)
                            && currentTableHeaderTokens <= CHUNK_TOKEN_LIMIT / 2) {
                        String withHeader = currentTableHeader + "\n" + text;
                        int withHeaderTokens = countTokens(withHeader);
                        if (withHeaderTokens <= CHUNK_TOKEN_LIMIT) {
                            bufferText.append(withHeader);
                            bufferTokens = withHeaderTokens;
                            bufferCount = 1;
                            bufferFirstLocator = locator;
                            bufferLastLocator = locator;
                            bufferTableKey = tKey;
                        } else {
                            splitLongTextWithCursor(
                                    text, locator, output, currentTableHeader + "\n");
                        }
                    } else if (rowTokens <= CHUNK_TOKEN_LIMIT) {
                        bufferText.append(text);
                        bufferTokens = rowTokens;
                        bufferCount = 1;
                        bufferFirstLocator = locator;
                        bufferLastLocator = locator;
                        bufferTableKey = tKey;
                    } else {
                        splitLongTextWithCursor(text, locator, output, "");
                    }
                    continue;
                }

                // 开启新表格缓冲前先刷出旧缓冲
                if (bufferCount > 0) {
                    output.add(
                            buildFlushedPiece(
                                    bufferText.toString(),
                                    bufferFirstLocator,
                                    bufferLastLocator,
                                    bufferCount,
                                    bufferTokens));
                    bufferText.setLength(0);
                    bufferTokens = 0;
                    bufferCount = 0;
                    bufferFirstLocator = null;
                    bufferLastLocator = null;
                    bufferRegion = null;
                    bufferTableKey = null;
                }
                int rowTokens = countTokens(text);
                if (rowTokens <= CHUNK_TOKEN_LIMIT) {
                    bufferText.append(text);
                    bufferTokens = rowTokens;
                    bufferCount = 1;
                    bufferFirstLocator = locator;
                    bufferLastLocator = locator;
                    bufferTableKey = tKey;
                } else {
                    splitLongTextWithCursor(text, locator, output, "");
                }
                continue;
            }

            // 3. 普通文本块：重置表状态并按区域合并相邻短块
            currentTableKey = null;
            currentTableHeader = null;
            currentTableHeaderTokens = 0;

            RegionKey region =
                    new RegionKey(
                            locator.kind(),
                            locator.page(),
                            locator.heading(),
                            locator.slide(),
                            locator.sheet(),
                            locator.mediaId());

            if (bufferCount > 0 && Objects.equals(bufferRegion, region)) {
                String candidate = bufferText + "\n" + text;
                int candidateTokens = countTokens(candidate);
                if (candidateTokens <= CHUNK_TOKEN_LIMIT) {
                    bufferText.append('\n').append(text);
                    bufferTokens = candidateTokens;
                    bufferCount++;
                    bufferLastLocator = locator;
                    continue;
                }
            }

            if (bufferCount > 0) {
                output.add(
                        buildFlushedPiece(
                                bufferText.toString(),
                                bufferFirstLocator,
                                bufferLastLocator,
                                bufferCount,
                                bufferTokens));
                bufferText.setLength(0);
                bufferTokens = 0;
                bufferCount = 0;
                bufferFirstLocator = null;
                bufferLastLocator = null;
                bufferRegion = null;
                bufferTableKey = null;
            }

            int blockTokens = countTokens(text);
            if (blockTokens <= CHUNK_TOKEN_LIMIT) {
                bufferText.append(text);
                bufferTokens = blockTokens;
                bufferCount = 1;
                bufferFirstLocator = locator;
                bufferLastLocator = locator;
                bufferRegion = region;
            } else {
                splitLongTextWithCursor(text, locator, output, "");
            }
        }

        if (bufferCount > 0) {
            output.add(
                    buildFlushedPiece(
                            bufferText.toString(),
                            bufferFirstLocator,
                            bufferLastLocator,
                            bufferCount,
                            bufferTokens));
        }

        return output;
    }

    /**
     * 为向量化与全文检索构造带文档标题与章节/表定位上下文的索引文本。
     */
    public static String buildIndexText(String content, ChunkLocator locator, String title) {
        List<String> contextParts = new ArrayList<>();
        if (title != null && !title.isBlank()) {
            contextParts.add(title.trim());
        }
        if (locator != null) {
            if (locator.heading() != null && !locator.heading().isBlank()) {
                String heading = locator.heading().trim();
                String lower = heading.toLowerCase(Locale.ROOT);
                if (!IGNORED_CONTEXT_HEADINGS.contains(lower)
                        && !TABLE_PLACEHOLDER_HEADING.matcher(heading).matches()) {
                    contextParts.add(heading);
                }
            }
            if (locator.sheet() != null && !locator.sheet().isBlank()) {
                contextParts.add("Sheet: " + locator.sheet().trim());
            }
            if (locator.slide() != null) {
                contextParts.add("Slide " + locator.slide());
            }
        }
        if (contextParts.isEmpty()) {
            return content;
        }
        return String.join(" | ", contextParts) + "\n" + content;
    }

    private ChunkPiece buildFlushedPiece(
            String text, ChunkLocator first, ChunkLocator last, int count, int tokens) {
        ChunkLocator merged = count == 1 ? first : mergeLocators(first, last);
        return new ChunkPiece(text, merged, tokens);
    }

    private static ChunkLocator mergeLocators(ChunkLocator first, ChunkLocator last) {
        Integer endLine = last.endLine() != null ? last.endLine() : last.startLine();
        String cellRange = first.cellRange();
        if (first.cellRange() != null && last.cellRange() != null) {
            String firstStart = first.cellRange().split(":", 2)[0];
            int lastColon = last.cellRange().lastIndexOf(':');
            String lastEnd = lastColon >= 0 ? last.cellRange().substring(lastColon + 1) : last.cellRange();
            cellRange = firstStart + ":" + lastEnd;
        } else if (last.cellRange() != null) {
            cellRange = last.cellRange();
        }
        String shape;
        if (Objects.equals(first.shape(), last.shape())) {
            shape = first.shape();
        } else if (first.shape() != null && last.shape() != null) {
            shape = first.shape() + "-" + last.shape();
        } else {
            shape = first.shape() != null ? first.shape() : last.shape();
        }
        return new ChunkLocator(
                first.kind(),
                first.page(),
                first.startLine(),
                endLine,
                first.heading(),
                first.sheet(),
                cellRange,
                first.slide(),
                shape,
                first.mediaId());
    }

    private void splitLongTextWithCursor(
            String text, ChunkLocator locator, List<ChunkPiece> output, String prefix) {
        int total = text.length();
        int pos = 0;
        int overlapBudget =
                prefix != null && !prefix.isEmpty()
                        ? Math.min(
                                CHUNK_TOKEN_OVERLAP,
                                Math.max(1, (CHUNK_TOKEN_LIMIT - countTokens(prefix)) / 4))
                        : CHUNK_TOKEN_OVERLAP;

        while (pos < total) {
            int maxEnd = largestPrefixFrom(text, pos, CHUNK_TOKEN_LIMIT, prefix);
            if (maxEnd >= total) {
                String piece = text.substring(pos).stripTrailing();
                if (!piece.isEmpty()) {
                    String chunkText = prefix + piece;
                    output.add(new ChunkPiece(chunkText, locator, countTokens(chunkText)));
                }
                break;
            }
            int splitEnd = findNaturalSplitEnd(text, pos, maxEnd);
            String piece = text.substring(pos, splitEnd).stripTrailing();
            if (piece.isEmpty()) {
                pos = splitEnd;
                while (pos < total && Character.isWhitespace(text.charAt(pos))) {
                    pos++;
                }
                continue;
            }
            String chunkText = prefix + piece;
            output.add(new ChunkPiece(chunkText, locator, countTokens(chunkText)));

            int overlapOffset = largestSuffixStart(piece, overlapBudget);
            int nextPos = pos + overlapOffset;
            if (pos < nextPos
                    && nextPos < splitEnd
                    && isAsciiAlphaNum(text.charAt(nextPos - 1))
                    && isAsciiAlphaNum(text.charAt(nextPos))) {
                int adjusted = nextPos;
                while (adjusted < splitEnd && !Character.isWhitespace(text.charAt(adjusted))) {
                    adjusted++;
                }
                while (adjusted < splitEnd && Character.isWhitespace(text.charAt(adjusted))) {
                    adjusted++;
                }
                if (adjusted < splitEnd) {
                    nextPos = adjusted;
                }
            }
            while (nextPos < splitEnd && Character.isWhitespace(text.charAt(nextPos))) {
                nextPos++;
            }
            if (nextPos <= pos) {
                nextPos = splitEnd;
                while (nextPos < total && Character.isWhitespace(text.charAt(nextPos))) {
                    nextPos++;
                }
            }
            pos = nextPos;
        }
    }

    private int largestPrefixFrom(String text, int start, int tokenLimit, String prefix) {
        int low = start + 1;
        int high = text.length();
        // 先倍增探测上界，保证 O(N) 复杂度
        int step = 64;
        while (start + step < high) {
            String candidate = prefix + text.substring(start, start + step);
            if (countTokens(candidate) <= tokenLimit) {
                low = start + step;
                step *= 2;
            } else {
                high = start + step;
                break;
            }
        }
        int best = start + 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            String candidate = prefix + text.substring(start, mid);
            if (countTokens(candidate) <= tokenLimit) {
                best = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return best;
    }

    private int largestSuffixStart(String piece, int overlapBudget) {
        int len = piece.length();
        int low = 0;
        int high = len;
        int bestStart = len;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (countTokens(piece.substring(mid)) <= overlapBudget) {
                bestStart = mid;
                high = mid - 1;
            } else {
                low = mid + 1;
            }
        }
        return bestStart;
    }

    private static int findNaturalSplitEnd(String text, int pos, int maxEnd) {
        int window = Math.max(1, (maxEnd - pos) / 5);
        int minEnd = Math.max(pos + 1, maxEnd - window);

        int paraIdx = text.lastIndexOf("\n\n", maxEnd - 2);
        if (paraIdx >= minEnd) {
            return paraIdx + 2;
        }
        int lineIdx = text.lastIndexOf('\n', maxEnd - 1);
        if (lineIdx >= minEnd) {
            return lineIdx + 1;
        }
        int textLen = text.length();
        for (int idx = maxEnd - 1; idx >= minEnd; idx--) {
            char ch = text.charAt(idx);
            if (!SENTENCE_END_PUNCTUATION.contains(ch)) {
                continue;
            }
            if (ch == '.'
                    && idx > 0
                    && idx + 1 < textLen
                    && Character.isDigit(text.charAt(idx - 1))
                    && Character.isDigit(text.charAt(idx + 1))) {
                continue;
            }
            return idx + 1;
        }
        for (int idx = maxEnd - 1; idx >= minEnd; idx--) {
            if (CLAUSE_AND_SPACE_SEPARATORS.contains(text.charAt(idx))) {
                return idx + 1;
            }
        }
        return maxEnd;
    }

    private int countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        if (tokenCounter != null) {
            return tokenCounter.countTokens(text);
        }
        return text.length();
    }

    private static boolean isAsciiAlphaNum(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9');
    }
}
