package com.athena.knowledge.pipeline;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.TextBlockKind;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.TikaDocumentExtractor.TikaSaxExtractor;
import com.athena.web.DomainException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.microsoft.ooxml.OOXMLParser;
import org.apache.tika.parser.pdf.PDFParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.xml.sax.helpers.DefaultHandler;

/**
 * 知识库多格式文档校验与解析服务（基于 Apache Tika 统一解析 PDF/DOCX/XLSX/PPTX，保留安全门禁与 OCR 扩展点）。
 */
@Service
public class DocumentParserService {

    public static final int MAX_FILE_BYTES = KnowledgeModels.MAX_ORIGINAL_BYTES;
    public static final int MAX_EXTRACTED_CHARS = 10_000_000;
    public static final int MAX_PDF_PAGES = 500;
    public static final long MAX_OFFICE_EXPANDED_BYTES = 100L * 1024L * 1024L;
    public static final int MAX_OFFICE_ENTRIES = 4096;
    public static final long MAX_IMAGE_PIXELS = 40_000_000L;

    private static final Pattern TOC_DOT_LEADER = Pattern.compile("[ \\t]*(?:[.·…][ \\t]*){4,}");
    private static final Pattern EXCESS_NEWLINES = Pattern.compile("\\n{3,}");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)(?:\\s+#+)?\\s*$");
    private static final Pattern MD_FENCE_OPEN = Pattern.compile("^\\s*(?:(`{3,})[^`]*|(~{3,}).*)$");

    private static final Map<String, String> MEDIA_TYPES = Map.ofEntries(
            Map.entry(".txt", "text/plain"),
            Map.entry(".md", "text/markdown"),
            Map.entry(".csv", "text/csv"),
            Map.entry(".json", "application/json"),
            Map.entry(".pdf", "application/pdf"),
            Map.entry(
                    ".docx",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry(
                    ".xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry(
                    ".pptx",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".gif", "image/gif"),
            Map.entry(".bmp", "image/bmp"),
            Map.entry(".tif", "image/tiff"),
            Map.entry(".tiff", "image/tiff"));

    private static final Parser TIKA_PDF_PARSER = new PDFParser();
    private static final Parser TIKA_OOXML_PARSER = new OOXMLParser();

    /**
     * 可选图片/PDF OCR 扩展点（默认未配置或未启用时仅输出图片元数据或跳过）。
     */
    @FunctionalInterface
    public interface OcrEngine {
        List<TextBlock> recognize(byte[] imageBytes, String mediaType);

        default boolean isEnabled() {
            return true;
        }

        default Map<Integer, String> recognizePdfPages(
                byte[] pdfBytes, String filename, List<Integer> pages) {
            return Map.of();
        }
    }

    private final OcrEngine ocrEngine;
    private final int minTextChars;

    @Autowired
    public DocumentParserService(OcrEngine ocrEngine, OcrProperties ocrProperties) {
        this.ocrEngine = ocrEngine;
        this.minTextChars = Math.max(0, ocrProperties.getMinTextChars());
    }

    public DocumentParserService(OcrEngine ocrEngine, AthenaProperties properties) {
        this(ocrEngine, properties.getOcr());
    }

    public String resolveMediaType(String filename) {
        return MEDIA_TYPES.get(extractExtension(filename));
    }

    public void validateUpload(String filename, byte[] content) {
        if (content == null || content.length == 0 || content.length > MAX_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_file_size_invalid");
        }
        String ext = requireSupportedExtension(filename);
        switch (ext) {
            case ".txt", ".md", ".csv", ".json" -> {
                decodeUtf8(content);
                if (content.length > MAX_EXTRACTED_CHARS) {
                    throw new DomainException(
                            HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_extracted_text_limit");
                }
            }
            case ".pdf" -> validatePdf(content);
            case ".docx", ".xlsx", ".pptx" -> TikaDocumentExtractor.validateOfficeArchive(content, ext);
            case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff" ->
                validateImage(content, ext);
            default -> throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
        }
    }

    public ParsedDocument parse(String filename, byte[] content) {
        if (content == null || content.length == 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_size_invalid");
        }
        String ext = requireSupportedExtension(filename);
        ParsedDocument doc = switch (ext) {
            case ".txt", ".csv", ".json" -> parsePlainText(decodeUtf8(content), ext);
            case ".md" -> parseMarkdown(decodeUtf8(content));
            case ".pdf" -> parsePdfWithTika(filename, content);
            case ".docx", ".xlsx", ".pptx" -> parseOfficeWithTika(ext, content);
            case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff" ->
                parseImage(content, MEDIA_TYPES.get(ext));
            default -> throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
        };
        verifyExtractedCharLimit(doc);
        return doc;
    }

    private static String requireSupportedExtension(String filename) {
        String ext = extractExtension(filename);
        if (".doc".equals(ext) || ".xls".equals(ext) || ".ppt".equals(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_legacy_office_unsupported");
        }
        if (!MEDIA_TYPES.containsKey(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
        }
        return ext;
    }

    private static void verifyExtractedCharLimit(ParsedDocument doc) {
        long totalChars = 0;
        for (TextBlock b : doc.blocks()) {
            totalChars += b.text().length();
            if (totalChars > MAX_EXTRACTED_CHARS) {
                throw new DomainException(
                        HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_extracted_text_limit");
            }
        }
    }

    // ---------------- 文本与 Markdown ----------------

    private ParsedDocument parsePlainText(String text, String ext) {
        List<TextBlock> blocks = new ArrayList<>();
        String[] lines = text.split("\\R", -1);
        ChunkLocatorKind kind = ".txt".equals(ext)
                ? ChunkLocatorKind.TEXT
                : ChunkLocatorKind.fromValue(ext.substring(1));
        for (int i = 0; i < lines.length; i++) {
            String cleaned = cleanTocDotLeaders(lines[i]).stripTrailing();
            if (!cleaned.trim().isEmpty()) {
                blocks.add(
                        new TextBlock(
                                cleaned,
                                new ChunkLocator(
                                        kind, null, i + 1, i + 1, null, null, null, null, null, null)));
            }
        }
        return new ParsedDocument(blocks);
    }

    private ParsedDocument parseMarkdown(String text) {
        String[] lines = text.split("\\R", -1);
        MarkdownParseState state = new MarkdownParseState();
        for (int i = 0; i < lines.length; i++) {
            state.consumeLine(lines[i], i + 1);
        }
        state.flushOpenFence(lines.length);
        return new ParsedDocument(state.blocks);
    }

    private static final class MarkdownParseState {
        final List<TextBlock> blocks = new ArrayList<>();
        private final List<int[]> headingLevels = new ArrayList<>();
        private final List<String> headingTitles = new ArrayList<>();
        private final List<String> fenceLines = new ArrayList<>();
        private String currentHeading;
        private boolean inFence;
        private char fenceChar;
        private int fenceLen;
        private int fenceStartLine;

        void consumeLine(String line, int lineNo) {
            if (inFence) {
                consumeFenceLine(line, lineNo);
                return;
            }
            Matcher fenceMatcher = MD_FENCE_OPEN.matcher(line);
            if (fenceMatcher.matches()) {
                openFence(fenceMatcher, lineNo);
                return;
            }
            Matcher headingMatcher = MD_HEADING.matcher(line);
            if (headingMatcher.matches()) {
                consumeHeading(headingMatcher, lineNo);
                return;
            }
            String cleaned = cleanTocDotLeaders(line).trim();
            if (!cleaned.isEmpty()) {
                blocks.add(new TextBlock(cleaned, mdLocator(lineNo, lineNo, currentHeading)));
            }
        }

        private void consumeFenceLine(String line, int lineNo) {
            String trimmed = line.trim();
            final char fc = fenceChar;
            if (trimmed.length() >= fenceLen && trimmed.chars().allMatch(c -> c == fc)) {
                emitFenceBlock(lineNo);
                inFence = false;
                fenceLines.clear();
            } else {
                fenceLines.add(line);
            }
        }

        private void openFence(Matcher fenceMatcher, int lineNo) {
            String marker = fenceMatcher.group(1) != null ? fenceMatcher.group(1) : fenceMatcher.group(2);
            inFence = true;
            fenceChar = marker.charAt(0);
            fenceLen = marker.length();
            fenceStartLine = lineNo;
            fenceLines.clear();
        }

        private void consumeHeading(Matcher headingMatcher, int lineNo) {
            int level = headingMatcher.group(1).length();
            String title = headingMatcher.group(2).trim();
            while (!headingLevels.isEmpty() && headingLevels.get(headingLevels.size() - 1)[0] >= level) {
                headingLevels.remove(headingLevels.size() - 1);
                headingTitles.remove(headingTitles.size() - 1);
            }
            headingLevels.add(new int[] { level });
            headingTitles.add(title);
            currentHeading = String.join(" > ", headingTitles);
            blocks.add(new TextBlock(title, mdLocator(lineNo, lineNo, currentHeading)));
        }

        void flushOpenFence(int totalLines) {
            if (inFence && !fenceLines.isEmpty()) {
                emitFenceBlock(totalLines);
            }
        }

        private void emitFenceBlock(int endLine) {
            String codeText = String.join("\n", fenceLines).trim();
            if (!codeText.isEmpty()) {
                blocks.add(
                        new TextBlock(
                                codeText, mdLocator(fenceStartLine, endLine, currentHeading), TextBlockKind.CODE));
            }
        }

        private static ChunkLocator mdLocator(int startLine, int endLine, String heading) {
            return new ChunkLocator(
                    ChunkLocatorKind.MD, null, startLine, endLine, heading, null, null, null, null, null);
        }
    }

    // ---------------- Apache Tika 统一解析 PDF & OOXML ----------------

    private void validatePdf(byte[] content) {
        if (!hasPdfHeader(content)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
        try {
            Metadata meta = new Metadata();
            TIKA_PDF_PARSER.parse(
                    new ByteArrayInputStream(content),
                    new DefaultHandler(),
                    meta,
                    new ParseContext());
            String pagesStr = meta.get("xmpTPg:NPages");
            if (pagesStr != null && Integer.parseInt(pagesStr.trim()) > MAX_PDF_PAGES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_page_limit");
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_invalid");
        }
    }

    private static boolean hasPdfHeader(byte[] content) {
        return content.length >= 5
                && content[0] == '%'
                && content[1] == 'P'
                && content[2] == 'D'
                && content[3] == 'F'
                && content[4] == '-';
    }

    private ParsedDocument parsePdfWithTika(String filename, byte[] content) {
        try {
            Metadata meta = new Metadata();
            meta.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
            TikaSaxExtractor handler = new TikaSaxExtractor("pdf");
            TIKA_PDF_PARSER.parse(
                    new ByteArrayInputStream(content), handler, meta, new ParseContext());
            List<String> rawPages = handler.pageTexts();
            if (rawPages.size() > MAX_PDF_PAGES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_page_limit");
            }
            Map<Integer, String> ocrPages = runPdfOcrForSparsePages(filename, content, rawPages);
            List<String> cleanedPages = TikaDocumentExtractor.stripRepeatedPdfEdges(rawPages);
            return new ParsedDocument(buildPdfBlocks(cleanedPages, ocrPages));
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_invalid");
        }
    }

    private Map<Integer, String> runPdfOcrForSparsePages(
            String filename, byte[] content, List<String> rawPages) {
        if (!ocrEngine.isEnabled()) {
            return Map.of();
        }
        List<Integer> sparsePages = new ArrayList<>();
        for (int i = 0; i < rawPages.size(); i++) {
            if (rawPages.get(i).trim().length() < minTextChars) {
                sparsePages.add(i + 1);
            }
        }
        return sparsePages.isEmpty()
                ? Map.of()
                : ocrEngine.recognizePdfPages(content, filename, sparsePages);
    }

    private static List<TextBlock> buildPdfBlocks(
            List<String> cleanedPages, Map<Integer, String> ocrPages) {
        List<TextBlock> blocks = new ArrayList<>();
        for (int i = 0; i < cleanedPages.size(); i++) {
            int pageNo = i + 1;
            String pageText = normalizeExtractedText(cleanedPages.get(i));
            if (ocrPages.containsKey(pageNo)) {
                String ocrText = normalizeExtractedText(ocrPages.get(pageNo));
                if (!ocrText.isEmpty()) {
                    pageText = ocrText;
                }
            }
            if (!pageText.isEmpty()) {
                blocks.add(
                        new TextBlock(
                                pageText,
                                new ChunkLocator(
                                        ChunkLocatorKind.PDF, pageNo, null, null, null, null, null, null, null, null)));
            }
        }
        return blocks;
    }

    private ParsedDocument parseOfficeWithTika(String ext, byte[] content) {
        try {
            String kind = ext.substring(1);
            Metadata meta = new Metadata();
            meta.set(Metadata.CONTENT_TYPE, MEDIA_TYPES.get(ext));
            TikaSaxExtractor handler = new TikaSaxExtractor(kind);
            TIKA_OOXML_PARSER.parse(
                    new ByteArrayInputStream(content), handler, meta, new ParseContext());
            return new ParsedDocument(handler.blocks());
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
    }

    // ---------------- 安全门禁与图片处理 ----------------

    private void validateImage(byte[] content, String ext) {
        validateImageDimensions(content);
        validateImageSignature(content, ext);
    }

    private void validateImageDimensions(byte[] content) {
        try (InputStream in = new ByteArrayInputStream(content)) {
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
            }
            long pixels = (long) image.getWidth() * (long) image.getHeight();
            if (pixels > MAX_IMAGE_PIXELS) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_too_large");
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
        }
    }

    private static void validateImageSignature(byte[] content, String ext) {
        if (".png".equals(ext) && !hasPngHeader(content)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
        if ((".jpg".equals(ext) || ".jpeg".equals(ext)) && !hasJpegHeader(content)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
    }

    private static boolean hasPngHeader(byte[] content) {
        return content.length >= 4
                && (content[0] & 0xFF) == 0x89
                && content[1] == 'P'
                && content[2] == 'N'
                && content[3] == 'G';
    }

    private static boolean hasJpegHeader(byte[] content) {
        return content.length >= 2
                && (content[0] & 0xFF) == 0xFF
                && (content[1] & 0xFF) == 0xD8;
    }

    private ParsedDocument parseImage(byte[] content, String mediaType) {
        if (ocrEngine.isEnabled()) {
            List<TextBlock> ocrBlocks = ocrEngine.recognize(content, mediaType);
            if (ocrBlocks != null && !ocrBlocks.isEmpty()) {
                return new ParsedDocument(ocrBlocks);
            }
        }
        try (InputStream in = new ByteArrayInputStream(content)) {
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
            }
            String desc = String.format(
                    Locale.ROOT,
                    "[Image %s %dx%d]",
                    mediaType,
                    image.getWidth(),
                    image.getHeight());
            return new ParsedDocument(
                    List.of(
                            new TextBlock(
                                    desc,
                                    new ChunkLocator(
                                            ChunkLocatorKind.IMAGE,
                                            null, null, null, null, null, null, null, null, null))));
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer cb = decoder.decode(ByteBuffer.wrap(bytes));
            String s = cb.toString();
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (CharacterCodingException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_text_encoding_unsupported");
        }
    }

    private static String extractExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot).trim().toLowerCase(Locale.ROOT);
    }

    private static String cleanTocDotLeaders(String line) {
        return line == null ? "" : TOC_DOT_LEADER.matcher(line).replaceAll(" ");
    }

    static String normalizeExtractedText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = cleanTocDotLeaders(raw.replace("\r\n", "\n").replace('\r', '\n'));
        return EXCESS_NEWLINES.matcher(cleaned).replaceAll("\n\n").trim();
    }
}
