package com.athena.security.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 上传准入与 Content-Length 体积限流过滤器（对齐 Athena_v2 UploadAdmissionMiddleware）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class UploadAdmissionFilter extends OncePerRequestFilter {

    private static final long MAX_PERSONAL_MARKDOWN_BYTES = 1024L * 1024L;
    private static final long PERSONAL_MARKDOWN_MULTIPART_OVERHEAD = 64L * 1024L;
    private static final long PERSONAL_JSON_MAXIMUM = 2L * 1024L * 1024L;

    public record UploadPolicy(String kind, long maximumBytes, String overflowCode) {}

    private static final Map<String, UploadPolicy> UPLOAD_POLICIES = Map.of(
            "knowledge",
            new UploadPolicy("knowledge", 22L * 1024L * 1024L, "document_file_too_large"),
            "skill",
            new UploadPolicy("skill", 26L * 1024L * 1024L, "skill_zip_too_large"),
            "session_file",
            new UploadPolicy("session_file", 52L * 1024L * 1024L, "document_file_too_large"),
            "personal_markdown",
            new UploadPolicy(
                    "personal_markdown",
                    MAX_PERSONAL_MARKDOWN_BYTES + PERSONAL_MARKDOWN_MULTIPART_OVERHEAD,
                    "skill_markdown_too_large"),
            "personal_json",
            new UploadPolicy(
                    "personal_json",
                    PERSONAL_JSON_MAXIMUM,
                    "skill_personal_request_too_large"));

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        UploadPolicy policy = matchUploadPolicy(request.getMethod(), request.getRequestURI());
        if (policy == null) {
            filterChain.doFilter(request, response);
            return;
        }

        Long contentLength = parseContentLength(request);
        if (contentLength != null && contentLength > policy.maximumBytes()) {
            byte[] body = ("{\"detail\":\"" + policy.overflowCode() + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * 根据 HTTP 方法与请求路径匹配上传准入策略；非上传写入口返回 null。
     */
    public static UploadPolicy matchUploadPolicy(String method, String path) {
        if (method == null || !"POST".equalsIgnoreCase(method) || path == null) {
            return null;
        }
        if (path.startsWith("/api/v1/knowledge-bases/")
                && (path.endsWith("/documents/upload") || path.endsWith("/versions/upload"))) {
            return UPLOAD_POLICIES.get("knowledge");
        }
        if ("/api/v1/admin/skills/import".equals(path)
                || (path.startsWith("/api/v1/admin/skills/") && path.endsWith("/versions"))) {
            return UPLOAD_POLICIES.get("skill");
        }
        if (path.startsWith("/api/v1/sessions/") && path.endsWith("/files")) {
            return UPLOAD_POLICIES.get("session_file");
        }
        if ("/api/v1/me/skills/parse".equals(path)
                || "/api/v1/admin/skills/parse-markdown".equals(path)) {
            return UPLOAD_POLICIES.get("personal_markdown");
        }
        if ("/api/v1/me/skills".equals(path)
                || "/api/v1/admin/skills/markdown".equals(path)
                || (path.startsWith("/api/v1/me/skills/") && path.endsWith("/versions"))
                || (path.startsWith("/api/v1/admin/skills/")
                        && path.endsWith("/versions/markdown"))) {
            return UPLOAD_POLICIES.get("personal_json");
        }
        return null;
    }

    private static Long parseContentLength(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders("Content-Length");
        Long largest = null;
        if (headers != null) {
            for (String raw : Collections.list(headers)) {
                if (raw == null) {
                    continue;
                }
                try {
                    long parsed = Long.parseLong(raw.trim());
                    if (parsed >= 0 && (largest == null || parsed > largest)) {
                        largest = parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // 忽略非法 Content-Length 头
                }
            }
        }
        if (largest == null && request.getContentLengthLong() >= 0) {
            largest = request.getContentLengthLong();
        }
        return largest;
    }
}
