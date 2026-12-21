package com.athena.llm.provider;

import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 供应商模型目录 HTTP 拉取与 URL/SSRF 校验统一支撑组件。
 */
@Component
public class ProviderCatalogHttpSupport {

    public static final int MAX_CATALOG_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int READ_TIMEOUT_SECONDS = 15;
    private static final int CALL_TIMEOUT_SECONDS = 15;
    private static final Set<String> ALLOWED_PAGINATION_QUERY_KEYS = Set.of("limit", "after_id");

    private final OkHttpClient catalogHttpClient;
    private final SafePublicDns safePublicDns;
    private final ObjectMapper objectMapper;

    public ProviderCatalogHttpSupport(
            OkHttpClient httpClient, SafePublicDns safePublicDns, ObjectMapper objectMapper) {
        this.safePublicDns = Objects.requireNonNull(safePublicDns, "safePublicDns must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.catalogHttpClient = Objects.requireNonNull(httpClient, "httpClient must not be null")
                .newBuilder()
                .dns(this.safePublicDns)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .readTimeout(Duration.ofSeconds(READ_TIMEOUT_SECONDS))
                .callTimeout(Duration.ofSeconds(CALL_TIMEOUT_SECONDS))
                .build();
    }

    /**
     * 校验管理员配置的基址 URL（公网强制 HTTPS，严禁 userInfo/query/fragment 及路径穿越）。
     */
    public String validateAdminBaseUrl(
            String rawUrl, Set<String> allowedHosts, List<String> allowedPathPrefixes) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 2048) {
            throw invalidBaseUrl();
        }
        String trimmed = rawUrl.strip();
        if (containsPathTraversal(trimmed)) {
            throw invalidBaseUrl();
        }
        URI uri = parseStrictUri(trimmed);
        validateSchemeAndHost(uri, allowedHosts);
        validatePortAndForbiddenParts(uri);
        validateNormalizedPathPrefix(uri, allowedPathPrefixes);
        return stripTrailingSlashes(trimmed);
    }

    /**
     * 发起受控模型目录 GET 请求，仅允许在已校验基址后追加分页查询参数（limit / after_id）。
     */
    public JsonNode fetchJson(
            String validatedBaseUrl,
            String relativePath,
            Map<String, String> paginationQueryParams,
            ProviderAuthScheme authScheme,
            String apiKey,
            Map<String, String> extraHeaders,
            Set<String> allowedHosts,
            List<String> allowedPathPrefixes) {
        String cleanBase = validateAdminBaseUrl(validatedBaseUrl, allowedHosts, allowedPathPrefixes);
        String fullUrl = joinUrl(cleanBase, relativePath);
        validateAdminBaseUrl(fullUrl, allowedHosts, allowedPathPrefixes);

        HttpUrl httpUrl = buildPagedHttpUrl(fullUrl, paginationQueryParams);
        Request request = buildRequest(httpUrl, authScheme, apiKey, extraHeaders);
        try (Response response = catalogHttpClient.newCall(request).execute()) {
            return handleResponse(response);
        } catch (DomainException e) {
            throw e;
        } catch (IOException e) {
            throw catalogUnavailable();
        }
    }

    private HttpUrl buildPagedHttpUrl(String fullUrl, Map<String, String> paginationQueryParams) {
        HttpUrl parsed = HttpUrl.parse(fullUrl);
        if (parsed == null) {
            throw invalidBaseUrl();
        }
        if (paginationQueryParams == null || paginationQueryParams.isEmpty()) {
            return parsed;
        }
        HttpUrl.Builder builder = parsed.newBuilder();
        for (Map.Entry<String, String> entry : paginationQueryParams.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || !ALLOWED_PAGINATION_QUERY_KEYS.contains(key)) {
                throw invalidBaseUrl();
            }
            if (value != null && !value.isBlank()) {
                builder.addQueryParameter(key, value.strip());
            }
        }
        return builder.build();
    }

    private Request buildRequest(
            HttpUrl url,
            ProviderAuthScheme authScheme,
            String apiKey,
            Map<String, String> extraHeaders) {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || k.isBlank() || v == null || v.isBlank()) {
                    continue;
                }
                if ("authorization".equalsIgnoreCase(k)
                        || "x-api-key".equalsIgnoreCase(k)
                        || "content-type".equalsIgnoreCase(k)) {
                    continue;
                }
                rb.header(k.strip(), v.strip());
            }
        }
        String safeKey = apiKey != null ? apiKey : "";
        if (authScheme == ProviderAuthScheme.X_API_KEY) {
            rb.header("x-api-key", safeKey);
        } else {
            rb.header("Authorization", "Bearer " + safeKey);
        }
        return rb.build();
    }

    private JsonNode handleResponse(Response response) throws IOException {
        int code = response.code();
        if (code == 401 || code == 403) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_auth_failed");
        }
        if (code == 404 || code == 405) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_catalog_unsupported");
        }
        if (code < 200 || code >= 300) {
            throw catalogUnavailable();
        }
        ResponseBody body = response.body();
        if (body == null) {
            throw catalogUnavailable();
        }
        byte[] bytes = readBoundedBytes(body.byteStream());
        try {
            JsonNode root = objectMapper.readTree(new String(bytes, StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) {
                throw catalogUnavailable();
            }
            return root;
        } catch (IOException e) {
            throw catalogUnavailable();
        }
    }

    private static byte[] readBoundedBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_CATALOG_RESPONSE_BYTES) {
                throw catalogUnavailable();
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private URI parseStrictUri(String trimmed) {
        try {
            return URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw invalidBaseUrl();
        }
    }

    private void validateSchemeAndHost(URI uri, Set<String> allowedHosts) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isBlank()) {
            throw invalidBaseUrl();
        }
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        boolean isHttps = "https".equals(normalizedScheme);
        boolean isAllowedHttp =
                "http".equals(normalizedScheme) && safePublicDns.isExplicitlyWhitelistedHost(normalizedHost);
        if (!isHttps && !isAllowedHttp) {
            throw invalidBaseUrl();
        }
        if (allowedHosts != null && !allowedHosts.isEmpty() && !allowedHosts.contains(normalizedHost)) {
            throw invalidBaseUrl();
        }
    }

    private static void validatePortAndForbiddenParts(URI uri) {
        if (uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw invalidBaseUrl();
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw invalidBaseUrl();
        }
    }

    private static void validateNormalizedPathPrefix(URI uri, List<String> allowedPathPrefixes) {
        if (allowedPathPrefixes == null || allowedPathPrefixes.isEmpty()) {
            return;
        }
        String normalizedPath = uri.normalize().getRawPath();
        if (normalizedPath == null) {
            throw invalidBaseUrl();
        }
        boolean matched = false;
        for (String prefix : allowedPathPrefixes) {
            if (normalizedPath.equals(prefix) || normalizedPath.startsWith(prefix + "/")) {
                matched = true;
                break;
            }
        }
        if (!matched) {
            throw invalidBaseUrl();
        }
    }

    private static boolean containsPathTraversal(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        return lower.contains("..")
                || lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("\\");
    }

    public static String stripTrailingSlashes(String url) {
        String result = url.strip();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String joinUrl(String base, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return base;
        }
        String rel = relativePath.startsWith("/") ? relativePath : "/" + relativePath;
        return base + rel;
    }

    private static DomainException invalidBaseUrl() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_base_url_invalid");
    }

    private static DomainException catalogUnavailable() {
        return new DomainException(HttpStatus.BAD_GATEWAY, "llm_provider_catalog_unavailable");
    }
}
