package com.athena.knowledge.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.properties.OcrProperties;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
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
import org.junit.jupiter.api.Test;

class DocumentParserServiceMoreTest {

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

    @Test
    void validateAndParse_pdfDocxXlsxPptxAndErrorCases() throws Exception {
        // 1. Real multi-page PDF with repeated header/footer
        ByteArrayOutputStream pdfOut = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 1; p <= 3; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.newLineAtOffset(50, 750);
                    cs.showText("CONFIDENTIAL HEADER");
                    cs.newLineAtOffset(0, -30);
                    cs.showText("Body content page " + p);
                    cs.newLineAtOffset(0, -30);
                    cs.showText("Footer Line");
                    cs.endText();
                }
            }
            doc.save(pdfOut);
        }
        byte[] pdfBytes = pdfOut.toByteArray();
        parser.validateUpload("report.pdf", pdfBytes);
        var pdfParsed = parser.parse("report.pdf", pdfBytes);
        assertThat(pdfParsed.blocks()).isNotEmpty();

        // 2. Real DOCX
        ByteArrayOutputStream docxOut = new ByteArrayOutputStream();
        try (XWPFDocument docx = new XWPFDocument()) {
            docx.createParagraph().createRun().setText("Hello DOCX paragraph");
            var tbl = docx.createTable(1, 2);
            tbl.getRow(0).getCell(0).setText("Col1");
            tbl.getRow(0).getCell(1).setText("Col2");
            docx.write(docxOut);
        }
        byte[] docxBytes = docxOut.toByteArray();
        parser.validateUpload("a.docx", docxBytes);
        assertThat(parser.parse("a.docx", docxBytes).blocks()).isNotEmpty();

        // 3. Real XLSX
        ByteArrayOutputStream xlsxOut = new ByteArrayOutputStream();
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            var sheet = wb.createSheet("Data");
            var row = sheet.createRow(0);
            row.createCell(0).setCellValue("Name");
            row.createCell(1).setCellValue(123);
            wb.write(xlsxOut);
        }
        byte[] xlsxBytes = xlsxOut.toByteArray();
        parser.validateUpload("a.xlsx", xlsxBytes);
        assertThat(parser.parse("a.xlsx", xlsxBytes).blocks()).isNotEmpty();

        // 4. Real PPTX
        ByteArrayOutputStream pptxOut = new ByteArrayOutputStream();
        try (XMLSlideShow ppt = new XMLSlideShow()) {
            XSLFSlide slide = ppt.createSlide();
            XSLFTextBox tb = slide.createTextBox();
            tb.setText("Slide 1 title");
            ppt.write(pptxOut);
        }
        byte[] pptxBytes = pptxOut.toByteArray();
        parser.validateUpload("a.pptx", pptxBytes);
        assertThat(parser.parse("a.pptx", pptxBytes).blocks()).isNotEmpty();

        // 5. Validation error branches
        assertThatThrownBy(() -> parser.validateUpload("bad.exe", "x".getBytes()))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateUpload("bad.pdf", "not-a-pdf".getBytes()))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> parser.validateUpload("bad.png", "not-a-png".getBytes()))
                .isInstanceOf(DomainException.class);
        // Zip path traversal
        ByteArrayOutputStream badZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(badZip, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("../evil.xml"));
            zos.write("x".getBytes());
            zos.closeEntry();
        }
        assertThatThrownBy(() -> parser.validateUpload("evil.docx", badZip.toByteArray()))
                .isInstanceOf(DomainException.class);
    }
}
