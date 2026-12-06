package com.athena.knowledge.client;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.OcrProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.DocumentParserService.OcrEngine;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp 的远程独立 OCR 客户端（对接 Athena_OCR /v1/ocr/recognize）。
 */
@Component
public class RemoteOcrClient implements OcrEngine {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final OcrProperties config;
    private final OkHttpClient httpClient;

    @Autowired
    public RemoteOcrClient(AthenaProperties properties, OkHttpClient okHttpClient) {
        this(
                properties != null && properties.getOcr() != null
                        ? properties.getOcr()
                        : new OcrProperties(),
                okHttpClient);
    }

    RemoteOcrClient(OcrProperties config, OkHttpClient okHttpClient) {
        this.config = config != null ? config : new OcrProperties();
        // 禁止自动跟随重定向，防止凭据转发与 SSRF 风险
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
    }

    @Override
    public boolean isEnabled() {
        return config.getBaseUrl() != null && !config.getBaseUrl().isBlank();
    }

    @Override
    public List<TextBlock> recognize(byte[] imageBytes, String mediaType) {
        if (!isEnabled()) {
            return List.of();
        }
        String ext = extensionForMediaType(mediaType);
        JsonNode payload =
                postRecognize(
                        "image" + ext,
                        imageBytes,
                        mediaType != null ? mediaType : "application/octet-stream",
                        null);
        String text = payload.path("text").asText("").trim();
        if (text.isEmpty()) {
            return List.of();
        }
        return List.of(new TextBlock(text, ChunkLocator.ocr(null, "image")));
    }

    @Override
    public Map<Integer, String> recognizePdfPages(
            byte[] pdfBytes, String filename, List<Integer> pages) {
        if (!isEnabled() || pages == null || pages.isEmpty()) {
            return Map.of();
        }
        int batchSize = Math.max(1, config.getMaxPagesPerBatch());
        String resolvedName =
                filename != null && !filename.isBlank() ? filename : "document.pdf";
        Map<Integer, String> results = new LinkedHashMap<>();

        for (int start = 0; start < pages.size(); start += batchSize) {
            int end = Math.min(pages.size(), start + batchSize);
            List<Integer> batch = pages.subList(start, end);
            String pagesSpec =
                    batch.stream().map(String::valueOf).collect(Collectors.joining(","));
            JsonNode payload =
                    postRecognize(resolvedName, pdfBytes, "application/pdf", pagesSpec);
            JsonNode pagesNode = payload.path("pages");
            if (pagesNode.isArray()) {
                for (JsonNode item : pagesNode) {
                    int pageNo = item.path("page").asInt(0);
                    String text = item.path("text").asText("").trim();
                    if (pageNo > 0) {
                        results.put(pageNo, text);
                    }
                }
            }
        }
        return results;
    }

    private JsonNode postRecognize(
            String filename, byte[] content, String mediaType, String pagesSpec) {
        String baseUrl = config.getBaseUrl().trim().replaceAll("/+$", "");
        String url = baseUrl + "/v1/ocr/recognize";

        MultipartBody.Builder formBuilder =
                new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart(
                                "file",
                                filename,
                                RequestBody.create(content, MediaType.parse(mediaType)))
                        .addFormDataPart("skip_text_pages", "false");
        if (pagesSpec != null && !pagesSpec.isBlank()) {
            formBuilder.addFormDataPart("pages", pagesSpec);
        }

        Request.Builder reqBuilder =
                new Request.Builder().url(url).post(formBuilder.build());
        if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.getApiKey().trim());
        }

        long timeoutMs =
                Math.max(1000L, Math.round(config.getTimeoutSeconds() * 1000.0));
        OkHttpClient callClient =
                httpClient
                        .newBuilder()
                        .callTimeout(Duration.ofMillis(timeoutMs))
                        .readTimeout(Duration.ofMillis(timeoutMs))
                        .build();

        try (Response response = callClient.newCall(reqBuilder.build()).execute()) {
            ResponseBody body = response.body();
            String bodyText = body != null ? body.string() : "";
            if (!response.isSuccessful()) {
                throw new DomainException(
                        HttpStatus.BAD_GATEWAY, "knowledge_ocr_upstream_error");
            }
            return JSON_MAPPER.readTree(bodyText);
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw new DomainException(
                    HttpStatus.BAD_GATEWAY, "knowledge_ocr_upstream_error");
        }
    }

    private static String extensionForMediaType(String mediaType) {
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
}
