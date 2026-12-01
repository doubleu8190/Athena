package com.athena.security.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link UploadAdmissionFilter} 单元测试，覆盖 Content-Length 预检与 Chunked 流式体积限流。
 */
class UploadAdmissionFilterTest {

    private static final int PERSONAL_JSON_LIMIT = 2 * 1024 * 1024;

    private final UploadAdmissionFilter filter = new UploadAdmissionFilter();

    /**
     * 构造无 Content-Length（模拟 Transfer-Encoding: chunked）的请求对象。
     */
    private static MockHttpServletRequest chunkedPostRequest(String uri, byte[] body) {
        MockHttpServletRequest request =
                new MockHttpServletRequest("POST", uri) {
                    @Override
                    public long getContentLengthLong() {
                        return -1L;
                    }

                    @Override
                    public int getContentLength() {
                        return -1;
                    }
                };
        request.addHeader("Transfer-Encoding", "chunked");
        request.setContent(body);
        return request;
    }

    @Test
    void rejectsRequestWithOversizedContentLengthHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/me/skills");
        request.addHeader("Content-Length", String.valueOf(PERSONAL_JSON_LIMIT + 1));
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain chain = (req, res) -> {
            throw new AssertionError("Should not invoke filter chain when Content-Length exceeds limit");
        };

        filter.doFilter(request, response, chain);

        assertEquals(413, response.getStatus());
        assertEquals("{\"detail\":\"skill_personal_request_too_large\"}", response.getContentAsString());
    }

    @Test
    void rejectsChunkedUploadExceedingLimitWith413() throws Exception {
        byte[] oversizedBody = new byte[PERSONAL_JSON_LIMIT + 1];
        MockHttpServletRequest request = chunkedPostRequest("/api/v1/me/skills", oversizedBody);
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 模拟下游（如 Controller / Jackson）流式读取请求体直至触发上限
        FilterChain chain = (req, res) -> {
            byte[] buffer = new byte[8192];
            while (req.getInputStream().read(buffer) != -1) {
                // 持续读取直到触发 PayloadTooLargeException
            }
        };

        filter.doFilter(request, response, chain);

        assertEquals(413, response.getStatus());
        assertEquals("{\"detail\":\"skill_personal_request_too_large\"}", response.getContentAsString());
    }

    @Test
    void rejectsChunkedUploadWhenExceptionWrappedInServletException() throws Exception {
        byte[] oversizedBody = new byte[PERSONAL_JSON_LIMIT + 10];
        MockHttpServletRequest request = chunkedPostRequest("/api/v1/me/skills", oversizedBody);
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 模拟容器或 DispatcherServlet 将流式读取抛出的 PayloadTooLargeException 包装为 ServletException
        FilterChain chain = (req, res) -> {
            try {
                byte[] buffer = new byte[8192];
                while (req.getInputStream().read(buffer) != -1) {
                    // 持续读取
                }
            } catch (RuntimeException ex) {
                throw new ServletException("wrapped", ex);
            }
        };

        filter.doFilter(request, response, chain);

        assertEquals(413, response.getStatus());
        assertEquals("{\"detail\":\"skill_personal_request_too_large\"}", response.getContentAsString());
    }

    @Test
    void allowsChunkedUploadWithinLimit() throws Exception {
        byte[] validBody = "{\"name\":\"demo\"}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest request = chunkedPostRequest("/api/v1/me/skills", validBody);
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain chain = (req, res) -> {
            byte[] actual = req.getInputStream().readAllBytes();
            assertEquals(validBody.length, actual.length);
            ((MockHttpServletResponse) res).setStatus(200);
        };

        filter.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
    }

    @Test
    void countingLimitedServletInputStreamEnforcesExactByteBoundaryAndDelegatesState()
            throws IOException {
        ByteArrayInputStream backing = new ByteArrayInputStream(new byte[] {1, 2, 3, 4});
        final boolean[] listenerSet = {false};
        ServletInputStream delegate =
                new ServletInputStream() {
                    @Override
                    public boolean isFinished() {
                        return backing.available() == 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener readListener) {
                        listenerSet[0] = true;
                    }

                    @Override
                    public int read() {
                        return backing.read();
                    }
                };

        try (UploadAdmissionFilter.CountingLimitedServletInputStream limited = new UploadAdmissionFilter.CountingLimitedServletInputStream(
                delegate, 3L, "skill_zip_too_large")) {
            assertTrue(limited.isReady());
            assertFalse(limited.isFinished());
            limited.setReadListener(null);
            assertTrue(listenerSet[0]);

            // 前 3 个字节（刚好等于上限 3L）应正常读取
            assertEquals(1, limited.read());
            byte[] buf = new byte[2];
            assertEquals(2, limited.read(buf, 0, 2));

            // 读取第 4 个字节时超过上限 3L，应立即抛出 PayloadTooLargeException
            UploadAdmissionFilter.PayloadTooLargeException ex =
                    assertThrows(
                            UploadAdmissionFilter.PayloadTooLargeException.class, limited::read);
            assertEquals("skill_zip_too_large", ex.getOverflowCode());
        }
    }
}
