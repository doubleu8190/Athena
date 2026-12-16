package com.athena.security.filter;

import java.net.URI;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 同源 Origin 归一化与写请求校验工具。
 */
public final class OriginValidator {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private OriginValidator() {
    }

    /**
     * 把 http(s) origin 规范化为小写 scheme、host 和可选端口；非法格式返回 null。
     */
    public static String normalizeOrigin(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(value.trim());
            String lowerScheme = normalizeHttpScheme(uri.getScheme());
            if (lowerScheme == null || !hasOriginOnlyComponents(uri)) {
                return null;
            }
            return lowerScheme + "://" + formatNetloc(lowerScheme, uri.getHost(), uri.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 判断写请求 Origin 是否与请求自身源或配置的 publicOrigin 同源。
     */
    public static boolean isOriginAllowed(
            String method,
            String suppliedOrigin,
            String requestOrigin,
            String configuredPublicOrigin) {
        if (method != null && SAFE_METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            return true;
        }
        if (suppliedOrigin == null) {
            return true;
        }
        Set<String> allowed = new HashSet<>();
        String normalizedRequest = normalizeOrigin(requestOrigin);
        if (normalizedRequest != null) {
            allowed.add(normalizedRequest);
        }
        String normalizedPublic = normalizeOrigin(configuredPublicOrigin);
        if (normalizedPublic != null) {
            allowed.add(normalizedPublic);
        }
        String submitted = normalizeOrigin(suppliedOrigin);
        return submitted != null && allowed.contains(submitted);
    }

    private static String normalizeHttpScheme(String scheme) {
        if (scheme == null) {
            return null;
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        return ("http".equals(lowerScheme) || "https".equals(lowerScheme)) ? lowerScheme : null;
    }

    private static boolean hasOriginOnlyComponents(URI uri) {
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return false;
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return false;
        }
        return uri.getRawQuery() == null
                && uri.getRawFragment() == null
                && uri.getRawUserInfo() == null;
    }

    private static String formatNetloc(String lowerScheme, String host, int port) {
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (lowerHost.contains(":") && !lowerHost.startsWith("[")) {
            lowerHost = "[" + lowerHost + "]";
        }
        int defaultPort = "http".equals(lowerScheme) ? 80 : 443;
        return (port == -1 || port == defaultPort) ? lowerHost : lowerHost + ":" + port;
    }
}
