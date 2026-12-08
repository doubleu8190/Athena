package com.athena.knowledge.controller;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class KnowledgeMaintenanceFilterTest {
    @Test
    void blocksWritesIncludingAclAndAuthProfileWritesButAllowsKnowledgeSearchReadsAndLogin() throws Exception {
        var filter = new KnowledgeMaintenanceFilter();
        for (String spec : java.util.List.of(
                "POST /api/v1/knowledge-bases/kb/documents/text",
                "POST /api/v1/projects/p/knowledge-bases/kb",
                "POST /api/v1/org/departments/d",
                "PATCH /api/v1/auth/me",
                "POST /api/v1/auth/password")) {
            String[] parts = spec.split(" ", 2);
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            filter.doFilter(new MockHttpServletRequest(parts[0], parts[1]), response, chain);
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
            assertThat(response.getContentAsString()).contains("knowledge_maintenance");
            assertThat(chain.getRequest()).isNull();
        }
        for (String spec : java.util.List.of(
                "GET /api/v1/knowledge-bases/kb/search",
                "POST /api/v1/knowledge-bases/kb/search",
                "POST /api/v1/auth/login",
                "GET /api/v1/auth/feishu/callback")) {
            String[] parts = spec.split(" ", 2);
            var chain = new MockFilterChain();
            var request = new MockHttpServletRequest(parts[0], parts[1]);
            filter.doFilter(request, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).isSameAs(request);
        }
    }
}
