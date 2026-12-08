package com.athena.knowledge.pipeline;

import com.athena.config.AthenaProperties;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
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
import org.xml.sax.Attributes;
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

    private static final Map<String, String> MEDIA_TYPES =
            Map.ofEntries(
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
    public DocumentParserService(
            Optional<OcrEngine> ocrEngine, Optional<AthenaProperties> properties) {
        this.ocrEngine = ocrEngine != null ? ocrEngine.orElse(null) : null;
        int configuredMinChars = 20;
        if (properties != null && properties.isPresent() && properties.get().getOcr() != null) {
            configuredMinChars = Math.max(0, properties.get().getOcr().getMinTextChars());
        }
        this.minTextChars = configuredMinChars;
    }

    public DocumentParserService(Optional<OcrEngine> ocrEngine) {
        this(ocrEngine, Optional.empty());
    }

    public DocumentParserService() {
        this.ocrEngine = null;
        this.minTextChars = 20;
    }

    public String resolveMediaType(String filename) {
        return MEDIA_TYPES.get(extractExtension(filename));
    }

    public void validateUpload(String filename, byte[] content) {
        if (content == null || content.length == 0 || content.length > MAX_FILE_BYTES) {
            throw new DomainException(HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_file_size_invalid");
        }
        String ext = extractExtension(filename);
        if (".doc".equals(ext) || ".xls".equals(ext) || ".ppt".equals(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_legacy_office_unsupported");
        }
        if (!MEDIA_TYPES.containsKey(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
        }

        switch (ext) {
            case ".txt", ".md", ".csv", ".json" -> {
                decodeUtf8(content);
                if (content.length > MAX_EXTRACTED_CHARS) {
                    throw new DomainException(
                            HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_extracted_text_limit");
                }
            }
            case ".pdf" -> validatePdf(content);
            case ".docx", ".xlsx", ".pptx" -> validateOfficeArchive(content, ext);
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
        String ext = extractExtension(filename);
        if (".doc".equals(ext) || ".xls".equals(ext) || ".ppt".equals(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_legacy_office_unsupported");
        }
        if (!MEDIA_TYPES.containsKey(ext)) {
            throw new DomainException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
        }

        ParsedDocument doc =
                switch (ext) {
                    case ".txt", ".csv", ".json" -> parsePlainText(decodeUtf8(content), ext);
                    case ".md" -> parseMarkdown(decodeUtf8(content));
                    case ".pdf" -> parsePdfWithTika(filename, content);
                    case ".docx", ".xlsx", ".pptx" -> parseOfficeWithTika(ext, content);
                    case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff" ->
                            parseImage(content, MEDIA_TYPES.get(ext));
                    default -> throw new DomainException(
                            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "knowledge_file_type_unsupported");
                };

        long totalChars = 0;
        for (TextBlock b : doc.blocks()) {
            totalChars += b.text().length();
            if (totalChars > MAX_EXTRACTED_CHARS) {
                throw new DomainException(
                        HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_extracted_text_limit");
            }
        }
        return doc;
    }

    // ---------------- 文本与 Markdown ----------------

    private ParsedDocument parsePlainText(String text, String ext) {
        List<TextBlock> blocks = new ArrayList<>();
        String[] lines = text.split("\\R", -1);
        String kind = ".txt".equals(ext) ? "text" : ext.substring(1);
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
        List<TextBlock> blocks = new ArrayList<>();
        List<int[]> headingLevels = new ArrayList<>();
        List<String> headingTitles = new ArrayList<>();
        String currentHeading = null;

        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        int fenceStartLine = 0;
        List<String> fenceLines = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            if (inFence) {
                String trimmed = line.trim();
                final char fc = fenceChar;
                if (trimmed.length() >= fenceLen && trimmed.chars().allMatch(c -> c == fc)) {
                    String codeText = String.join("\n", fenceLines).trim();
                    if (!codeText.isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        codeText,
                                        new ChunkLocator("md", null, fenceStartLine, lineNo, currentHeading, null, null, null, null, null),
                                        "code"));
                    }
                    inFence = false;
                    fenceLines.clear();
                } else {
                    fenceLines.add(line);
                }
                continue;
            }

            Matcher fenceMatcher = MD_FENCE_OPEN.matcher(line);
            if (fenceMatcher.matches()) {
                String marker = fenceMatcher.group(1) != null ? fenceMatcher.group(1) : fenceMatcher.group(2);
                inFence = true;
                fenceChar = marker.charAt(0);
                fenceLen = marker.length();
                fenceStartLine = lineNo;
                fenceLines.clear();
                continue;
            }

            Matcher headingMatcher = MD_HEADING.matcher(line);
            if (headingMatcher.matches()) {
                int level = headingMatcher.group(1).length();
                String title = headingMatcher.group(2).trim();
                while (!headingLevels.isEmpty() && headingLevels.get(headingLevels.size() - 1)[0] >= level) {
                    headingLevels.remove(headingLevels.size() - 1);
                    headingTitles.remove(headingTitles.size() - 1);
                }
                headingLevels.add(new int[] {level});
                headingTitles.add(title);
                currentHeading = String.join(" > ", headingTitles);
                blocks.add(
                        new TextBlock(
                                title,
                                new ChunkLocator("md", null, lineNo, lineNo, currentHeading, null, null, null, null, null)));
                continue;
            }

            String cleaned = cleanTocDotLeaders(line).trim();
            if (!cleaned.isEmpty()) {
                blocks.add(
                        new TextBlock(
                                cleaned,
                                new ChunkLocator("md", null, lineNo, lineNo, currentHeading, null, null, null, null, null)));
            }
        }
        if (inFence && !fenceLines.isEmpty()) {
            String codeText = String.join("\n", fenceLines).trim();
            if (!codeText.isEmpty()) {
                blocks.add(
                        new TextBlock(
                                codeText,
                                new ChunkLocator("md", null, fenceStartLine, lines.length, currentHeading, null, null, null, null, null),
                                "code"));
            }
        }
        return new ParsedDocument(blocks);
    }

    // ---------------- Apache Tika 统一解析 PDF & OOXML ----------------

    private void validatePdf(byte[] content) {
        if (content.length < 5
                || content[0] != '%'
                || content[1] != 'P'
                || content[2] != 'D'
                || content[3] != 'F'
                || content[4] != '-') {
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

    private ParsedDocument parsePdfWithTika(String filename, byte[] content) {
        try {
            Metadata meta = new Metadata();
            meta.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
            TikaSaxExtractor handler = new TikaSaxExtractor("pdf");
            TIKA_PDF_PARSER.parse(
                    new ByteArrayInputStream(content), handler, meta, new ParseContext());
            int totalPages = handler.pageTexts.size();
            if (totalPages > MAX_PDF_PAGES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_page_limit");
            }

            List<Integer> sparsePages = new ArrayList<>();
            for (int i = 0; i < totalPages; i++) {
                if (handler.pageTexts.get(i).trim().length() < minTextChars) {
                    sparsePages.add(i + 1);
                }
            }
            Map<Integer, String> ocrPages = Map.of();
            if (!sparsePages.isEmpty() && ocrEngine != null && ocrEngine.isEnabled()) {
                ocrPages = ocrEngine.recognizePdfPages(content, filename, sparsePages);
            }

            List<String> cleanedPages = stripRepeatedPdfEdges(handler.pageTexts);
            List<TextBlock> blocks = new ArrayList<>();
            for (int i = 0; i < totalPages; i++) {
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
                                    new ChunkLocator("pdf", pageNo, null, null, null, null, null, null, null, null)));
                }
            }
            return new ParsedDocument(blocks);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_invalid");
        }
    }

    private static List<String> stripRepeatedPdfEdges(List<String> pages) {
        if (pages.size() < 2) {
            return pages;
        }
        Map<String, Integer> firstCounts = new HashMap<>();
        Map<String, Integer> lastCounts = new HashMap<>();
        List<String[]> splitPages = new ArrayList<>(pages.size());
        for (String p : pages) {
            String[] lines = p.split("\\R");
            splitPages.add(lines);
            String first = firstNonBlankLine(lines);
            String last = lastNonBlankLine(lines);
            if (first != null) firstCounts.merge(normalizeEdgeLine(first), 1, Integer::sum);
            if (last != null) lastCounts.merge(normalizeEdgeLine(last), 1, Integer::sum);
        }
        int threshold = Math.max(2, (pages.size() + 1) / 2);
        List<String> out = new ArrayList<>(pages.size());
        for (String[] lines : splitPages) {
            List<String> kept = new ArrayList<>(lines.length);
            int firstIdx = indexOfFirstNonBlank(lines);
            int lastIdx = indexOfLastNonBlank(lines);
            for (int i = 0; i < lines.length; i++) {
                String norm = normalizeEdgeLine(lines[i]);
                if (i == firstIdx && firstCounts.getOrDefault(norm, 0) >= threshold) continue;
                if (i == lastIdx && lastCounts.getOrDefault(norm, 0) >= threshold) continue;
                kept.add(lines[i]);
            }
            out.add(String.join("\n", kept));
        }
        return out;
    }

    private static String normalizeEdgeLine(String s) {
        return s == null ? "" : s.trim().replaceAll("\\d+", "#");
    }

    private static String firstNonBlankLine(String[] lines) {
        int idx = indexOfFirstNonBlank(lines);
        return idx >= 0 ? lines[idx].trim() : null;
    }

    private static String lastNonBlankLine(String[] lines) {
        int idx = indexOfLastNonBlank(lines);
        return idx >= 0 ? lines[idx].trim() : null;
    }

    private static int indexOfFirstNonBlank(String[] lines) {
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) return i;
        }
        return -1;
    }

    private static int indexOfLastNonBlank(String[] lines) {
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) return i;
        }
        return -1;
    }

    private ParsedDocument parseOfficeWithTika(String ext, byte[] content) {
        try {
            String kind = ext.substring(1);
            Metadata meta = new Metadata();
            meta.set(Metadata.CONTENT_TYPE, MEDIA_TYPES.get(ext));
            TikaSaxExtractor handler = new TikaSaxExtractor(kind);
            TIKA_OOXML_PARSER.parse(
                    new ByteArrayInputStream(content), handler, meta, new ParseContext());
            return new ParsedDocument(handler.blocks);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
    }

    /**
     * 轻量 SAX 内容提取器：将 Tika XHTML 事件映射为带页码/工作表/幻灯片/标题定位的 TextBlock。
     */
    private static final class TikaSaxExtractor extends DefaultHandler {
        private final String kind;
        private final List<TextBlock> blocks = new ArrayList<>();
        private final List<String> pageTexts = new ArrayList<>();
        private final StringBuilder currentText = new StringBuilder();
        private final StringBuilder cellText = new StringBuilder();
        private final List<String> currentRowCells = new ArrayList<>();
        private String currentSheet;
        private String currentHeading;
        private int currentPage = 0;
        private int currentSlide = 0;
        private int sheetRowIndex = 0;
        private boolean inPageDiv = false;
        private boolean inSheetHeading = false;
        private boolean inRow = false;
        private boolean inCell = false;

        TikaSaxExtractor(String kind) {
            this.kind = kind;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attrs) {
            String tag = qName.toLowerCase(Locale.ROOT);
            String cls = attrs != null ? attrs.getValue("class") : null;
            if ("pdf".equals(kind) && "div".equals(tag) && "page".equals(cls)) {
                inPageDiv = true;
                currentPage++;
                currentText.setLength(0);
            } else if ("pptx".equals(kind)) {
                if ("div".equals(tag) && cls != null && cls.contains("slide-content")) {
                    currentSlide++;
                    currentText.setLength(0);
                } else if ("tr".equals(tag)) {
                    inRow = true;
                    currentRowCells.clear();
                } else if ("td".equals(tag) || "th".equals(tag)) {
                    inCell = true;
                    cellText.setLength(0);
                }
            } else if ("xlsx".equals(kind)) {
                if ("h1".equals(tag)) {
                    inSheetHeading = true;
                    currentText.setLength(0);
                } else if ("tr".equals(tag)) {
                    inRow = true;
                    sheetRowIndex++;
                    currentRowCells.clear();
                } else if ("td".equals(tag) || "th".equals(tag)) {
                    inCell = true;
                    cellText.setLength(0);
                }
            } else if ("docx".equals(kind)) {
                if (tag.matches("h[1-6]") || "p".equals(tag)) {
                    currentText.setLength(0);
                } else if ("tr".equals(tag)) {
                    inRow = true;
                    currentRowCells.clear();
                } else if ("td".equals(tag) || "th".equals(tag)) {
                    inCell = true;
                    cellText.setLength(0);
                }
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (inCell) {
                cellText.append(ch, start, length);
            } else if (inPageDiv || inSheetHeading || "docx".equals(kind) || ("pptx".equals(kind) && !inRow)) {
                currentText.append(ch, start, length);
            }
        }

        @Override
        public void ignorableWhitespace(char[] ch, int start, int length) {
            if (inPageDiv) {
                currentText.append(ch, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            String tag = qName.toLowerCase(Locale.ROOT);
            if ("pdf".equals(kind) && "p".equals(tag) && inPageDiv) {
                if (currentText.length() > 0 && currentText.charAt(currentText.length() - 1) != '\n') {
                    currentText.append('\n');
                }
            } else if ("pdf".equals(kind) && "div".equals(tag) && inPageDiv) {
                pageTexts.add(currentText.toString());
                inPageDiv = false;
                currentText.setLength(0);
            } else if ("pptx".equals(kind)) {
                if (("td".equals(tag) || "th".equals(tag)) && inCell) {
                    currentRowCells.add(cellText.toString().trim());
                    inCell = false;
                    cellText.setLength(0);
                } else if ("tr".equals(tag) && inRow) {
                    String joined = String.join(" | ", currentRowCells).trim();
                    if (!joined.replace("|", "").trim().isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        joined,
                                        new ChunkLocator("pptx", null, null, null, null, null, null, Math.max(1, currentSlide), null, null),
                                        "table_row"));
                    }
                    inRow = false;
                } else if (!inRow && ("p".equals(tag) || "br".equals(tag) || "li".equals(tag))) {
                    if (currentText.length() > 0 && currentText.charAt(currentText.length() - 1) != '\n') {
                        currentText.append('\n');
                    }
                } else if ("div".equals(tag) && !inRow && currentText.length() > 0) {
                    String text = normalizeExtractedText(currentText.toString());
                    if (!text.isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        text,
                                        new ChunkLocator("pptx", null, null, null, null, null, null, Math.max(1, currentSlide), null, null)));
                    }
                    currentText.setLength(0);
                }
            } else if ("xlsx".equals(kind)) {
                if ("h1".equals(tag) && inSheetHeading) {
                    currentSheet = currentText.toString().trim();
                    sheetRowIndex = 0;
                    inSheetHeading = false;
                    currentText.setLength(0);
                } else if (("td".equals(tag) || "th".equals(tag)) && inCell) {
                    currentRowCells.add(cellText.toString().trim());
                    inCell = false;
                    cellText.setLength(0);
                } else if ("tr".equals(tag) && inRow) {
                    String joined = String.join(" | ", currentRowCells).trim();
                    if (!joined.replace("|", "").trim().isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        joined,
                                        new ChunkLocator("xlsx", null, sheetRowIndex, sheetRowIndex, null, currentSheet, "R" + sheetRowIndex, null, null, null),
                                        "table_row"));
                    }
                    inRow = false;
                }
            } else if ("docx".equals(kind)) {
                if (("td".equals(tag) || "th".equals(tag)) && inCell) {
                    currentRowCells.add(cellText.toString().trim());
                    inCell = false;
                    cellText.setLength(0);
                } else if ("tr".equals(tag) && inRow) {
                    String joined = String.join(" | ", currentRowCells).trim();
                    if (!joined.replace("|", "").trim().isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        joined,
                                        new ChunkLocator("docx", null, null, null, currentHeading, null, null, null, null, null),
                                        "table_row"));
                    }
                    inRow = false;
                } else if (tag.matches("h[1-6]")) {
                    String h = normalizeExtractedText(currentText.toString());
                    if (!h.isEmpty()) {
                        currentHeading = h;
                        blocks.add(
                                new TextBlock(
                                        h,
                                        new ChunkLocator("docx", null, null, null, currentHeading, null, null, null, null, null)));
                    }
                    currentText.setLength(0);
                } else if ("p".equals(tag) && !inRow) {
                    String p = normalizeExtractedText(currentText.toString());
                    if (!p.isEmpty()) {
                        blocks.add(
                                new TextBlock(
                                        p,
                                        new ChunkLocator("docx", null, null, null, currentHeading, null, null, null, null, null)));
                    }
                    currentText.setLength(0);
                }
            }
        }
    }

    // ---------------- 安全门禁与图片处理 ----------------

    private void validateOfficeArchive(byte[] content, String ext) {
        String requiredEntry =
                switch (ext) {
                    case ".docx" -> "word/document.xml";
                    case ".xlsx" -> "xl/workbook.xml";
                    case ".pptx" -> "ppt/presentation.xml";
                    default -> throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
                };
        boolean foundRequired = false;
        long totalExpanded = 0;
        int entryCount = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_OFFICE_ENTRIES) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_archive_member_limit");
                }
                String name = entry.getName();
                if (name == null || name.startsWith("/") || name.contains("..")) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("encryptedpackage") || lower.equals("encryptioninfo")) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_archive_encrypted");
                }
                if (lower.endsWith("vbaproject.bin")) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_macro_unsupported");
                }
                if (name.equals(requiredEntry)) {
                    foundRequired = true;
                }
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    totalExpanded += read;
                    if (totalExpanded > MAX_OFFICE_EXPANDED_BYTES) {
                        throw new DomainException(
                                HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_archive_expanded_limit");
                    }
                }
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
        if (!foundRequired) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
    }

    private void validateImage(byte[] content, String ext) {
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
        if (".png".equals(ext)
                && (content.length < 4
                        || (content[0] & 0xFF) != 0x89
                        || content[1] != 'P'
                        || content[2] != 'N'
                        || content[3] != 'G')) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
        if ((".jpg".equals(ext) || ".jpeg".equals(ext))
                && (content.length < 2
                        || (content[0] & 0xFF) != 0xFF
                        || (content[1] & 0xFF) != 0xD8)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        }
    }

    private ParsedDocument parseImage(byte[] content, String mediaType) {
        if (ocrEngine != null && ocrEngine.isEnabled()) {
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
            String desc =
                    String.format(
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
                                            "image", null, null, null, null, null, null, null, null, null))));
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
        }
    }

    private static String decodeUtf8(byte[] bytes) {
        CharsetDecoder decoder =
                StandardCharsets.UTF_8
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

    private static String normalizeExtractedText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = cleanTocDotLeaders(raw.replace("\r\n", "\n").replace('\r', '\n'));
        return EXCESS_NEWLINES.matcher(cleaned).replaceAll("\n\n").trim();
    }
}
