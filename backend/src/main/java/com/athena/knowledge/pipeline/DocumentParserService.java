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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.athena.knowledge.model.KnowledgeModels;

/**
 * 知识库多格式文档校验与解析服务（PDFBox、Apache POI、TXT/Markdown/CSV/JSON 与图片元数据 + OCR 扩展点）。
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
    private static final Pattern DIGITS = Pattern.compile("\\d+");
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

    /**
     * 可选图片/PDF OCR 扩展点（默认未配置或未启用时仅输出图片元数据或跳过）。
     */
    @FunctionalInterface
    public interface OcrEngine {
        List<TextBlock> recognize(byte[] imageBytes, String mediaType);

        /**
         * 是否已启用远程 OCR 服务（未配置 BASE_URL 时返回 false 以保持降级元数据行为）。
         */
        default boolean isEnabled() {
            return true;
        }

        /**
         * 针对混合型 PDF 的稀疏页执行按页分批 OCR 识别，返回页码（1-based）到识别文本的映射。
         */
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

    /**
     * 根据文件名解析受支持的 MIME 类型；不支持的类型返回 null。
     */
    public String resolveMediaType(String filename) {
        String ext = extractExtension(filename);
        return MEDIA_TYPES.get(ext);
    }

    /**
     * 在持久化到对象存储前执行轻量签名、Zip 炸弹与大小校验；不合法或不支持类型抛出对应 DomainException。
     */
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

    /**
     * 解析受支持格式的字节内容为有序 TextBlock 列表，并执行总字符上限校验。
     */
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
                    case ".pdf" -> parsePdf(filename, content);
                    case ".docx" -> parseDocx(content);
                    case ".xlsx" -> parseXlsx(content);
                    case ".pptx" -> parsePptx(content);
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
            int lineNo = i + 1;
            String line = lines[i];
            if (inFence) {
                fenceLines.add(line);
                String stripped = line.trim();
                if (stripped.length() >= fenceLen && isAllSameChar(stripped, fenceChar)) {
                    blocks.add(
                            new TextBlock(
                                    String.join("\n", fenceLines),
                                    ChunkLocator.markdown(fenceStartLine, lineNo, currentHeading),
                                    "code"));
                    inFence = false;
                    fenceLines.clear();
                }
                continue;
            }

            Matcher fenceMatcher = MD_FENCE_OPEN.matcher(line);
            if (fenceMatcher.matches()) {
                String marker =
                        fenceMatcher.group(1) != null ? fenceMatcher.group(1) : fenceMatcher.group(2);
                inFence = true;
                fenceChar = marker.charAt(0);
                fenceLen = marker.length();
                fenceStartLine = lineNo;
                fenceLines.clear();
                fenceLines.add(line);
                continue;
            }

            Matcher headingMatcher = MD_HEADING.matcher(line);
            if (headingMatcher.matches()) {
                int level = headingMatcher.group(1).length();
                String title = headingMatcher.group(2).trim();
                while (!headingLevels.isEmpty()
                        && headingLevels.get(headingLevels.size() - 1)[0] >= level) {
                    headingLevels.remove(headingLevels.size() - 1);
                    headingTitles.remove(headingTitles.size() - 1);
                }
                headingLevels.add(new int[] {level});
                headingTitles.add(title);
                currentHeading = String.join(" > ", headingTitles);
                blocks.add(
                        new TextBlock(
                                line.stripTrailing(),
                                ChunkLocator.markdown(lineNo, lineNo, currentHeading),
                                "text"));
                continue;
            }

            String cleaned = cleanTocDotLeaders(line).stripTrailing();
            if (!cleaned.trim().isEmpty()) {
                blocks.add(
                        new TextBlock(
                                cleaned,
                                ChunkLocator.markdown(lineNo, lineNo, currentHeading),
                                "text"));
            }
        }

        if (inFence && !fenceLines.isEmpty()) {
            blocks.add(
                    new TextBlock(
                            String.join("\n", fenceLines),
                            ChunkLocator.markdown(fenceStartLine, lines.length, currentHeading),
                            "code"));
        }
        return new ParsedDocument(blocks);
    }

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
        try (PDDocument doc = Loader.loadPDF(content)) {
            if (doc.getNumberOfPages() > MAX_PDF_PAGES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_page_limit");
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_invalid");
        }
    }

    private ParsedDocument parsePdf(String filename, byte[] content) {
        try (PDDocument doc = Loader.loadPDF(content)) {
            int pages = doc.getNumberOfPages();
            if (pages > MAX_PDF_PAGES) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_page_limit");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            List<String> rawPages = new ArrayList<>(pages);
            for (int p = 1; p <= pages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                rawPages.add(cleanExtractedText(stripper.getText(doc)));
            }
            // 混合型 PDF 按页检测文本稀疏页，交由已启用的远程 OCR 服务分批补齐
            if (ocrEngine != null && ocrEngine.isEnabled()) {
                List<Integer> sparsePages = new ArrayList<>();
                for (int i = 0; i < rawPages.size(); i++) {
                    if (rawPages.get(i).length() < minTextChars) {
                        sparsePages.add(i + 1);
                    }
                }
                if (!sparsePages.isEmpty()) {
                    Map<Integer, String> ocrPages =
                            ocrEngine.recognizePdfPages(content, filename, sparsePages);
                    if (ocrPages != null) {
                        for (Map.Entry<Integer, String> entry : ocrPages.entrySet()) {
                            int pageNo = entry.getKey() != null ? entry.getKey() : 0;
                            if (pageNo >= 1 && pageNo <= rawPages.size() && entry.getValue() != null) {
                                String cleanedOcr = cleanExtractedText(entry.getValue());
                                if (!cleanedOcr.isEmpty()) {
                                    rawPages.set(pageNo - 1, cleanedOcr);
                                }
                            }
                        }
                    }
                }
            }
            List<String> cleanedPages = stripRepeatedHeadersFooters(rawPages);
            List<TextBlock> blocks = new ArrayList<>();
            for (int i = 0; i < cleanedPages.size(); i++) {
                String text = cleanedPages.get(i);
                if (!text.isEmpty()) {
                    blocks.add(new TextBlock(text, ChunkLocator.pdfPage(i + 1)));
                }
            }
            return new ParsedDocument(blocks);
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_pdf_invalid");
        }
    }

    private void validateOfficeArchive(byte[] content, String ext) {
        String requiredMarker =
                switch (ext) {
                    case ".docx" -> "word/document.xml";
                    case ".xlsx" -> "xl/workbook.xml";
                    case ".pptx" -> "ppt/presentation.xml";
                    default -> throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
                };

        boolean foundRequired = false;
        int entryCount = 0;
        long totalExpanded = 0;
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
                if (lower.equals(requiredMarker)) {
                    foundRequired = true;
                }
                // 逐字节统计解压后真实大小，防止伪造 ZipEntry.getSize() 的 Zip 炸弹
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    totalExpanded += read;
                    if (totalExpanded > MAX_OFFICE_EXPANDED_BYTES) {
                        throw new DomainException(
                                HttpStatus.PAYLOAD_TOO_LARGE,
                                "knowledge_archive_expanded_size_limit");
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

    private ParsedDocument parseDocx(byte[] content) {
        validateOfficeArchive(content, ".docx");
        List<TextBlock> blocks = new ArrayList<>();
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(content))) {
            String currentHeading = null;
            int tableIndex = 0;
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph p) {
                    String text = cleanTocDotLeaders(p.getText() != null ? p.getText() : "").trim();
                    if (text.isEmpty()) {
                        continue;
                    }
                    String style = p.getStyle() != null ? p.getStyle() : "";
                    if (style.toLowerCase(Locale.ROOT).startsWith("heading")) {
                        currentHeading = text;
                    }
                    blocks.add(
                            new TextBlock(
                                    text,
                                    new ChunkLocator(
                                            "docx", null, null, null, currentHeading, null, null, null,
                                            null, null)));
                } else if (element instanceof XWPFTable table) {
                    tableIndex++;
                    String shape = "Table " + tableIndex;
                    for (XWPFTableRow row : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (XWPFTableCell cell : row.getTableCells()) {
                            cells.add(cell.getText() != null ? cell.getText().trim() : "");
                        }
                        String rowText = String.join(" | ", cells).trim();
                        if (!rowText.isEmpty()) {
                            blocks.add(
                                    new TextBlock(
                                            rowText,
                                            new ChunkLocator(
                                                    "docx",
                                                    null,
                                                    null,
                                                    null,
                                                    currentHeading,
                                                    null,
                                                    null,
                                                    null,
                                                    shape,
                                                    null),
                                            "table_row"));
                        }
                    }
                }
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
        return new ParsedDocument(blocks);
    }

    private ParsedDocument parseXlsx(byte[] content) {
        validateOfficeArchive(content, ".xlsx");
        List<TextBlock> blocks = new ArrayList<>();
        DataFormatter formatter = new DataFormatter();
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(content))) {
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                Sheet sheet = wb.getSheetAt(s);
                String sheetName = sheet.getSheetName();
                for (Row row : sheet) {
                    List<String> cells = new ArrayList<>();
                    boolean hasValue = false;
                    int firstCol = row.getFirstCellNum();
                    int lastCol = row.getLastCellNum();
                    if (firstCol < 0 || lastCol < 0) {
                        continue;
                    }
                    for (int c = firstCol; c < lastCol; c++) {
                        Cell cell = row.getCell(c);
                        String val = cell != null ? formatter.formatCellValue(cell).trim() : "";
                        if (!val.isEmpty()) {
                            hasValue = true;
                        }
                        cells.add(val);
                    }
                    if (hasValue) {
                        int rowNum = row.getRowNum() + 1;
                        String cellRange = "R" + rowNum;
                        blocks.add(
                                new TextBlock(
                                        String.join(" | ", cells),
                                        ChunkLocator.officeSheet(sheetName, cellRange),
                                        "table_row"));
                    }
                }
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
        return new ParsedDocument(blocks);
    }

    private ParsedDocument parsePptx(byte[] content) {
        validateOfficeArchive(content, ".pptx");
        List<TextBlock> blocks = new ArrayList<>();
        try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(content))) {
            List<XSLFSlide> slides = ppt.getSlides();
            for (int i = 0; i < slides.size(); i++) {
                int slideNo = i + 1;
                XSLFSlide slide = slides.get(i);
                int shapeNo = 0;
                for (XSLFShape shape : slide.getShapes()) {
                    shapeNo++;
                    String shapeName = "shape_" + shapeNo;
                    if (shape instanceof XSLFTextShape textShape) {
                        String text =
                                cleanExtractedText(
                                        textShape.getText() != null ? textShape.getText() : "");
                        if (!text.isEmpty()) {
                            blocks.add(
                                    new TextBlock(text, ChunkLocator.pptSlide(slideNo, shapeName)));
                        }
                    } else if (shape instanceof XSLFTable table) {
                        for (XSLFTableRow row : table.getRows()) {
                            List<String> cells = new ArrayList<>();
                            for (XSLFTableCell cell : row.getCells()) {
                                cells.add(cell.getText() != null ? cell.getText().trim() : "");
                            }
                            String rowText = String.join(" | ", cells).trim();
                            if (!rowText.isEmpty()) {
                                blocks.add(
                                        new TextBlock(
                                                rowText,
                                                ChunkLocator.pptSlide(slideNo, shapeName),
                                                "table_row"));
                            }
                        }
                    }
                }
            }
        } catch (DomainException e) {
            throw e;
        } catch (Exception e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_office_archive_invalid");
        }
        return new ParsedDocument(blocks);
    }

    private void validateImage(byte[] content, String ext) {
        try (InputStream is = new ByteArrayInputStream(content)) {
            BufferedImage image = ImageIO.read(is);
            if (image == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
            }
            long pixels = (long) image.getWidth() * image.getHeight();
            if (pixels > MAX_IMAGE_PIXELS) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_too_large");
            }
            // 校验魔数签名与扩展名匹配
            if (".png".equals(ext)
                    && !(content.length >= 4
                            && (content[0] & 0xFF) == 0x89
                            && content[1] == 'P'
                            && content[2] == 'N'
                            && content[3] == 'G')) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
            }
            if ((".jpg".equals(ext) || ".jpeg".equals(ext))
                    && !(content.length >= 2
                            && (content[0] & 0xFF) == 0xFF
                            && (content[1] & 0xFF) == 0xD8)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_file_signature_invalid");
            }
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
        }
    }

    private ParsedDocument parseImage(byte[] content, String mediaType) {
        String ext = extensionFromMediaType(mediaType);
        validateImage(content, ext);
        if (ocrEngine != null && ocrEngine.isEnabled()) {
            List<TextBlock> ocrBlocks = ocrEngine.recognize(content, mediaType);
            if (ocrBlocks != null && !ocrBlocks.isEmpty()) {
                return new ParsedDocument(ocrBlocks);
            }
        }
        // 无 OCR 引擎时提取基础图片尺寸元数据块
        try (InputStream is = new ByteArrayInputStream(content)) {
            BufferedImage img = ImageIO.read(is);
            if (img == null) {
                return new ParsedDocument(
                        List.of(new TextBlock("Image (" + mediaType + ")", ChunkLocator.ocr(null, "image"))));
            }
            String meta =
                    String.format(
                            "Image (%s, %dx%d)",
                            mediaType, img.getWidth(), img.getHeight());
            return new ParsedDocument(
                    List.of(new TextBlock(meta, ChunkLocator.ocr(null, "image"))));
        } catch (IOException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_image_invalid");
        }
    }

    private static String extensionFromMediaType(String mediaType) {
        if (mediaType == null) {
            return ".png";
        }
        return switch (mediaType) {
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "image/bmp" -> ".bmp";
            case "image/tiff" -> ".tiff";
            default -> ".png";
        };
    }

    private static String decodeUtf8(byte[] content) {
        int offset = 0;
        if (content.length >= 3
                && (content[0] & 0xFF) == 0xEF
                && (content[1] & 0xFF) == 0xBB
                && (content[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        CharsetDecoder decoder =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer cb = decoder.decode(ByteBuffer.wrap(content, offset, content.length - offset));
            return cb.toString();
        } catch (CharacterCodingException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_text_encoding_unsupported");
        }
    }

    private static String cleanTocDotLeaders(String text) {
        return TOC_DOT_LEADER.matcher(text).replaceAll(" ");
    }

    private static String cleanExtractedText(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        normalized = cleanTocDotLeaders(normalized);
        normalized = EXCESS_NEWLINES.matcher(normalized).replaceAll("\n\n");
        return normalized.trim();
    }

    private static List<String> stripRepeatedHeadersFooters(List<String> pageTexts) {
        if (pageTexts.size() < 3) {
            return pageTexts;
        }
        Map<String, Integer> headerCounts = new HashMap<>();
        Map<String, Integer> footerCounts = new HashMap<>();
        List<String[]> pageLines = new ArrayList<>(pageTexts.size());
        List<int[]> firstLastIdx = new ArrayList<>(pageTexts.size());
        List<String[]> firstLastNorm = new ArrayList<>(pageTexts.size());
        int nonEmptyPages = 0;

        for (String page : pageTexts) {
            String[] lines = page.split("\n", -1);
            pageLines.add(lines);
            int first = -1;
            int last = -1;
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].trim().isEmpty()) {
                    if (first == -1) {
                        first = i;
                    }
                    last = i;
                }
            }
            if (first == -1) {
                firstLastIdx.add(new int[] {-1, -1});
                firstLastNorm.add(new String[] {null, null});
                continue;
            }
            nonEmptyPages++;
            String fNorm = normalizeHeaderFooterLine(lines[first]);
            if (fNorm != null) {
                headerCounts.merge(fNorm, 1, Integer::sum);
            }
            String lNorm = last > first ? normalizeHeaderFooterLine(lines[last]) : null;
            if (lNorm != null) {
                footerCounts.merge(lNorm, 1, Integer::sum);
            }
            firstLastIdx.add(new int[] {first, last});
            firstLastNorm.add(new String[] {fNorm, lNorm});
        }

        if (nonEmptyPages < 3) {
            return pageTexts;
        }
        Set<String> repeatedHeaders = new HashSet<>();
        for (Map.Entry<String, Integer> e : headerCounts.entrySet()) {
            if ((double) e.getValue() / nonEmptyPages >= 0.6) {
                repeatedHeaders.add(e.getKey());
            }
        }
        Set<String> repeatedFooters = new HashSet<>();
        for (Map.Entry<String, Integer> e : footerCounts.entrySet()) {
            if ((double) e.getValue() / nonEmptyPages >= 0.6) {
                repeatedFooters.add(e.getKey());
            }
        }
        if (repeatedHeaders.isEmpty() && repeatedFooters.isEmpty()) {
            return pageTexts;
        }

        List<String> result = new ArrayList<>(pageTexts.size());
        for (int i = 0; i < pageTexts.size(); i++) {
            int[] idx = firstLastIdx.get(i);
            if (idx[0] == -1) {
                result.add("");
                continue;
            }
            String[] norms = firstLastNorm.get(i);
            String[] lines = pageLines.get(i);
            List<String> kept = new ArrayList<>(lines.length);
            for (int li = 0; li < lines.length; li++) {
                if (li == idx[0] && norms[0] != null && repeatedHeaders.contains(norms[0])) {
                    continue;
                }
                if (li == idx[1]
                        && idx[1] > idx[0]
                        && norms[1] != null
                        && repeatedFooters.contains(norms[1])) {
                    continue;
                }
                kept.add(lines[li]);
            }
            result.add(String.join("\n", kept).trim());
        }
        return result;
    }

    private static String normalizeHeaderFooterLine(String line) {
        String stripped = line.trim();
        if (stripped.isEmpty() || stripped.length() > 80) {
            return null;
        }
        return DIGITS.matcher(stripped).replaceAll("#");
    }

    private static boolean isAllSameChar(String s, char expected) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != expected) {
                return false;
            }
        }
        return true;
    }

    private static String extractExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }
        String normalized = filename.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return "";
        }
        return base.substring(dot).toLowerCase(Locale.ROOT);
    }
}
