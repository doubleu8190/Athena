package com.athena.security.filter;


import com.athena.org.enums.UserStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.model.Authenticator;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthPrecheckFilterExtendedTest {

    @Test
    void doFilterInternal_coversPublicOriginDbErrorsRoleChecksAndIpv6Host() throws Exception {
        @SuppressWarnings("unchecked")
        ObjectProvider<Authenticator> provider = mock(ObjectProvider.class);
        Authenticator authenticator = mock(Authenticator.class);
        AthenaProperties props = new AthenaProperties();
        props.setPublicOrigin("https://athena.example.com");
        AuthPrecheckFilter filter = new AuthPrecheckFilter(provider, props);
        FilterChain chain = mock(FilterChain.class);
        Instant now = Instant.now();

        // 1. Non-API path and OPTIONS pass through
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        filter.doFilterInternal(healthReq, new MockHttpServletResponse(), chain);
        MockHttpServletRequest optReq = new MockHttpServletRequest("OPTIONS", "/api/v1/sessions");
        filter.doFilterInternal(optReq, new MockHttpServletResponse(), chain);

        // 2. Write request with disallowed Origin (using IPv6 serverName fallback)
        MockHttpServletRequest badOriginReq = new MockHttpServletRequest("POST", "/api/v1/sessions");
        badOriginReq.setScheme("https");
        badOriginReq.setServerName("::1");
        badOriginReq.setServerPort(8443);
        badOriginReq.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse badOriginResp = new MockHttpServletResponse();
        filter.doFilterInternal(badOriginReq, badOriginResp, chain);
        assertThat(badOriginResp.getStatus()).isEqualTo(403);

        // 3. Public route allowed
        MockHttpServletRequest pubReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        pubReq.addHeader("Origin", "https://athena.example.com");
        filter.doFilterInternal(pubReq, new MockHttpServletResponse(), chain);

        // 4. Null authenticator passes through
        when(provider.getIfAvailable()).thenReturn(null);
        MockHttpServletRequest noAuthBeanReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        filter.doFilterInternal(noAuthBeanReq, new MockHttpServletResponse(), chain);

        // 5. Missing cookie -> 401
        when(provider.getIfAvailable()).thenReturn(authenticator);
        MockHttpServletRequest noCookieReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        MockHttpServletResponse noCookieResp = new MockHttpServletResponse();
        filter.doFilterInternal(noCookieReq, noCookieResp, chain);
        assertThat(noCookieResp.getStatus()).isEqualTo(401);

        // 6. DataAccessException -> 503; RuntimeException(SQLException) -> 503; other RuntimeException -> rethrown
        MockHttpServletRequest daeReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        daeReq.setCookies(new Cookie("athena_session", "tok_dae"));
        when(authenticator.authenticate("tok_dae")).thenThrow(new DataRetrievalFailureException("db down"));
        MockHttpServletResponse daeResp = new MockHttpServletResponse();
        filter.doFilterInternal(daeReq, daeResp, chain);
        assertThat(daeResp.getStatus()).isEqualTo(503);

        MockHttpServletRequest sqlReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        sqlReq.setCookies(new Cookie("athena_session", "tok_sql"));
        when(authenticator.authenticate("tok_sql")).thenThrow(new RuntimeException(new SQLException("conn")));
        MockHttpServletResponse sqlResp = new MockHttpServletResponse();
        filter.doFilterInternal(sqlReq, sqlResp, chain);
        assertThat(sqlResp.getStatus()).isEqualTo(503);

        MockHttpServletRequest otherReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        otherReq.setCookies(new Cookie("athena_session", "tok_other"));
        when(authenticator.authenticate("tok_other")).thenThrow(new IllegalStateException("unexpected"));
        assertThatThrownBy(() -> filter.doFilterInternal(otherReq, new MockHttpServletResponse(), chain))
                .isInstanceOf(IllegalStateException.class);

        // 7. Skill manager path: MEMBER -> 403, DEPT_ADMIN -> 200; general admin path: DEPT_ADMIN -> 403
        AuthContext memberCtx = new AuthContext(new AuthUser("u1", "m@t.com", "M", UserStatus.ACTIVE, UserRole.MEMBER, null, null, null, now, now), "as_1");
        AuthContext deptCtx = new AuthContext(new AuthUser("u2", "d@t.com", "D", UserStatus.ACTIVE, UserRole.DEPT_ADMIN, null, null, null, now, now), "as_2");
        when(authenticator.authenticate("tok_m")).thenReturn(memberCtx);
        when(authenticator.authenticate("tok_d")).thenReturn(deptCtx);

        MockHttpServletRequest skillMemberReq = new MockHttpServletRequest("GET", "/api/v1/admin/skills");
        skillMemberReq.setCookies(new Cookie("athena_session", "tok_m"));
        MockHttpServletResponse skillMemberResp = new MockHttpServletResponse();
        filter.doFilterInternal(skillMemberReq, skillMemberResp, chain);
        assertThat(skillMemberResp.getStatus()).isEqualTo(403);

        MockHttpServletRequest skillDeptReq = new MockHttpServletRequest("GET", "/api/v1/admin/skills");
        skillDeptReq.setCookies(new Cookie("athena_session", "tok_d"));
        filter.doFilterInternal(skillDeptReq, new MockHttpServletResponse(), chain);
        assertThat(AuthPrecheckFilter.requireAuth(skillDeptReq)).isEqualTo(deptCtx);

        MockHttpServletRequest adminDeptReq = new MockHttpServletRequest("GET", "/api/v1/admin/users");
        adminDeptReq.setCookies(new Cookie("athena_session", "tok_d"));
        MockHttpServletResponse adminDeptResp = new MockHttpServletResponse();
        filter.doFilterInternal(adminDeptReq, adminDeptResp, chain);
        assertThat(adminDeptResp.getStatus()).isEqualTo(403);

        // requireAuth throws when missing
        assertThatThrownBy(() -> AuthPrecheckFilter.requireAuth(new MockHttpServletRequest()))
                .isInstanceOf(DomainException.class)
                .hasMessage("not_authenticated");
        verify(chain).doFilter(eq(skillDeptReq), any());
    }
}
