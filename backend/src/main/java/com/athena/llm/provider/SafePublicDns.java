package com.athena.llm.provider;

import com.athena.config.properties.LlmProperties;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import okhttp3.Dns;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 建连期 DNS 解析 SSRF 护栏：拦截回环、私网、链路本地/云元数据、未指定与多播 IP，消除 DNS Rebinding。
 */
@Component
public class SafePublicDns implements Dns {

    private final boolean allowPrivateEndpoints;
    private final Set<String> allowedPrivateHosts;
    private final Dns delegate;

    @Autowired
    public SafePublicDns(LlmProperties properties) {
        this(
                properties != null && properties.allowPrivateEndpoints(),
                properties != null ? properties.allowedPrivateHosts() : List.of(),
                Dns.SYSTEM);
    }

    SafePublicDns(boolean allowPrivateEndpoints, List<String> allowedPrivateHosts, Dns delegate) {
        this.allowPrivateEndpoints = allowPrivateEndpoints;
        Set<String> normalized = new LinkedHashSet<>();
        if (allowedPrivateHosts != null) {
            for (String host : allowedPrivateHosts) {
                if (host != null && !host.isBlank()) {
                    normalized.add(normalizeHost(host));
                }
            }
        }
        this.allowedPrivateHosts = Set.copyOf(normalized);
        this.delegate = delegate != null ? delegate : Dns.SYSTEM;
    }

    public static SafePublicDns forTestingAllowLocalhost() {
        return new SafePublicDns(false, List.of("127.0.0.1", "localhost", "::1"), Dns.SYSTEM);
    }

    public boolean isPrivateHostAllowed(String host) {
        if (allowPrivateEndpoints) {
            return true;
        }
        return isExplicitlyWhitelistedHost(host);
    }

    public boolean isExplicitlyWhitelistedHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        return allowedPrivateHosts.contains(normalizeHost(host));
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        List<InetAddress> addresses = delegate.lookup(hostname);
        if (isPrivateHostAllowed(hostname)) {
            return addresses;
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new UnknownHostException("Blocked non-public address for host: " + hostname);
            }
        }
        return addresses;
    }

    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address) {
            return isBlockedIpv4(raw);
        }
        if (address instanceof Inet6Address) {
            return isBlockedIpv6(raw);
        }
        return false;
    }

    private static boolean isBlockedIpv4(byte[] raw) {
        int b0 = raw[0] & 0xFF;
        int b1 = raw[1] & 0xFF;
        // 0.0.0.0/8, 100.64.0.0/10 (CGNAT), 169.254.0.0/16 (link-local/metadata), 240.0.0.0/4
        if (b0 == 0 || b0 >= 240) {
            return true;
        }
        if (b0 == 100 && (b1 >= 64 && b1 <= 127)) {
            return true;
        }
        return b0 == 169 && b1 == 254;
    }

    private static boolean isBlockedIpv6(byte[] raw) {
        int b0 = raw[0] & 0xFF;
        // fc00::/7 (Unique Local Address)
        if ((b0 & 0xFE) == 0xFC) {
            return true;
        }
        // IPv4-mapped IPv6 ::ffff:0:0/96
        if (isIpv4MappedIpv6(raw)) {
            byte[] ipv4 = new byte[] {raw[12], raw[13], raw[14], raw[15]};
            try {
                return isBlockedAddress(InetAddress.getByAddress(ipv4));
            } catch (UnknownHostException ignored) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIpv4MappedIpv6(byte[] raw) {
        if (raw.length != 16) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (raw[i] != 0) {
                return false;
            }
        }
        return (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
    }

    private static String normalizeHost(String host) {
        String trimmed = host.trim().toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }
}
