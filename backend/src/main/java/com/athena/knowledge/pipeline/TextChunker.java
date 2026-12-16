package com.athena.knowledge.pipeline;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.TextBlockKind;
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

    private static final Set<Character> SENTENCE_END_PUNCTUATION = Set.of('。', '！', '？', '；', '.', '!', '?', ';');
    private static final Set<Character> CLAUSE_AND_SPACE_SEPARATORS = Set.of('，', ',', ' ', '\t');
    private static final Set<String> IGNORED_CONTEXT_HEADINGS = Set.of("normal", "body text", "default paragraph font",
            "正文");
    private static final Pattern TABLE_PLACEHOLDER_HEADING = Pattern.compile("^table \\d+$", Pattern.CASE_INSENSITIVE);

    private final TokenCounter tokenCounter;

    public TextChunker(TokenCounter tokenCounter) {
        this.tokenCounter = tokenCounter;
    }

    public record ChunkPiece(String content, ChunkLocator locator, int tokenCount) {
    }

    private record RegionKey(
            ChunkLocatorKind kind, Integer page, String heading, Integer slide, String sheet, String mediaId) {
    }

    private record TableKey(ChunkLocatorKind kind, String sheet, String shape) {
    }

    private static final class TableState {
        TableKey key;
        String header;
        int headerTokens;

        void reset() {
            key = null;
            header = null;
            headerTokens = 0;
        }
    }

    private final class ChunkBuffer {
        final StringBuilder text = new StringBuilder();
        int tokens = 0;
        int count = 0;
        ChunkLocator firstLocator;
        ChunkLocator lastLocator;
        RegionKey region;
        TableKey tableKey;

        boolean tryAppend(String line, ChunkLocator locator) {
            if (count == 0) {
                return false;
            }
            String candidate = text + "\n" + line;
            int candidateTokens = countTokens(candidate);
            if (candidateTokens > CHUNK_TOKEN_LIMIT) {
                return false;
            }
            text.append('\n').append(line);
            tokens = candidateTokens;
            count++;
            lastLocator = locator;
            return true;
        }

        void start(String initial, int initialTokens, ChunkLocator locator, RegionKey r, TableKey tk) {
            text.append(initial);
            tokens = initialTokens;
            count = 1;
            firstLocator = locator;
            lastLocator = locator;
            region = r;
            tableKey = tk;
        }

        void flushTo(List<ChunkPiece> output) {
            if (count == 0) {
                return;
            }
            ChunkLocator merged = count == 1 ? firstLocator : mergeLocators(firstLocator, lastLocator);
            output.add(new ChunkPiece(text.toString(), merged, tokens));
            text.setLength(0);
            tokens = 0;
            count = 0;
            firstLocator = null;
            lastLocator = null;
            region = null;
            tableKey = null;
        }
    }

    /**
     * 将解析得到的 TextBlock 列表切分为确定性分片集合。
     */
    public List<ChunkPiece> chunk(List<TextBlock> blocks) {
        List<ChunkPiece> output = new ArrayList<>();
        if (blocks == null || blocks.isEmpty()) {
            return output;
        }

        ChunkBuffer buf = new ChunkBuffer();
        TableState tableState = new TableState();

        for (TextBlock block : blocks) {
            if (block == null || block.text() == null) {
                continue;
            }
            String text = block.text().trim();
            if (text.isEmpty()) {
                continue;
            }
            processBlock(block, text, buf, tableState, output);
        }

        buf.flushTo(output);
        return output;
    }

    private void processBlock(
            TextBlock block,
            String text,
            ChunkBuffer buf,
            TableState tableState,
            List<ChunkPiece> output) {
        ChunkLocator locator = block.locator();
        if (block.kind() == TextBlockKind.CODE) {
            buf.flushTo(output);
            tableState.reset();
            emitOrSplit(text, locator, null, null, "", buf, output);
            return;
        }
        if (block.kind() == TextBlockKind.TABLE_ROW || locator.kind() == ChunkLocatorKind.XLSX) {
            handleTableRow(text, locator, buf, tableState, output);
            return;
        }
        tableState.reset();
        handleRegularBlock(text, locator, buf, output);
    }

    private void handleTableRow(
            String text,
            ChunkLocator locator,
            ChunkBuffer buf,
            TableState tableState,
            List<ChunkPiece> output) {
        TableKey tKey = new TableKey(locator.kind(), locator.sheet(), locator.shape());
        if (!Objects.equals(tableState.key, tKey)) {
            tableState.key = tKey;
            tableState.header = text;
            tableState.headerTokens = countTokens(text);
        }
        if (Objects.equals(buf.tableKey, tKey) && buf.tryAppend(text, locator)) {
            return;
        }
        boolean sameTableOverflow = buf.count > 0 && Objects.equals(buf.tableKey, tKey);
        buf.flushTo(output);
        String prefix = resolveTableHeaderPrefix(sameTableOverflow, tableState, text);
        emitOrSplit(text, locator, null, tKey, prefix, buf, output);
    }

    private static String resolveTableHeaderPrefix(
            boolean sameTableOverflow, TableState tableState, String rowText) {
        if (!sameTableOverflow
                || tableState.header == null
                || tableState.header.equals(rowText)
                || tableState.headerTokens > CHUNK_TOKEN_LIMIT / 2) {
            return "";
        }
        return tableState.header + "\n";
    }

    private void handleRegularBlock(
            String text, ChunkLocator locator, ChunkBuffer buf, List<ChunkPiece> output) {
        RegionKey region = new RegionKey(
                locator.kind(),
                locator.page(),
                locator.heading(),
                locator.slide(),
                locator.sheet(),
                locator.mediaId());
        if (Objects.equals(buf.region, region) && buf.tryAppend(text, locator)) {
            return;
        }
        buf.flushTo(output);
        emitOrSplit(text, locator, region, null, "", buf, output);
    }

    private void emitOrSplit(
            String text,
            ChunkLocator locator,
            RegionKey region,
            TableKey tableKey,
            String prefix,
            ChunkBuffer buf,
            List<ChunkPiece> output) {
        String candidate = prefix.isEmpty() ? text : prefix + text;
        int tokens = countTokens(candidate);
        if (tokens <= CHUNK_TOKEN_LIMIT) {
            if (region == null && tableKey == null) {
                output.add(new ChunkPiece(candidate, locator, tokens));
            } else {
                buf.start(candidate, tokens, locator, region, tableKey);
            }
        } else {
            splitLongTextWithCursor(text, locator, output, prefix);
        }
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
            appendLocatorContext(contextParts, locator);
        }
        return contextParts.isEmpty() ? content : String.join(" | ", contextParts) + "\n" + content;
    }

    private static void appendLocatorContext(List<String> contextParts, ChunkLocator locator) {
        if (locator.heading() != null && !locator.heading().isBlank()) {
            String heading = locator.heading().trim();
            if (!IGNORED_CONTEXT_HEADINGS.contains(heading.toLowerCase(Locale.ROOT))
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

    private static ChunkLocator mergeLocators(ChunkLocator first, ChunkLocator last) {
        Integer endLine = last.endLine() != null ? last.endLine() : last.startLine();
        String cellRange = mergeCellRange(first.cellRange(), last.cellRange());
        String shape = mergeShape(first.shape(), last.shape());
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

    private static String mergeCellRange(String firstRange, String lastRange) {
        if (firstRange != null && lastRange != null) {
            String firstStart = firstRange.split(":", 2)[0];
            int lastColon = lastRange.lastIndexOf(':');
            String lastEnd = lastColon >= 0 ? lastRange.substring(lastColon + 1) : lastRange;
            return firstStart + ":" + lastEnd;
        }
        return firstRange != null ? firstRange : lastRange;
    }

    private static String mergeShape(String firstShape, String lastShape) {
        if (Objects.equals(firstShape, lastShape)) {
            return firstShape;
        }
        if (firstShape != null && lastShape != null) {
            return firstShape + "-" + lastShape;
        }
        return firstShape != null ? firstShape : lastShape;
    }

    private void splitLongTextWithCursor(
            String text, ChunkLocator locator, List<ChunkPiece> output, String prefix) {
        int total = text.length();
        int pos = 0;
        int overlapBudget = computeOverlapBudget(prefix);

        while (pos < total) {
            int maxEnd = largestPrefixFrom(text, pos, CHUNK_TOKEN_LIMIT, prefix);
            if (maxEnd >= total) {
                emitTailPiece(text, pos, locator, prefix, output);
                break;
            }
            int splitEnd = findNaturalSplitEnd(text, pos, maxEnd);
            String piece = text.substring(pos, splitEnd).stripTrailing();
            if (piece.isEmpty()) {
                pos = skipWhitespace(text, splitEnd, total);
                continue;
            }
            String chunkText = prefix + piece;
            output.add(new ChunkPiece(chunkText, locator, countTokens(chunkText)));
            pos = computeNextOverlapPos(text, pos, splitEnd, total, piece, overlapBudget);
        }
    }

    private int computeOverlapBudget(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return CHUNK_TOKEN_OVERLAP;
        }
        return Math.min(CHUNK_TOKEN_OVERLAP, Math.max(1, (CHUNK_TOKEN_LIMIT - countTokens(prefix)) / 4));
    }

    private void emitTailPiece(
            String text, int pos, ChunkLocator locator, String prefix, List<ChunkPiece> output) {
        String piece = text.substring(pos).stripTrailing();
        if (!piece.isEmpty()) {
            String chunkText = prefix + piece;
            output.add(new ChunkPiece(chunkText, locator, countTokens(chunkText)));
        }
    }

    private int computeNextOverlapPos(
            String text, int pos, int splitEnd, int total, String piece, int overlapBudget) {
        int nextPos = pos + largestSuffixStart(piece, overlapBudget);
        if (pos < nextPos
                && nextPos < splitEnd
                && isAsciiAlphaNum(text.charAt(nextPos - 1))
                && isAsciiAlphaNum(text.charAt(nextPos))) {
            nextPos = advancePastWord(text, nextPos, splitEnd);
        }
        nextPos = skipWhitespace(text, nextPos, splitEnd);
        return nextPos <= pos ? skipWhitespace(text, splitEnd, total) : nextPos;
    }

    private static int advancePastWord(String text, int start, int limit) {
        int adjusted = start;
        while (adjusted < limit && !Character.isWhitespace(text.charAt(adjusted))) {
            adjusted++;
        }
        adjusted = skipWhitespace(text, adjusted, limit);
        return adjusted < limit ? adjusted : start;
    }

    private static int skipWhitespace(String text, int idx, int limit) {
        while (idx < limit && Character.isWhitespace(text.charAt(idx))) {
            idx++;
        }
        return idx;
    }

    private int largestPrefixFrom(String text, int start, int tokenLimit, String prefix) {
        int low = start + 1;
        int high = text.length();
        int step = 64;
        while (start + step < high) {
            if (countTokens(prefix + text.substring(start, start + step)) <= tokenLimit) {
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
            if (countTokens(prefix + text.substring(start, mid)) <= tokenLimit) {
                best = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return best;
    }

    private int largestSuffixStart(String piece, int overlapBudget) {
        int low = 0;
        int high = piece.length();
        int best = high;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (countTokens(piece.substring(mid)) <= overlapBudget) {
                best = mid;
                high = mid - 1;
            } else {
                low = mid + 1;
            }
        }
        return best;
    }

    private static int findNaturalSplitEnd(String text, int pos, int maxEnd) {
        int minEnd = Math.max(pos + 1, maxEnd - Math.max(1, (maxEnd - pos) / 5));
        int paraIdx = text.lastIndexOf("\n\n", maxEnd - 2);
        if (paraIdx >= minEnd) {
            return paraIdx + 2;
        }
        int lineIdx = text.lastIndexOf('\n', maxEnd - 1);
        if (lineIdx >= minEnd) {
            return lineIdx + 1;
        }
        int sentenceEnd = findSentenceBreak(text, minEnd, maxEnd);
        if (sentenceEnd >= 0) {
            return sentenceEnd;
        }
        int clauseEnd = findClauseBreak(text, minEnd, maxEnd);
        return clauseEnd >= 0 ? clauseEnd : maxEnd;
    }

    private static int findSentenceBreak(String text, int minEnd, int maxEnd) {
        int textLen = text.length();
        for (int idx = maxEnd - 1; idx >= minEnd; idx--) {
            char ch = text.charAt(idx);
            if (!SENTENCE_END_PUNCTUATION.contains(ch)) {
                continue;
            }
            if (isDecimalPoint(text, idx, textLen, ch)) {
                continue;
            }
            return idx + 1;
        }
        return -1;
    }

    private static boolean isDecimalPoint(String text, int idx, int textLen, char ch) {
        return ch == '.'
                && idx > 0
                && idx + 1 < textLen
                && Character.isDigit(text.charAt(idx - 1))
                && Character.isDigit(text.charAt(idx + 1));
    }

    private static int findClauseBreak(String text, int minEnd, int maxEnd) {
        for (int idx = maxEnd - 1; idx >= minEnd; idx--) {
            if (CLAUSE_AND_SPACE_SEPARATORS.contains(text.charAt(idx))) {
                return idx + 1;
            }
        }
        return -1;
    }

    public static int countTokens(TokenCounter counter, String text) {
        return text == null || text.isEmpty() ? 0 : counter.countTokens(text);
    }

    public static int largestTokenPrefix(TokenCounter counter, String text, int budget) {
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (countTokens(counter, text.substring(0, mid)) <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    private int countTokens(String text) {
        return countTokens(tokenCounter, text);
    }

    private static boolean isAsciiAlphaNum(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9');
    }
}
