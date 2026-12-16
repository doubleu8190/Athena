package com.athena.knowledge.client;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.OcrProperties;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;

class RemoteOcrClientTest {

    @Test
    void shouldBatchPdfPagesAndSendBearerAuth() throws Exception {
        List<String> seenAuth = new ArrayList<>();
        List<String> seenBodies = new ArrayList<>();

        OkHttpClient mockHttp =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain -> {
                                    seenAuth.add(chain.request().header("Authorization"));
                                    Buffer buf = new Buffer();
                                    if (chain.request().body() != null) {
                                        chain.request().body().writeTo(buf);
                                    }
                                    String reqBody = buf.readUtf8();
                                    seenBodies.add(reqBody);
                                    String json =
                                            reqBody.contains("1,2")
                                                    ? "{\"text\":\"p1\\n\\np2\",\"pages\":[{\"page\":1,\"text\":\"OCR第一页\"},{\"page\":2,\"text\":\"OCR第二页\"}]}"
                                                    : "{\"text\":\"p3\",\"pages\":[{\"page\":3,\"text\":\"OCR第三页\"}]}";
                                    return new Response.Builder()
                                            .request(chain.request())
                                            .protocol(Protocol.HTTP_1_1)
                                            .code(200)
                                            .message("OK")
                                            .body(
                                                    ResponseBody.create(
                                                            json,
                                                            MediaType.parse("application/json")))
                                            .build();
                                })
                        .build();

        OcrProperties props =
                TestProperties.ocr()
                        .baseUrl("http://athena-ocr:8095")
                        .apiKey("java-ocr-key")
                        .maxPagesPerBatch(2)
                        .timeoutSeconds(10.0)
                        .build();

        RemoteOcrClient client = new RemoteOcrClient(props, mockHttp);
        assertTrue(client.isEnabled());

        Map<Integer, String> result =
                client.recognizePdfPages(
                        "%PDF-1.4...".getBytes(), "scan.pdf", List.of(1, 2, 3));
        assertEquals(2, seenBodies.size());
        assertEquals(List.of("Bearer java-ocr-key", "Bearer java-ocr-key"), seenAuth);
        assertEquals(
                Map.of(1, "OCR第一页", 2, "OCR第二页", 3, "OCR第三页"),
                result);
    }

    @Test
    void shouldThrowDomainExceptionOnUpstreamFailureAndHandleUnconfigured() {
        RemoteOcrClient disabled = new RemoteOcrClient(OcrProperties.defaults(), new OkHttpClient());
        assertFalse(disabled.isEnabled());
        assertTrue(disabled.recognize(new byte[] {1, 2, 3}, "image/png").isEmpty());

        OkHttpClient failHttp =
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain ->
                                        new Response.Builder()
                                                .request(chain.request())
                                                .protocol(Protocol.HTTP_1_1)
                                                .code(503)
                                                .message("Service Unavailable")
                                                .body(
                                                        ResponseBody.create(
                                                                "{}",
                                                                MediaType.parse(
                                                                        "application/json")))
                                                .build())
                        .build();
        OcrProperties props =
                TestProperties.ocr()
                        .baseUrl("http://athena-ocr:8095")
                        .build();
        RemoteOcrClient client = new RemoteOcrClient(props, failHttp);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> client.recognize(new byte[] {1, 2, 3}, "image/png"));
        assertEquals("knowledge_ocr_upstream_error", ex.getCode());
    }

    @Test
    void shouldFillSparsePdfPagesViaOcrEngine() throws Exception {
        byte[] blankPdf;
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.addPage(new PDPage());
            doc.save(baos);
            blankPdf = baos.toByteArray();
        }

        DocumentParserService.OcrEngine stubEngine =
                new DocumentParserService.OcrEngine() {
                    @Override
                    public List<TextBlock> recognize(byte[] imageBytes, String mediaType) {
                        return List.of();
                    }

                    @Override
                    public Map<Integer, String> recognizePdfPages(
                            byte[] pdfBytes, String filename, List<Integer> pages) {
                        assertEquals(List.of(1, 2), pages);
                        return Map.of(1, "扫描第一页合同", 2, "扫描第二页条款");
                    }
                };

        DocumentParserService parser = new DocumentParserService(stubEngine, OcrProperties.defaults());
        ParsedDocument parsed = parser.parse("scan.pdf", blankPdf);
        assertEquals(2, parsed.blocks().size());
        assertEquals(1, parsed.blocks().get(0).locator().page());
        assertEquals("扫描第一页合同", parsed.blocks().get(0).text());
        assertEquals(2, parsed.blocks().get(1).locator().page());
        assertEquals("扫描第二页条款", parsed.blocks().get(1).text());
    }
}
