package com.athena.org.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.athena.config.TestProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.org.model.OrgModels.FeishuUserIdentity;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class FeishuClientTest {

    private static final String BASE_URL = "https://mock.feishu.local";

    private MockRestServiceServer server;
    private FeishuProperties feishuProperties;
    private MutableClock clock;
    private FeishuClient client;

    private static class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long millis) {
            this.current = this.current.plusMillis(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @BeforeEach
    void setUp() {
        feishuProperties = TestProperties.feishu()
                .enabled(true)
                .appId("cli_test_app")
                .appSecret("sec_test_123")
                .redirectUri("https://athena.example/callback")
                .build();

        clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(BASE_URL)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new FeishuClient(feishuProperties, builder.build(), BASE_URL + "/", clock);
    }

    @Test
    void disabledClient_throwsConflictOnAllOperations() {
        FeishuProperties disabledProps =
                TestProperties.feishu(feishuProperties).enabled(false).build();
        FeishuClient disabledClient =
                new FeishuClient(disabledProps, RestClient.builder().baseUrl(BASE_URL).build(), BASE_URL + "/", clock);
        assertThat(disabledClient.isEnabled()).isFalse();
        assertThatThrownBy(() -> disabledClient.buildAuthorizeUrl("state1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_not_enabled")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThatThrownBy(() -> disabledClient.getTenantAccessToken(false))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_not_enabled");
    }

    @Test
    void defaultConstructor_initializesWithoutError() {
        FeishuClient defaultClient = new FeishuClient(feishuProperties, clock);
        assertThat(defaultClient.isEnabled()).isTrue();
    }

    @Test
    void buildAuthorizeUrl_encodesParametersAndRejectsBlankState() {
        String url = client.buildAuthorizeUrl("st_123+abc");
        assertThat(url).startsWith(BASE_URL + "/open-apis/authen/v1/authorize?app_id=cli_test_app");
        assertThat(url).contains("redirect_uri=https%3A%2F%2Fathena.example%2Fcallback");
        assertThat(url).contains("state=st_123%2Babc");

        assertThatThrownBy(() -> client.buildAuthorizeUrl("  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_state");
        assertThatThrownBy(() -> client.buildAuthorizeUrl(null))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_state");
    }

    @Test
    void getTenantAccessToken_cachesAndRefreshesWhenExpiredOrForced() {
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_1\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"tenant_access_token\":\"tok_2\",\"expire\":\"3600\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_3\",\"expire\":10}", MediaType.APPLICATION_JSON));

        assertThat(client.getTenantAccessToken(false)).isEqualTo("tok_1");
        assertThat(client.getTenantAccessToken(false)).isEqualTo("tok_1");
        assertThat(client.getTenantAccessToken(true)).isEqualTo("tok_2");

        clock.advanceMillis(4_000_000L);
        assertThat(client.getTenantAccessToken(false)).isEqualTo("tok_3");
        server.verify();
    }

    @Test
    void getTenantAccessToken_handlesApiErrorsAndMalformedPayload() {
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":10003,\"msg\":\"bad secret\"}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.getTenantAccessToken(true))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");

        server.reset();
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"\",\"expire\":0}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.getTenantAccessToken(true))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");

        server.reset();
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withServerError());
        assertThatThrownBy(() -> client.getTenantAccessToken(true))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");
    }

    @Test
    void exchangeCodeForUser_succeedsAndRetriesOnExpiredTenantToken() {
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_old\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/oidc/access_token"))
                .andRespond(withSuccess("{\"code\":99991663,\"msg\":\"token expired\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_new\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/oidc/access_token"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"access_token\":\"user_tok_1\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/user_info"))
                .andRespond(withSuccess("""
                        {
                          "code": 0,
                          "data": {
                            "union_id": "on_123",
                            "open_id": "ou_123",
                            "en_name": "Alice En",
                            "email": "alice@example.com",
                            "avatar_thumb": "https://img/thumb.png",
                            "employee_no": "E100",
                            "job_title": "Engineer"
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        FeishuUserIdentity id = client.exchangeCodeForUser(" code_abc ");
        assertThat(id.unionId()).isEqualTo("on_123");
        assertThat(id.openId()).isEqualTo("ou_123");
        assertThat(id.name()).isEqualTo("Alice En");
        assertThat(id.email()).isEqualTo("alice@example.com");
        assertThat(id.avatarUrl()).isEqualTo("https://img/thumb.png");
        assertThat(id.employeeNo()).isEqualTo("E100");
        assertThat(id.jobTitle()).isEqualTo("Engineer");
        server.verify();
    }

    @Test
    void exchangeCodeForUser_rejectsInvalidCodeAndUpstreamErrors() {
        assertThatThrownBy(() -> client.exchangeCodeForUser(null))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");
        assertThatThrownBy(() -> client.exchangeCodeForUser("   "))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");
        assertThatThrownBy(() -> client.exchangeCodeForUser("x".repeat(513)))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");

        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_1\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/oidc/access_token"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.exchangeCodeForUser("code1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");

        server.reset();
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/oidc/access_token"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"access_token\":\"u_tok\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/user_info"))
                .andRespond(withSuccess("{\"code\":40001,\"msg\":\"fail\"}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.exchangeCodeForUser("code2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");

        server.reset();
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/oidc/access_token"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"access_token\":\"u_tok\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/authen/v1/user_info"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"name\":\"NoId\"}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.exchangeCodeForUser("code3"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_auth_failed");
    }

    @Test
    void listDepartments_paginatesRetriesExpiredTokenAndGuardsDuplicatePageToken() {
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_1\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("/open-apis/contact/v3/departments/0/children")))
                .andRespond(withSuccess("{\"code\":99991664}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_2\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("/open-apis/contact/v3/departments/0/children")))
                .andRespond(withSuccess("""
                        {
                          "code": 0,
                          "data": {
                            "has_more": true,
                            "page_token": "pt_2",
                            "items": [
                              {"open_department_id": "od_1", "parent_department_id": "0", "name": "HQ", "order": "10", "status": {"is_deleted": false}}
                            ]
                          }
                        }
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("page_token=pt_2")))
                .andRespond(withSuccess("""
                        {
                          "code": 0,
                          "data": {
                            "has_more": false,
                            "items": [
                              {"department_id": "d_2", "parent_department_id": "od_1", "order": "bad_num", "status": {"is_deleted": true}}
                            ]
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        List<RemoteDepartment> depts = client.listDepartments();
        assertThat(depts).hasSize(2);
        assertThat(depts.get(0).externalId()).isEqualTo("od_1");
        assertThat(depts.get(0).orderIndex()).isEqualTo(10);
        assertThat(depts.get(0).isDeleted()).isFalse();
        assertThat(depts.get(1).externalId()).isEqualTo("d_2");
        assertThat(depts.get(1).name()).isEqualTo("d_2");
        assertThat(depts.get(1).orderIndex()).isZero();
        assertThat(depts.get(1).isDeleted()).isTrue();

        server.reset();
        server.expect(requestTo(Matchers.containsString("/departments/0/children")))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"has_more\":true,\"page_token\":\"dup\",\"items\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("page_token=dup")))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"has_more\":true,\"page_token\":\"dup\",\"items\":[]}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.listDepartments())
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");

        server.reset();
        server.expect(requestTo(Matchers.containsString("/departments/0/children")))
                .andRespond(withSuccess("{\"code\":0}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.listDepartments())
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");

        server.reset();
        server.expect(requestTo(Matchers.containsString("/departments/0/children")))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"has_more\":false,\"items\":[{\"name\":\"NoId\"}]}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.listDepartments())
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");
    }

    @Test
    void listDepartmentUsers_paginatesAndParsesStatusesAvatarsAndFallbackDept() {
        assertThatThrownBy(() -> client.listDepartmentUsers(" "))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");

        server.expect(requestTo(BASE_URL + "/open-apis/auth/v3/tenant_access_token/internal"))
                .andRespond(withSuccess("{\"code\":0,\"tenant_access_token\":\"tok_1\",\"expire\":7200}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("/users/find_by_department")))
                .andRespond(withSuccess("""
                        {
                          "code": 0,
                          "data": {
                            "has_more": true,
                            "page_token": "u_pt_2",
                            "items": [
                              {
                                "union_id": "on_1",
                                "open_id": "ou_1",
                                "name": "Alice",
                                "enterprise_email": "alice@corp.com",
                                "employee_no": "E01",
                                "job_title": "Lead",
                                "department_ids": ["od_1", "od_1", "od_2"],
                                "status": {"is_resigned": false, "is_frozen": false, "is_exited": false, "is_activated": true},
                                "avatar": {"avatar_240": "https://img/240.png"}
                              }
                            ]
                          }
                        }
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("page_token=u_pt_2")))
                .andRespond(withSuccess("""
                        {
                          "code": 0,
                          "data": {
                            "has_more": false,
                            "items": [
                              {
                                "open_id": "ou_2",
                                "en_name": "Bob",
                                "email": "bob@corp.com",
                                "status": {"is_activated": false}
                              }
                            ]
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        List<RemoteEmployee> emps = client.listDepartmentUsers("od_fallback");
        assertThat(emps).hasSize(2);
        assertThat(emps.get(0).departmentExternalIds()).containsExactly("od_1", "od_2");
        assertThat(emps.get(0).isActive()).isTrue();
        assertThat(emps.get(0).avatarUrl()).isEqualTo("https://img/240.png");

        assertThat(emps.get(1).departmentExternalIds()).containsExactly("od_fallback");
        assertThat(emps.get(1).isActive()).isFalse();

        server.reset();
        server.expect(requestTo(Matchers.containsString("/users/find_by_department")))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"has_more\":true,\"page_token\":\"dup_u\",\"items\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(Matchers.containsString("page_token=dup_u")))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"has_more\":true,\"page_token\":\"dup_u\",\"items\":[]}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.listDepartmentUsers("od_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");

        server.reset();
        server.expect(requestTo(Matchers.containsString("/users/find_by_department")))
                .andRespond(withServerError());
        assertThatThrownBy(() -> client.listDepartmentUsers("od_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_upstream_error");
    }
}
