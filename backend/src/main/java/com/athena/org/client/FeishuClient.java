package com.athena.org.client;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.FeishuProperties;
import com.athena.org.model.OrgModels.FeishuUserIdentity;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.web.DomainException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * 飞书开放平台原生 SSO 与通讯录 REST 客户端（基于 Spring RestClient）。
 */
@Component
public class FeishuClient {

    private static final Logger log = LoggerFactory.getLogger(FeishuClient.class);

    private static final int MAX_PAGES = 1000;
    private static final long TOKEN_REFRESH_LEAD_MILLIS = 300_000L;
    private static final Set<Integer> TOKEN_EXPIRED_CODES = Set.of(99991663, 99991664, 99991668);
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {
    };

    private record CachedToken(String value, long expiresAtMillis) {
    }

    private final FeishuProperties config;
    private final RestClient restClient;
    private final String baseUrl;
    private final int pageSize;
    private final Clock clock;
    private final Object tokenLock = new Object();
    private volatile CachedToken cachedToken;

    @Autowired
    public FeishuClient(FeishuProperties config, Clock clock) {
        this(config, createDefaultRestClient(resolveBaseUrl(config)), resolveBaseUrl(config), clock);
    }

    public FeishuClient(AthenaProperties properties, Clock clock) {
        this(properties.getFeishu(), clock);
    }

    /**
     * 使用显式指定的飞书 API 基础地址构造客户端（供私有化部署或本地集成测试使用）。
     */
    public static FeishuClient forBaseUrl(
            AthenaProperties properties, String baseUrl, Clock clock) {
        return new FeishuClient(
                properties.getFeishu(), createDefaultRestClient(baseUrl), baseUrl, clock);
    }

    FeishuClient(
            AthenaProperties properties,
            RestClient restClient,
            String baseUrl,
            Clock clock) {
        this(properties.getFeishu(), restClient, baseUrl, clock);
    }

    FeishuClient(
            FeishuProperties config,
            RestClient restClient,
            String baseUrl,
            Clock clock) {
        this.config = config;
        this.restClient = restClient;
        String normalizedBase = baseUrl != null ? baseUrl.trim() : "";
        this.baseUrl = normalizedBase.endsWith("/")
                ? normalizedBase.substring(0, normalizedBase.length() - 1)
                : normalizedBase;
        this.pageSize = resolvePageSize(config);
        this.clock = clock;
    }

    private static String resolveBaseUrl(FeishuProperties config) {
        if (config == null || config.getBaseUrl() == null || config.getBaseUrl().isBlank()) {
            throw new IllegalArgumentException("feishu_base_url_invalid");
        }
        return config.getBaseUrl().trim();
    }

    private static int resolvePageSize(FeishuProperties config) {
        if (config == null || config.getPageSize() < 1 || config.getPageSize() > 50) {
            throw new IllegalArgumentException("feishu_page_size_invalid");
        }
        return config.getPageSize();
    }

    private static RestClient createDefaultRestClient(String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(15_000);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    public boolean isEnabled() {
        return config.isEnabled();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public int getPageSize() {
        return pageSize;
    }

    public boolean hasValidCachedToken() {
        CachedToken current = cachedToken;
        return current != null && clock.millis() < current.expiresAtMillis();
    }

    /**
     * 构造飞书 OAuth2 浏览器授权跳转地址。
     */
    public String buildAuthorizeUrl(String state) {
        ensureEnabled();
        if (state == null || state.isBlank()) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "invalid_oauth_state");
        }
        return baseUrl
                + "/open-apis/authen/v1/authorize?app_id="
                + urlEncode(config.getAppId())
                + "&redirect_uri="
                + urlEncode(config.getRedirectUri())
                + "&state="
                + urlEncode(state);
    }

    /**
     * 获取自建应用 tenant_access_token，进程内缓存并在过期前自动刷新。
     */
    public String getTenantAccessToken(boolean forceRefresh) {
        ensureEnabled();
        long now = clock.millis();
        CachedToken current = cachedToken;
        if (!forceRefresh && current != null && now < current.expiresAtMillis()) {
            return current.value();
        }
        synchronized (tokenLock) {
            now = clock.millis();
            current = cachedToken;
            if (!forceRefresh && current != null && now < current.expiresAtMillis()) {
                return current.value();
            }
            Map<String, Object> payload = executePost(
                    "/open-apis/auth/v3/tenant_access_token/internal",
                    null,
                    Map.of(
                            "app_id",
                            config.getAppId(),
                            "app_secret",
                            config.getAppSecret()));

            Map<String, Object> dataFallback = asMap(payload.get("data"));
            String token = asText(payload.get("tenant_access_token"));
            if (token == null && dataFallback != null) {
                token = asText(dataFallback.get("tenant_access_token"));
            }
            Number expireRaw = asNumber(payload.get("expire"));
            if (expireRaw == null && dataFallback != null) {
                expireRaw = asNumber(dataFallback.get("expire"));
            }
            if (token == null || expireRaw == null || expireRaw.doubleValue() <= 0) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
            }
            long expireMillis = (long) (expireRaw.doubleValue() * 1000L);
            long leadMillis = Math.min(TOKEN_REFRESH_LEAD_MILLIS, expireMillis / 4);
            long effectiveTtl = Math.max(1000L, expireMillis - leadMillis);
            cachedToken = new CachedToken(token, clock.millis() + effectiveTtl);
            return token;
        }
    }

    /**
     * 使用一次性 OAuth code 换取飞书用户身份资料。
     */
    public FeishuUserIdentity exchangeCodeForUser(String code) {
        ensureEnabled();
        if (code == null || code.isBlank() || code.length() > 512) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }
        Map<String, Object> oidcResp = executeTenantPost(
                "/open-apis/authen/v1/oidc/access_token",
                Map.of("grant_type", "authorization_code", "code", code.trim()));
        Map<String, Object> oidcData = asMap(oidcResp.get("data"));
        String userToken = oidcData != null ? asText(oidcData.get("access_token")) : null;
        if (userToken == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }

        Map<String, Object> userResp = executeGet("/open-apis/authen/v1/user_info", userToken);
        Map<String, Object> userData = asMap(userResp.get("data"));
        if (userData == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }

        String unionId = optionalText(userData.get("union_id"), 128);
        String openId = optionalText(userData.get("open_id"), 128);
        if (unionId == null && openId == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }
        return new FeishuUserIdentity(
                unionId,
                openId,
                firstText(userData, 80, "name", "en_name"),
                firstText(userData, 320, "enterprise_email", "email"),
                firstText(userData, 1024, "avatar_url", "avatar_middle", "avatar_thumb"),
                optionalText(userData.get("employee_no"), 64),
                optionalText(userData.get("job_title"), 120));
    }

    /**
     * 分页拉取应用可见范围内的全部飞书部门。
     */
    public List<RemoteDepartment> listDepartments() {
        ensureEnabled();
        List<RemoteDepartment> results = new ArrayList<>();
        String pageToken = null;
        Set<String> seenTokens = new HashSet<>();

        for (int page = 0; page < MAX_PAGES; page++) {
            UriComponentsBuilder builder = UriComponentsBuilder.fromPath(
                    "/open-apis/contact/v3/departments/0/children")
                    .queryParam("department_id_type", "open_department_id")
                    .queryParam("fetch_child", "true")
                    .queryParam("page_size", pageSize);
            if (pageToken != null) {
                builder.queryParam("page_token", pageToken);
            }
            Map<String, Object> resp = executeTenantGet(builder.toUriString());
            Map<String, Object> data = asMap(resp.get("data"));
            if (data == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            List<Map<String, Object>> items = asMapList(data.get("items"));
            for (Map<String, Object> item : items) {
                results.add(parseRemoteDepartment(item));
            }
            String nextToken = optionalText(data.get("page_token"), 512);
            boolean hasMore = Boolean.TRUE.equals(data.get("has_more"));
            if (!hasMore || nextToken == null) {
                return results;
            }
            if (!seenTokens.add(nextToken)) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            pageToken = nextToken;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
    }

    /**
     * 分页拉取指定飞书部门下的直属员工列表。
     */
    public List<RemoteEmployee> listDepartmentUsers(String departmentExternalId) {
        ensureEnabled();
        if (departmentExternalId == null || departmentExternalId.isBlank()) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
        }
        List<RemoteEmployee> results = new ArrayList<>();
        String pageToken = null;
        Set<String> seenTokens = new HashSet<>();

        for (int page = 0; page < MAX_PAGES; page++) {
            UriComponentsBuilder builder = UriComponentsBuilder.fromPath(
                    "/open-apis/contact/v3/users/find_by_department")
                    .queryParam("department_id", departmentExternalId)
                    .queryParam("department_id_type", "open_department_id")
                    .queryParam("user_id_type", "open_id")
                    .queryParam("page_size", pageSize);
            if (pageToken != null) {
                builder.queryParam("page_token", pageToken);
            }
            Map<String, Object> resp = executeTenantGet(builder.toUriString());
            Map<String, Object> data = asMap(resp.get("data"));
            if (data == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            List<Map<String, Object>> items = asMapList(data.get("items"));
            for (Map<String, Object> item : items) {
                results.add(parseRemoteEmployee(item, departmentExternalId));
            }
            String nextToken = optionalText(data.get("page_token"), 512);
            boolean hasMore = Boolean.TRUE.equals(data.get("has_more"));
            if (!hasMore || nextToken == null) {
                return results;
            }
            if (!seenTokens.add(nextToken)) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            pageToken = nextToken;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
    }

    private Map<String, Object> executeTenantGet(String uri) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = getTenantAccessToken(attempt > 0);
            Map<String, Object> resp = executeGetRaw(uri, token);
            Integer apiCode = extractApiCode(resp);
            if (apiCode != null && apiCode != 0) {
                if (attempt == 0 && TOKEN_EXPIRED_CODES.contains(apiCode)) {
                    continue;
                }
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            return resp;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
    }

    private Map<String, Object> executeTenantPost(String uri, Map<String, Object> body) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = getTenantAccessToken(attempt > 0);
            Map<String, Object> resp = executePostRaw(uri, token, body);
            Integer apiCode = extractApiCode(resp);
            if (apiCode != null && apiCode != 0) {
                if (attempt == 0 && TOKEN_EXPIRED_CODES.contains(apiCode)) {
                    continue;
                }
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
            }
            return resp;
        }
        throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
    }

    private Map<String, Object> executeGet(String uri, String bearerToken) {
        Map<String, Object> resp = executeGetRaw(uri, bearerToken);
        Integer apiCode = extractApiCode(resp);
        if (apiCode != null && apiCode != 0) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }
        return resp;
    }

    private Map<String, Object> executePost(String uri, String bearerToken, Map<String, Object> body) {
        Map<String, Object> resp = executePostRaw(uri, bearerToken, body);
        Integer apiCode = extractApiCode(resp);
        if (apiCode != null && apiCode != 0) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_auth_failed");
        }
        return resp;
    }

    private Map<String, Object> executeGetRaw(String uri, String bearerToken) {
        try {
            RestClient.RequestHeadersSpec<?> spec = restClient.get().uri(uri);
            if (bearerToken != null) {
                spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
            }
            Map<String, Object> body = spec.retrieve().body(MAP_TYPE);
            if (body == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            return body;
        } catch (RestClientException e) {
            log.warn("feishu_http_get_failed uri={} type={}", uri, e.getClass().getSimpleName());
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
        }
    }

    private Map<String, Object> executePostRaw(
            String uri, String bearerToken, Map<String, Object> payload) {
        try {
            RestClient.RequestBodySpec spec = restClient.post().uri(uri).contentType(MediaType.APPLICATION_JSON);
            if (bearerToken != null) {
                spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
            }
            Map<String, Object> body = spec.body(payload).retrieve().body(MAP_TYPE);
            if (body == null) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
            }
            return body;
        } catch (RestClientException e) {
            log.warn("feishu_http_post_failed uri={} type={}", uri, e.getClass().getSimpleName());
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
        }
    }

    private void ensureEnabled() {
        if (!isEnabled()) {
            throw new DomainException(HttpStatus.CONFLICT, "feishu_not_enabled");
        }
    }

    private static Integer extractApiCode(Map<String, Object> resp) {
        Number code = asNumber(resp.get("code"));
        return code != null ? code.intValue() : null;
    }

    private static RemoteDepartment parseRemoteDepartment(Map<String, Object> item) {
        String extId = optionalText(item.get("open_department_id"), 128);
        if (extId == null) {
            extId = optionalText(item.get("department_id"), 128);
        }
        if (extId == null) {
            throw new DomainException(HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
        }
        String parentExtId = optionalText(item.get("parent_department_id"), 128);
        String name = optionalText(item.get("name"), 120);
        Number orderRaw = asNumber(item.get("order"));
        int orderIndex = orderRaw != null ? orderRaw.intValue() : 0;
        Map<String, Object> statusMap = asMap(item.get("status"));
        boolean isDeleted = statusMap != null && Boolean.TRUE.equals(statusMap.get("is_deleted"));
        return new RemoteDepartment(extId, parentExtId, name != null ? name : extId, orderIndex, isDeleted);
    }

    private static RemoteEmployee parseRemoteEmployee(
            Map<String, Object> item, String fallbackDeptExtId) {
        String unionId = optionalText(item.get("union_id"), 128);
        String openId = optionalText(item.get("open_id"), 128);
        List<String> deptIds = new ArrayList<>();
        Object rawDeptIds = item.get("department_ids");
        if (rawDeptIds instanceof List<?> list) {
            for (Object obj : list) {
                String val = optionalText(obj, 128);
                if (val != null && !deptIds.contains(val)) {
                    deptIds.add(val);
                }
            }
        }
        if (deptIds.isEmpty() && fallbackDeptExtId != null && !"0".equals(fallbackDeptExtId)) {
            deptIds.add(fallbackDeptExtId);
        }
        Map<String, Object> statusMap = asMap(item.get("status"));
        boolean isActive = true;
        if (statusMap != null) {
            boolean resigned = Boolean.TRUE.equals(statusMap.get("is_resigned"));
            boolean frozen = Boolean.TRUE.equals(statusMap.get("is_frozen"));
            boolean exited = Boolean.TRUE.equals(statusMap.get("is_exited"));
            Object activated = statusMap.get("is_activated");
            boolean notActivated = activated instanceof Boolean b && !b;
            isActive = !resigned && !frozen && !exited && !notActivated;
        }
        Map<String, Object> avatarMap = asMap(item.get("avatar"));
        String avatarUrl = null;
        if (avatarMap != null) {
            avatarUrl = firstText(avatarMap, 1024, "avatar_origin", "avatar_640", "avatar_240", "avatar_72");
        }
        return new RemoteEmployee(
                unionId,
                openId,
                firstText(item, 80, "name", "en_name"),
                firstText(item, 320, "enterprise_email", "email"),
                optionalText(item.get("employee_no"), 64),
                avatarUrl,
                optionalText(item.get("job_title"), 120),
                deptIds,
                isActive);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add((Map<String, Object>) map);
            }
        }
        return result;
    }

    private static Number asNumber(Object value) {
        if (value instanceof Number n) {
            return n;
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String asText(Object value) {
        if (value instanceof String s) {
            String trimmed = s.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
        return null;
    }

    private static String optionalText(Object value, int maxLength) {
        String text = asText(value);
        if (text == null) {
            return null;
        }
        return text.length() > maxLength ? text.substring(0, maxLength) : text;
    }

    private static String firstText(Map<String, Object> map, int maxLength, String... keys) {
        for (String key : keys) {
            String val = optionalText(map.get(key), maxLength);
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value != null ? value : "", StandardCharsets.UTF_8);
    }
}
