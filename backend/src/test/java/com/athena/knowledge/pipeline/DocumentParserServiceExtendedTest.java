package com.athena.knowledge.pipeline;

import com.athena.knowledge.enums.TextBlockKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.properties.OcrProperties;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.web.DomainException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

class DocumentParserServiceExtendedTest {

    private static final DocumentParserService.OcrEngine DISABLED_OCR =
            new DocumentParserService.OcrEngine() {
                @Override
                public List<TextBlock> recognize(byte[] imageBytes, String mediaType) {
                    return List.of();
                }

                @Override
                public boolean isEnabled() {
                    return false;
                }
            };

    private final DocumentParserService parser =
            new DocumentParserService(DISABLED_OCR, OcrProperties.defaults());

    private static byte[] createPdfWithPages(List<String> pageLines) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String content : pageLines) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.setLeading(14.5f);
                    cs.newLineAtOffset(50, 700);
                    for (String line : content.split("\n")) {
                        cs.showText(line);
                        cs.newLine();
                    }
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] createDocx() throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph h = doc.createParagraph();
            h.setStyle("Heading1");
            h.createRun().setText("Overview");
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText("Body paragraph ..... 12");
            XWPFTable t = doc.createTable(2, 2);
            t.getRow(0).getCell(0).setText("Col1");
            t.getRow(0).getCell(1).setText("Col2");
            t.getRow(1).getCell(0).setText("V1");
            t.getRow(1).getCell(1).setText("V2");
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createXlsx() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet("Budget");
            var r0 = sheet.createRow(0);
            r0.createCell(0).setCellValue("Dept");
            r0.createCell(1).setCellValue("Amount");
            var r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("RD");
            r1.createCell(1).setCellValue(1000);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createPptx() throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox tb = slide.createTextBox();
            tb.setText("Quarterly Review");
            XSLFTable table = slide.createTable(1, 2);
            table.getRows().get(0).getCells().get(0).setText("KPI");
            table.getRows().get(0).getCells().get(1).setText("99%");
            ppt.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createImage(String format) throws Exception {
        BufferedImage img = new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, format, out);
        return out.toByteArray();
    }

    private static byte[] rawZip(String entryName, String content) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    @Test
    void parseAndValidate_pdfDocxXlsxPptxAndImages() throws Exception {
        // PDF with 3 pages and repeated header/footer stripped
        byte[] pdf = createPdfWithPages(List.of(
                "CONFIDENTIAL HEADER\nPage 1 body\nPage 1 of 3",
                "CONFIDENTIAL HEADER\nPage 2 body\nPage 2 of 3",
                "CONFIDENTIAL HEADER\nPage 3 body\nPage 3 of 3"));
        parser.validateUpload("report.pdf", pdf);
        ParsedDocument pdfDoc = parser.parse("report.pdf", pdf);
        assertThat(pdfDoc.blocks()).hasSize(3);
        assertThat(pdfDoc.blocks().get(0).text()).contains("Page 1 body").doesNotContain("CONFIDENTIAL HEADER");

        // DOCX
        byte[] docx = createDocx();
        parser.validateUpload("spec.docx", docx);
        ParsedDocument docxDoc = parser.parse("spec.docx", docx);
        assertThat(docxDoc.blocks()).anySatisfy(b -> assertThat(b.text()).contains("Overview"));
        assertThat(docxDoc.blocks()).anySatisfy(b -> assertThat(b.kind()).isEqualTo(TextBlockKind.TABLE_ROW));

        // XLSX
        byte[] xlsx = createXlsx();
        parser.validateUpload("budget.xlsx", xlsx);
        ParsedDocument xlsxDoc = parser.parse("budget.xlsx", xlsx);
        assertThat(xlsxDoc.blocks()).hasSize(2);
        assertThat(xlsxDoc.blocks().get(0).locator().sheet()).isEqualTo("Budget");

        // PPTX
        byte[] pptx = createPptx();
        parser.validateUpload("deck.pptx", pptx);
        ParsedDocument pptxDoc = parser.parse("deck.pptx", pptx);
        assertThat(pptxDoc.blocks()).anySatisfy(b -> assertThat(b.text()).contains("Quarterly Review"));
        assertThat(pptxDoc.blocks()).anySatisfy(b -> assertThat(b.kind()).isEqualTo(TextBlockKind.TABLE_ROW));

        // PNG without OCR -> metadata block; JPG with OCR -> OCR blocks
        byte[] png = createImage("png");
        parser.validateUpload("pic.png", png);
        ParsedDocument pngDoc = parser.parse("pic.png", png);
        assertThat(pngDoc.blocks().get(0).text()).contains("image/png").contains("8x6");

        byte[] jpg = createImage("jpg");
        DocumentParserService withOcr =
                new DocumentParserService(
                        (bytes, mime) -> List.of(new TextBlock("OCR text", ChunkLocator.ocr(null, "ocr_1"))),
                        OcrProperties.defaults());
        ParsedDocument jpgDoc = withOcr.parse("pic.jpg", jpg);
        assertThat(jpgDoc.blocks().get(0).text()).isEqualTo("OCR text");
    }

    @Test
    void parseMarkdown_handlesBomHeadingsAndUnclosedCodeFences() {
        byte[] md = "\uFEFF# Top\n## Sub\nText\n### Deep\n## Sibling\n```java\nint a = 1;\n".getBytes(StandardCharsets.UTF_8);
        ParsedDocument doc = parser.parse("doc.md", md);
        assertThat(doc.blocks()).anySatisfy(b -> assertThat(b.kind()).isEqualTo(TextBlockKind.CODE));
        assertThat(doc.blocks()).anySatisfy(b -> assertThat(b.locator().heading()).isEqualTo("Top > Sibling"));
    }

    @Test
    void validation_rejectsLegacyOfficeEncryptedMacrosBadSignaturesAndInvalidEncoding() throws Exception {
        assertThat(parser.resolveMediaType("noext")).isNull();
        assertThatThrownBy(() -> parser.validateUpload("old.doc", new byte[] {1}))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_legacy_office_unsupported");
        assertThatThrownBy(() -> parser.validateUpload("bad.exe", new byte[] {1}))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_file_type_unsupported");
        assertThatThrownBy(() -> parser.validateUpload("a.txt", new byte[] {(byte) 0xFF, (byte) 0xFE}))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_text_encoding_unsupported");
        assertThatThrownBy(() -> parser.validateUpload("bad.pdf", "NOTPDF".getBytes()))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_file_signature_invalid");
        assertThatThrownBy(() -> parser.validateUpload("enc.docx", rawZip("EncryptedPackage", "x")))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_archive_encrypted");
        assertThatThrownBy(() -> parser.validateUpload("macro.docx", rawZip("word/vbaProject.bin", "x")))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_office_macro_unsupported");
        assertThatThrownBy(() -> parser.validateUpload("slip.docx", rawZip("../evil.xml", "x")))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_office_archive_invalid");
        assertThatThrownBy(() -> parser.validateUpload("wrong.docx", rawZip("other.xml", "x")))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_file_signature_invalid");
        assertThatThrownBy(() -> parser.validateUpload("bad.png", "notimage".getBytes()))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_image_invalid");
        // PNG bytes named .jpg -> signature mismatch
        assertThatThrownBy(() -> parser.validateUpload("fake.jpg", createImage("png")))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_file_signature_invalid");
    }
}
