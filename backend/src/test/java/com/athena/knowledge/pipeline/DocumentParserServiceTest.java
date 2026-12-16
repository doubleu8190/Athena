package com.athena.knowledge.pipeline;

import com.athena.knowledge.enums.TextBlockKind;
import com.athena.knowledge.enums.ChunkLocatorKind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.OcrProperties;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * DocumentParserService 单元测试：覆盖 TXT/Markdown/DOCX/XLSX/PPTX/PDF 解析与 415/Zip 炸弹校验。
 */
class DocumentParserServiceTest {

    private static final DocumentParserService.OcrEngine DISABLED_OCR =
            new DocumentParserService.OcrEngine() {
                @Override
                public List<com.athena.knowledge.model.KnowledgeModels.TextBlock> recognize(
                        byte[] imageBytes, String mediaType) {
                    return List.of();
                }

                @Override
                public boolean isEnabled() {
                    return false;
                }
            };

    private final DocumentParserService parser =
            new DocumentParserService(DISABLED_OCR, OcrProperties.defaults());

    @Test
    void parseTxtAndMarkdownWithHeadingStackAndFenceIsolation() {
        byte[] txtBytes = "第一行内容\n第二行内容\n".getBytes(StandardCharsets.UTF_8);
        ParsedDocument txtDoc = parser.parse("notes.txt", txtBytes);
        assertEquals(2, txtDoc.blocks().size());
        assertEquals(ChunkLocatorKind.TEXT, txtDoc.blocks().get(0).locator().kind());
        assertEquals(1, txtDoc.blocks().get(0).locator().startLine());

        String md = "# 总览\n## 子章节\n正文段落\n```java\nint x = 1;\n```\n";
        ParsedDocument mdDoc = parser.parse("guide.md", md.getBytes(StandardCharsets.UTF_8));
        assertEquals(4, mdDoc.blocks().size());
        assertEquals("总览 > 子章节", mdDoc.blocks().get(2).locator().heading());
        assertEquals(TextBlockKind.CODE, mdDoc.blocks().get(3).kind());
        assertTrue(mdDoc.blocks().get(3).text().contains("int x = 1;"));
    }

    @Test
    void parseDocxXlsxPptxAndPdf() throws Exception {
        // 1. DOCX
        byte[] docxBytes;
        try (XWPFDocument doc = new XWPFDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText("DOCX 规范正文");
            doc.write(out);
            docxBytes = out.toByteArray();
        }
        ParsedDocument docxParsed = parser.parse("spec.docx", docxBytes);
        assertFalse(docxParsed.blocks().isEmpty());
        assertTrue(docxParsed.blocks().get(0).text().contains("DOCX 规范正文"));

        // 2. XLSX
        byte[] xlsxBytes;
        try (XSSFWorkbook wb = new XSSFWorkbook();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("Budget");
            var row0 = sheet.createRow(0);
            row0.createCell(0).setCellValue("部门");
            row0.createCell(1).setCellValue("预算");
            var row1 = sheet.createRow(1);
            row1.createCell(0).setCellValue("研发部");
            row1.createCell(1).setCellValue("100000");
            wb.write(out);
            xlsxBytes = out.toByteArray();
        }
        ParsedDocument xlsxParsed = parser.parse("budget.xlsx", xlsxBytes);
        assertEquals(2, xlsxParsed.blocks().size());
        assertEquals("Budget", xlsxParsed.blocks().get(0).locator().sheet());
        assertTrue(xlsxParsed.blocks().get(1).text().contains("研发部"));

        // 3. PPTX
        byte[] pptxBytes;
        try (XMLSlideShow ppt = new XMLSlideShow();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.setText("PPTX Slide Title");
            ppt.write(out);
            pptxBytes = out.toByteArray();
        }
        ParsedDocument pptxParsed = parser.parse("deck.pptx", pptxBytes);
        assertFalse(pptxParsed.blocks().isEmpty());
        assertEquals(1, pptxParsed.blocks().get(0).locator().slide());
        assertTrue(pptxParsed.blocks().get(0).text().contains("PPTX Slide Title"));

        // 4. PDF
        byte[] pdfBytes;
        try (PDDocument pdf = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("Hello Athena PDF");
                cs.endText();
            }
            pdf.save(out);
            pdfBytes = out.toByteArray();
        }
        ParsedDocument pdfParsed = parser.parse("manual.pdf", pdfBytes);
        assertEquals(1, pdfParsed.blocks().size());
        assertEquals(1, pdfParsed.blocks().get(0).locator().page());
        assertTrue(pdfParsed.blocks().get(0).text().contains("Hello Athena PDF"));
    }

    @Test
    void unsupportedMediaTypeReturns415AndMacroOfficeRejected() throws Exception {
        DomainException legacyEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.validateUpload("old.doc", "dummy".getBytes(StandardCharsets.UTF_8)));
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, legacyEx.getStatus());
        assertEquals("knowledge_legacy_office_unsupported", legacyEx.getCode());

        DomainException unknownEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.validateUpload("archive.exe", new byte[] {1, 2, 3}));
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, unknownEx.getStatus());
        assertEquals("knowledge_file_type_unsupported", unknownEx.getCode());

        // 含宏文件的 Office 压缩包应被拦截
        byte[] macroZip;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write("<w:document/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("word/vbaProject.bin"));
            zos.write(new byte[] {1, 2, 3});
            zos.closeEntry();
            zos.finish();
            macroZip = out.toByteArray();
        }
        DomainException macroEx =
                assertThrows(
                        DomainException.class,
                        () -> parser.validateUpload("macro.docx", macroZip));
        assertEquals("knowledge_office_macro_unsupported", macroEx.getCode());
    }

    @Test
    void sparsePdfPageUsesNonEmptyOcrResult() throws Exception {
        byte[] pdfBytes;
        try (PDDocument pdf = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("stub");
                cs.endText();
            }
            pdf.save(out);
            pdfBytes = out.toByteArray();
        }

        DocumentParserService.OcrEngine ocrEngine =
                new DocumentParserService.OcrEngine() {
                    @Override
                    public java.util.List<com.athena.knowledge.model.KnowledgeModels.TextBlock> recognize(
                            byte[] imageBytes, String mediaType) {
                        return java.util.List.of();
                    }

                    @Override
                    public java.util.Map<Integer, String> recognizePdfPages(
                            byte[] bytes, String filename, java.util.List<Integer> pages) {
                        assertEquals(java.util.List.of(1), pages);
                        return java.util.Map.of(1, "Full OCR content from scanned page");
                    }
                };
        DocumentParserService ocrParser = new DocumentParserService(ocrEngine, OcrProperties.defaults());

        ParsedDocument parsed = ocrParser.parse("scanned.pdf", pdfBytes);
        assertEquals(1, parsed.blocks().size());
        assertEquals("Full OCR content from scanned page", parsed.blocks().get(0).text());
    }

    @Test
    void pptxPreservesParagraphSeparators() throws Exception {
        byte[] pptxBytes;
        try (XMLSlideShow ppt = new XMLSlideShow();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.clearText();
            box.addNewTextParagraph().addNewTextRun().setText("first paragraph");
            box.addNewTextParagraph().addNewTextRun().setText("second paragraph");
            ppt.write(out);
            pptxBytes = out.toByteArray();
        }

        ParsedDocument parsed = parser.parse("paragraphs.pptx", pptxBytes);
        assertFalse(parsed.blocks().isEmpty());
        String combined =
                parsed.blocks().stream()
                        .map(com.athena.knowledge.model.KnowledgeModels.TextBlock::text)
                        .collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(combined.contains("first paragraph\nsecond paragraph"), "实际提取文本: " + combined);
        assertFalse(combined.contains("first paragraphsecond paragraph"));
    }
}
