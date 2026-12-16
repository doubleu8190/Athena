package com.athena.knowledge.pipeline;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.TextBlockKind;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.springframework.http.HttpStatus;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Tika XHTML SAX 提取器与 PDF 页眉页脚去重、OOXML 归档安全校验辅助类。
 */
final class TikaDocumentExtractor {

    private TikaDocumentExtractor() {
    }

    @SuppressWarnings("null")
    static List<String> stripRepeatedPdfEdges(List<String> pages) {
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
            if (first != null) {
                firstCounts.merge(normalizeEdgeLine(first), 1, Integer::sum);
            }
            if (last != null) {
                lastCounts.merge(normalizeEdgeLine(last), 1, Integer::sum);
            }
        }
        int threshold = Math.max(2, (pages.size() + 1) / 2);
        List<String> out = new ArrayList<>(pages.size());
        for (String[] lines : splitPages) {
            out.add(stripEdgesFromPage(lines, firstCounts, lastCounts, threshold));
        }
        return out;
    }

    private static String stripEdgesFromPage(
            String[] lines,
            Map<String, Integer> firstCounts,
            Map<String, Integer> lastCounts,
            int threshold) {
        List<String> kept = new ArrayList<>(lines.length);
        int firstIdx = indexOfFirstNonBlank(lines);
        int lastIdx = indexOfLastNonBlank(lines);
        for (int i = 0; i < lines.length; i++) {
            String norm = normalizeEdgeLine(lines[i]);
            if (i == firstIdx && firstCounts.getOrDefault(norm, 0) >= threshold) {
                continue;
            }
            if (i == lastIdx && lastCounts.getOrDefault(norm, 0) >= threshold) {
                continue;
            }
            kept.add(lines[i]);
        }
        return String.join("\n", kept);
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
            if (!lines[i].trim().isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfLastNonBlank(String[] lines) {
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    static void validateOfficeArchive(byte[] content, String ext) {
        String requiredEntry = requiredOfficeEntry(ext);
        boolean foundRequired = false;
        long totalExpanded = 0;
        int entryCount = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > DocumentParserService.MAX_OFFICE_ENTRIES) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_archive_member_limit");
                }
                String name = validateOfficeEntryName(entry.getName());
                if (name.equals(requiredEntry)) {
                    foundRequired = true;
                }
                totalExpanded = drainEntryWithinLimit(zis, buffer, totalExpanded);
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

    private static String requiredOfficeEntry(String ext) {
        return switch (ext) {
            case ".docx" -> "word/document.xml";
            case ".xlsx" -> "xl/workbook.xml";
            case ".pptx" -> "ppt/presentation.xml";
            default -> throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
        };
    }

    private static String validateOfficeEntryName(String name) {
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
        return name;
    }

    private static long drainEntryWithinLimit(
            ZipInputStream zis, byte[] buffer, long totalExpanded) throws IOException {
        long expanded = totalExpanded;
        int read;
        while ((read = zis.read(buffer)) != -1) {
            expanded += read;
            if (expanded > DocumentParserService.MAX_OFFICE_EXPANDED_BYTES) {
                throw new DomainException(
                        HttpStatus.PAYLOAD_TOO_LARGE, "knowledge_archive_expanded_limit");
            }
        }
        return expanded;
    }

    /**
     * 轻量 SAX 内容提取器：将 Tika XHTML 事件映射为带页码/工作表/幻灯片/标题定位的 TextBlock。
     */
    static final class TikaSaxExtractor extends DefaultHandler {
        private final String kind;
        private final List<TextBlock> blocks = new ArrayList<>();
        private final List<String> pageTexts = new ArrayList<>();
        private final StringBuilder currentText = new StringBuilder();
        private final StringBuilder cellText = new StringBuilder();
        private final List<String> currentRowCells = new ArrayList<>();
        private String currentSheet;
        private String currentHeading;
        private int currentSlide = 0;
        private int sheetRowIndex = 0;
        private boolean inPageDiv = false;
        private boolean inSheetHeading = false;
        private boolean inRow = false;
        private boolean inCell = false;

        TikaSaxExtractor(String kind) {
            this.kind = kind;
        }

        List<TextBlock> blocks() {
            return blocks;
        }

        List<String> pageTexts() {
            return pageTexts;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attrs) {
            String tag = qName.toLowerCase(Locale.ROOT);
            String cls = attrs != null ? attrs.getValue("class") : null;
            switch (kind) {
                case "pdf" -> startPdfElement(tag, cls);
                case "pptx" -> startPptxElement(tag, cls);
                case "xlsx" -> startXlsxElement(tag);
                case "docx" -> startDocxElement(tag);
                default -> {
                }
            }
        }

        private void startPdfElement(String tag, String cls) {
            if ("div".equals(tag) && "page".equals(cls)) {
                inPageDiv = true;
                currentText.setLength(0);
            }
        }

        private void startPptxElement(String tag, String cls) {
            if ("div".equals(tag) && cls != null && cls.contains("slide-content")) {
                currentSlide++;
                currentText.setLength(0);
            } else {
                startTableElement(tag, false);
            }
        }

        private void startXlsxElement(String tag) {
            if ("h1".equals(tag)) {
                inSheetHeading = true;
                currentText.setLength(0);
            } else {
                startTableElement(tag, true);
            }
        }

        private void startDocxElement(String tag) {
            if (isHeadingTag(tag) || "p".equals(tag)) {
                currentText.setLength(0);
            } else {
                startTableElement(tag, false);
            }
        }

        private void startTableElement(String tag, boolean trackRowIndex) {
            if ("tr".equals(tag)) {
                inRow = true;
                if (trackRowIndex) {
                    sheetRowIndex++;
                }
                currentRowCells.clear();
            } else if ("td".equals(tag) || "th".equals(tag)) {
                inCell = true;
                cellText.setLength(0);
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (inCell) {
                cellText.append(ch, start, length);
            } else if (inPageDiv
                    || inSheetHeading
                    || "docx".equals(kind)
                    || ("pptx".equals(kind) && !inRow)) {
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
            switch (kind) {
                case "pdf" -> endPdfElement(tag);
                case "pptx" -> endPptxElement(tag);
                case "xlsx" -> endXlsxElement(tag);
                case "docx" -> endDocxElement(tag);
                default -> {
                }
            }
        }

        private void endPdfElement(String tag) {
            if (!inPageDiv) {
                return;
            }
            if ("p".equals(tag)) {
                appendTrailingNewline();
            } else if ("div".equals(tag)) {
                pageTexts.add(currentText.toString());
                inPageDiv = false;
                currentText.setLength(0);
            }
        }

        private void endPptxElement(String tag) {
            if (finishCellIfMatched(tag)) {
                return;
            }
            if ("tr".equals(tag) && inRow) {
                emitTableRow(
                        new ChunkLocator(
                                ChunkLocatorKind.PPTX, null, null, null, null, null, null,
                                Math.max(1, currentSlide), null, null));
                return;
            }
            if (!inRow && ("p".equals(tag) || "br".equals(tag) || "li".equals(tag))) {
                appendTrailingNewline();
            } else if ("div".equals(tag) && !inRow && currentText.length() > 0) {
                String text = DocumentParserService.normalizeExtractedText(currentText.toString());
                if (!text.isEmpty()) {
                    blocks.add(
                            new TextBlock(
                                    text,
                                    new ChunkLocator(
                                            ChunkLocatorKind.PPTX, null, null, null, null, null, null,
                                            Math.max(1, currentSlide), null, null)));
                }
                currentText.setLength(0);
            }
        }

        private void endXlsxElement(String tag) {
            if ("h1".equals(tag) && inSheetHeading) {
                currentSheet = currentText.toString().trim();
                sheetRowIndex = 0;
                inSheetHeading = false;
                currentText.setLength(0);
            } else if (finishCellIfMatched(tag)) {
                return;
            } else if ("tr".equals(tag) && inRow) {
                emitTableRow(
                        new ChunkLocator(
                                ChunkLocatorKind.XLSX, null, sheetRowIndex, sheetRowIndex, null,
                                currentSheet, "R" + sheetRowIndex, null, null, null));
            }
        }

        private void endDocxElement(String tag) {
            if (finishCellIfMatched(tag)) {
                return;
            }
            if ("tr".equals(tag) && inRow) {
                emitTableRow(
                        new ChunkLocator(
                                ChunkLocatorKind.DOCX, null, null, null, currentHeading, null, null, null, null, null));
                return;
            }
            if (isHeadingTag(tag)) {
                String h = DocumentParserService.normalizeExtractedText(currentText.toString());
                if (!h.isEmpty()) {
                    currentHeading = h;
                    blocks.add(
                            new TextBlock(
                                    h,
                                    new ChunkLocator(
                                            ChunkLocatorKind.DOCX, null, null, null, currentHeading,
                                            null, null, null, null, null)));
                }
                currentText.setLength(0);
            } else if ("p".equals(tag) && !inRow) {
                String p = DocumentParserService.normalizeExtractedText(currentText.toString());
                if (!p.isEmpty()) {
                    blocks.add(
                            new TextBlock(
                                    p,
                                    new ChunkLocator(
                                            ChunkLocatorKind.DOCX, null, null, null, currentHeading,
                                            null, null, null, null, null)));
                }
                currentText.setLength(0);
            }
        }

        private boolean finishCellIfMatched(String tag) {
            if (("td".equals(tag) || "th".equals(tag)) && inCell) {
                currentRowCells.add(cellText.toString().trim());
                inCell = false;
                cellText.setLength(0);
                return true;
            }
            return false;
        }

        private void emitTableRow(ChunkLocator locator) {
            String joined = String.join(" | ", currentRowCells).trim();
            if (!joined.replace("|", "").trim().isEmpty()) {
                blocks.add(new TextBlock(joined, locator, TextBlockKind.TABLE_ROW));
            }
            inRow = false;
        }

        private void appendTrailingNewline() {
            if (currentText.length() > 0 && currentText.charAt(currentText.length() - 1) != '\n') {
                currentText.append('\n');
            }
        }

        private static boolean isHeadingTag(String tag) {
            return tag.length() == 2 && tag.charAt(0) == 'h' && tag.charAt(1) >= '1' && tag.charAt(1) <= '6';
        }
    }
}
