package com.athena.security.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.AthenaProperties;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.model.Authenticator;
import com.athena.web.DomainException;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AuthPrecheckFilterExtendedTest {

    private static ObjectProvider<Authenticator> providerWith(Authenticator authenticator) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        if (authenticator != null) {
            beanFactory.addBean("authenticator", authenticator);
        }
        return beanFactory.getBeanProvider(Authenticator.class);
    }

    @Test
    void doFilterInternal_coversPublicOriginDbErrorsRoleChecksAndIpv6Host() throws Exception {
        AthenaProperties props = new AthenaProperties();
        props.setPublicOrigin("https://athena.example.com");
        Instant now = Instant.now();

        AuthContext memberCtx = new AuthContext(
                new AuthUser(
                        "u1",
                        "m@t.com",
                        "M",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "as_1");
        AuthContext deptCtx = new AuthContext(
                new AuthUser(
                        "u2",
                        "d@t.com",
                        "D",
                        UserStatus.ACTIVE,
                        UserRole.DEPT_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "as_2");
        Map<String, AuthContext> validTokens = Map.of("tok_m", memberCtx, "tok_d", deptCtx);

        Authenticator authenticator = token -> {
            if ("tok_dae".equals(token)) {
                throw new DataRetrievalFailureException("db down");
            }
            if ("tok_sql".equals(token)) {
                throw new RuntimeException(new SQLException("conn"));
            }
            if ("tok_other".equals(token)) {
                throw new IllegalStateException("unexpected");
            }
            return validTokens.get(token);
        };

        AuthPrecheckFilter filter = new AuthPrecheckFilter(providerWith(authenticator), props);
        String cookieName = props.getSessionCookieName();

        // 1. Non-API path and OPTIONS pass through
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/health");
        MockFilterChain healthChain = new MockFilterChain();
        filter.doFilterInternal(healthReq, new MockHttpServletResponse(), healthChain);
        assertThat(healthChain.getRequest()).isSameAs(healthReq);

        MockHttpServletRequest optReq = new MockHttpServletRequest("OPTIONS", "/api/v1/sessions");
        MockFilterChain optChain = new MockFilterChain();
        filter.doFilterInternal(optReq, new MockHttpServletResponse(), optChain);
        assertThat(optChain.getRequest()).isSameAs(optReq);

        // 2. Write request with disallowed Origin (using IPv6 serverName fallback)
        MockHttpServletRequest badOriginReq = new MockHttpServletRequest("POST", "/api/v1/sessions");
        badOriginReq.setScheme("https");
        badOriginReq.setServerName("::1");
        badOriginReq.setServerPort(8443);
        badOriginReq.addHeader("Origin", "https://evil.example.com");
        MockHttpServletResponse badOriginResp = new MockHttpServletResponse();
        MockFilterChain badOriginChain = new MockFilterChain();
        filter.doFilterInternal(badOriginReq, badOriginResp, badOriginChain);
        assertThat(badOriginResp.getStatus()).isEqualTo(403);
        assertThat(badOriginChain.getRequest()).isNull();

        // 3. Public route allowed
        MockHttpServletRequest pubReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        pubReq.addHeader("Origin", "https://athena.example.com");
        MockFilterChain pubChain = new MockFilterChain();
        filter.doFilterInternal(pubReq, new MockHttpServletResponse(), pubChain);
        assertThat(pubChain.getRequest()).isSameAs(pubReq);

        // 4. Null authenticator passes through
        AuthPrecheckFilter noAuthFilter = new AuthPrecheckFilter(providerWith(null), props);
        MockHttpServletRequest noAuthBeanReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        MockFilterChain noAuthChain = new MockFilterChain();
        noAuthFilter.doFilterInternal(noAuthBeanReq, new MockHttpServletResponse(), noAuthChain);
        assertThat(noAuthChain.getRequest()).isSameAs(noAuthBeanReq);

        // 5. Missing cookie -> 401
        MockHttpServletRequest noCookieReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        MockHttpServletResponse noCookieResp = new MockHttpServletResponse();
        filter.doFilterInternal(noCookieReq, noCookieResp, new MockFilterChain());
        assertThat(noCookieResp.getStatus()).isEqualTo(401);

        // 6. DataAccessException -> 503; RuntimeException(SQLException) -> 503; other -> rethrown
        MockHttpServletRequest daeReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        daeReq.setCookies(new Cookie(cookieName, "tok_dae"));
        MockHttpServletResponse daeResp = new MockHttpServletResponse();
        filter.doFilterInternal(daeReq, daeResp, new MockFilterChain());
        assertThat(daeResp.getStatus()).isEqualTo(503);

        MockHttpServletRequest sqlReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        sqlReq.setCookies(new Cookie(cookieName, "tok_sql"));
        MockHttpServletResponse sqlResp = new MockHttpServletResponse();
        filter.doFilterInternal(sqlReq, sqlResp, new MockFilterChain());
        assertThat(sqlResp.getStatus()).isEqualTo(503);

        MockHttpServletRequest otherReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
        otherReq.setCookies(new Cookie(cookieName, "tok_other"));
        assertThatThrownBy(
                        () -> filter.doFilterInternal(
                                otherReq, new MockHttpServletResponse(), new MockFilterChain()))
                .isInstanceOf(IllegalStateException.class);

        // 7. Skill manager path: MEMBER -> 403, DEPT_ADMIN -> 200; general admin: DEPT_ADMIN -> 403
        MockHttpServletRequest skillMemberReq =
                new MockHttpServletRequest("GET", "/api/v1/admin/skills");
        skillMemberReq.setCookies(new Cookie(cookieName, "tok_m"));
        MockHttpServletResponse skillMemberResp = new MockHttpServletResponse();
        filter.doFilterInternal(skillMemberReq, skillMemberResp, new MockFilterChain());
        assertThat(skillMemberResp.getStatus()).isEqualTo(403);

        MockHttpServletRequest skillDeptReq =
                new MockHttpServletRequest("GET", "/api/v1/admin/skills");
        skillDeptReq.setCookies(new Cookie(cookieName, "tok_d"));
        AtomicReference<AuthContext> observedAuth = new AtomicReference<>();
        filter.doFilterInternal(
                skillDeptReq,
                new MockHttpServletResponse(),
                (req, resp) -> observedAuth.set(
                        AuthPrecheckFilter.requireAuth((jakarta.servlet.http.HttpServletRequest) req)));
        assertThat(observedAuth.get()).isEqualTo(deptCtx);
        assertThat(AuthPrecheckFilter.requireAuth(skillDeptReq)).isEqualTo(deptCtx);

        MockHttpServletRequest adminDeptReq =
                new MockHttpServletRequest("GET", "/api/v1/admin/users");
        adminDeptReq.setCookies(new Cookie(cookieName, "tok_d"));
        MockHttpServletResponse adminDeptResp = new MockHttpServletResponse();
        filter.doFilterInternal(adminDeptReq, adminDeptResp, new MockFilterChain());
        assertThat(adminDeptResp.getStatus()).isEqualTo(403);

        // 8. Custom configured cookie name works
        AthenaProperties customProps = new AthenaProperties();
        customProps.setSessionCookieName("custom_sid");
        AuthPrecheckFilter customFilter =
                new AuthPrecheckFilter(providerWith(authenticator), customProps);
        MockHttpServletRequest customCookieReq =
                new MockHttpServletRequest("GET", "/api/v1/sessions");
        customCookieReq.setCookies(new Cookie("custom_sid", "tok_m"));
        MockFilterChain customChain = new MockFilterChain();
        customFilter.doFilterInternal(customCookieReq, new MockHttpServletResponse(), customChain);
        assertThat(customChain.getRequest()).isSameAs(customCookieReq);

        // requireAuth throws when missing
        assertThatThrownBy(() -> AuthPrecheckFilter.requireAuth(new MockHttpServletRequest()))
                .isInstanceOf(DomainException.class)
                .hasMessage("not_authenticated");
    }
}
