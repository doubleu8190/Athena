package com.athena.knowledge.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Maintenance is globally read-only because organization and ACL writes can change knowledge visibility. */
@Component
@Order(-200)
@ConditionalOnProperty(name="athena.knowledge-maintenance", havingValue="true")
public class KnowledgeMaintenanceFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        boolean read = Set.of("GET", "HEAD", "OPTIONS").contains(method);
        boolean search = "POST".equals(method) && path.matches("/api/v1/knowledge-bases/[^/]+/search");
        boolean auth = "POST".equals(method)
                && Set.of(
                        "/api/v1/auth/login",
                        "/api/v1/auth/logout",
                        "/api/v1/auth/mock/login",
                        "/api/v1/auth/test/login").contains(path);
        if (path.startsWith("/api/") && !read && !search && !auth) {
            response.setStatus(503);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"detail\":\"knowledge_maintenance\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
