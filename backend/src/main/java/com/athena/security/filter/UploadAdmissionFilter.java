package com.athena.security.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 上传准入与请求体体积限流过滤器。
 * 支持基于 Content-Length 的快速预检以及无 Content-Length（Chunked）场景下的流式字节计数拦截。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class UploadAdmissionFilter extends OncePerRequestFilter {

    private static final long MAX_PERSONAL_MARKDOWN_BYTES = 1024L * 1024L;
    private static final long PERSONAL_MARKDOWN_MULTIPART_OVERHEAD = 64L * 1024L;
    private static final long PERSONAL_JSON_MAXIMUM = 2L * 1024L * 1024L;

    public record UploadPolicy(String kind, long maximumBytes, String overflowCode) {
    }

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
        if (contentLength != null) {
            if (contentLength > policy.maximumBytes()) {
                writePayloadTooLargeResponse(response, policy.overflowCode());
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        // 无 Content-Length（如 Transfer-Encoding: chunked）时，包装请求输入流进行流式字节计数拦截
        HttpServletRequest wrappedRequest = new LimitedBodyHttpServletRequestWrapper(
                request, policy.maximumBytes(), policy.overflowCode());
        try {
            filterChain.doFilter(wrappedRequest, response);
        } catch (PayloadTooLargeException ex) {
            writePayloadTooLargeResponse(response, ex.getOverflowCode());
        } catch (ServletException | RuntimeException | IOException ex) {
            // 排查 ServletException / MultipartException 等外层异常包装的 PayloadTooLargeException
            PayloadTooLargeException cause = findPayloadTooLargeException(ex);
            if (cause != null) {
                writePayloadTooLargeResponse(response, cause.getOverflowCode());
                return;
            }
            throw ex;
        }
    }

    /**
     * 根据 HTTP 方法与请求路径匹配上传准入策略；非上传写入口返回 null。
     */
    public static UploadPolicy matchUploadPolicy(String method, String path) {
        if (method == null || !"POST".equalsIgnoreCase(method) || path == null) {
            return null;
        }
        if (isKnowledgeUploadPath(path)) {
            return UPLOAD_POLICIES.get("knowledge");
        }
        if (isSkillPackageUploadPath(path)) {
            return UPLOAD_POLICIES.get("skill");
        }
        if (isSessionFileUploadPath(path)) {
            return UPLOAD_POLICIES.get("session_file");
        }
        if (isPersonalMarkdownPath(path)) {
            return UPLOAD_POLICIES.get("personal_markdown");
        }
        if (isPersonalJsonPath(path)) {
            return UPLOAD_POLICIES.get("personal_json");
        }
        return null;
    }

    private static boolean isKnowledgeUploadPath(String path) {
        return path.startsWith("/api/v1/knowledge-bases/")
                && (path.endsWith("/documents/upload") || path.endsWith("/versions/upload"));
    }

    private static boolean isSkillPackageUploadPath(String path) {
        return "/api/v1/admin/skills/import".equals(path)
                || (path.startsWith("/api/v1/admin/skills/") && path.endsWith("/versions"));
    }

    private static boolean isSessionFileUploadPath(String path) {
        return path.startsWith("/api/v1/sessions/") && path.endsWith("/files");
    }

    private static boolean isPersonalMarkdownPath(String path) {
        return "/api/v1/me/skills/parse".equals(path)
                || "/api/v1/admin/skills/parse-markdown".equals(path);
    }

    private static boolean isPersonalJsonPath(String path) {
        return "/api/v1/me/skills".equals(path)
                || "/api/v1/admin/skills/markdown".equals(path)
                || (path.startsWith("/api/v1/me/skills/") && path.endsWith("/versions"))
                || (path.startsWith("/api/v1/admin/skills/")
                        && path.endsWith("/versions/markdown"));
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

    /**
     * 统一输出 HTTP 413 JSON 错误响应；若响应已提交则跳过写入。
     */
    private static void writePayloadTooLargeResponse(
            HttpServletResponse response, String overflowCode) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        byte[] body = ("{\"detail\":\"" + overflowCode + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /**
     * 沿异常 cause 链提取 PayloadTooLargeException（防止循环引用死循环）。
     */
    private static PayloadTooLargeException findPayloadTooLargeException(Throwable throwable) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            if (current instanceof PayloadTooLargeException payloadTooLarge) {
                return payloadTooLarge;
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * 流式读取请求体超过上传体积上限时抛出的异常。
     */
    public static final class PayloadTooLargeException extends RuntimeException {
        private final String overflowCode;

        public PayloadTooLargeException(String overflowCode) {
            super("Payload too large: " + overflowCode);
            this.overflowCode = overflowCode;
        }

        public String getOverflowCode() {
            return overflowCode;
        }
    }

    /**
     * 包装请求输入流与字符流，在无 Content-Length 场景下对请求体进行实时字节上限控制。
     */
    private static final class LimitedBodyHttpServletRequestWrapper extends HttpServletRequestWrapper {
        private final long maximumBytes;
        private final String overflowCode;
        private ServletInputStream limitedInputStream;
        private BufferedReader limitedReader;

        private LimitedBodyHttpServletRequestWrapper(
                HttpServletRequest request, long maximumBytes, String overflowCode) {
            super(request);
            this.maximumBytes = maximumBytes;
            this.overflowCode = overflowCode;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (limitedInputStream == null) {
                limitedInputStream = new CountingLimitedServletInputStream(
                        super.getInputStream(), maximumBytes, overflowCode);
            }
            return limitedInputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (limitedReader == null) {
                String encoding = getCharacterEncoding();
                Charset charset = encoding != null
                        ? Charset.forName(encoding)
                        : StandardCharsets.UTF_8;
                limitedReader = new BufferedReader(new InputStreamReader(getInputStream(), charset));
            }
            return limitedReader;
        }
    }

    /**
     * 带字节计数上限的 ServletInputStream 包装器，超过阈值立即抛出 PayloadTooLargeException。
     */
    static final class CountingLimitedServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long maximumBytes;
        private final String overflowCode;
        private long bytesRead = 0L;

        CountingLimitedServletInputStream(
                ServletInputStream delegate, long maximumBytes, String overflowCode) {
            this.delegate = delegate;
            this.maximumBytes = maximumBytes;
            this.overflowCode = overflowCode;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value != -1) {
                incrementAndCheck(1L);
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int count = delegate.read(b, off, len);
            if (count > 0) {
                incrementAndCheck(count);
            }
            return count;
        }

        @Override
        public int available() throws IOException {
            return delegate.available();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }

        private void incrementAndCheck(long delta) {
            bytesRead += delta;
            if (bytesRead > maximumBytes) {
                throw new PayloadTooLargeException(overflowCode);
            }
        }
    }
}
