package com.athena.file.controller;

import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import com.athena.file.service.SessionFileService;

/**
 * 会话文件上传、列表、元数据、安全预览、流式下载与文本读取 REST 接口。
 */
@RestController
@RequestMapping("/api/v1/sessions/{session_id}/files")
@Validated
public class SessionFileController {

    private final SessionFileService sessionFileService;

    public SessionFileController(SessionFileService sessionFileService) {
        this.sessionFileService = sessionFileService;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SessionFileResponse> uploadFile(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @RequestPart("file") MultipartFile file,
            @RequestHeader("Idempotency-Key") @Size(min = 1, max = 128) String idempotencyKey,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SessionFileResponse uploaded =
                sessionFileService.upload(sessionId, auth.user().id(), idempotencyKey, file);
        return ResponseEntity.status(HttpStatus.CREATED).body(uploaded);
    }

    @GetMapping
    public SessionFileListResponse listFiles(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @RequestParam(name = "after_file_id", required = false) @Size(max = 128) String afterFileId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return sessionFileService.list(sessionId, auth.user().id(), afterFileId, limit);
    }

    @GetMapping("/{file_id}")
    public SessionFileResponse getFile(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @PathVariable("file_id") @Size(min = 1, max = 128) String fileId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return sessionFileService.get(sessionId, auth.user().id(), fileId);
    }

    @GetMapping("/{file_id}/download")
    public ResponseEntity<StreamingResponseBody> downloadFile(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @PathVariable("file_id") @Size(min = 1, max = 128) String fileId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        DownloadedFileStream downloaded =
                sessionFileService.openDownload(sessionId, auth.user().id(), fileId);
        return buildStreamingResponse(downloaded, "attachment", null);
    }

    @GetMapping("/{file_id}/preview")
    public ResponseEntity<StreamingResponseBody> previewFile(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @PathVariable("file_id") @Size(min = 1, max = 128) String fileId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        DownloadedFileStream downloaded =
                sessionFileService.openPreview(sessionId, auth.user().id(), fileId);
        return buildStreamingResponse(downloaded, "inline", "default-src 'none'; sandbox");
    }

    @GetMapping("/{file_id}/content")
    public ResponseEntity<SessionFileContentResponse> getFileContent(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @PathVariable("file_id") @Size(min = 1, max = 128) String fileId,
            @RequestParam(defaultValue = "0") @Min(0) long offset,
            @RequestParam(name = "limit_bytes", defaultValue = "65536") @Min(1) @Max(65536) int limitBytes,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SessionFileContentResponse content = sessionFileService.readText(
                sessionId, auth.user().id(), fileId, offset, limitBytes);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(content);
    }

    private static ResponseEntity<StreamingResponseBody> buildStreamingResponse(
            DownloadedFileStream downloaded, String disposition, String cspHeader) {
        SessionFileResponse file = downloaded.file();
        String fallback = buildAsciiFallback(
                file.filename(), "inline".equals(disposition) ? "preview" : "download");
        String encoded = URLEncoder.encode(file.filename(), StandardCharsets.UTF_8)
                .replace("+", "%20");
        String contentDisposition =
                disposition + "; filename=\"" + fallback + "\"; filename*=UTF-8''" + encoded;

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_DISPOSITION, contentDisposition);
        headers.setContentLength(file.sizeBytes());
        headers.set("X-Content-Type-Options", "nosniff");
        headers.setCacheControl(CacheControl.noStore().cachePrivate());
        if (cspHeader != null) {
            headers.set("Content-Security-Policy", cspHeader);
        }

        StreamingResponseBody body = outputStream -> {
            try (InputStream in = downloaded.stream()) {
                in.transferTo(outputStream);
            }
        };

        return ResponseEntity.ok()
                .headers(headers)
                .contentType(MediaType.parseMediaType(file.mimeType()))
                .body(body);
    }

    private static String buildAsciiFallback(String filename, String defaultName) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < filename.length(); i++) {
            char ch = filename.charAt(i);
            if (ch < 128
                    && (Character.isLetterOrDigit(ch) || ch == '.' || ch == '_' || ch == '-' || ch == ' ')) {
                sb.append(ch);
            } else {
                sb.append('_');
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? defaultName : result;
    }
}
