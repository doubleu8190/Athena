package com.athena.llm.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import okhttp3.Dns;
import org.junit.jupiter.api.Test;

class SafePublicDnsTest {

    @Test
    void isBlockedAddress_blocksNonPublicAndIpv4MappedRanges() throws Exception {
        assertTrue(SafePublicDns.isBlockedAddress(null));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("0.0.0.0")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("0.10.20.30")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("127.0.0.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("10.0.0.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("172.16.0.5")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("192.168.1.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("100.127.255.254")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("169.254.169.254")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("224.0.0.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("240.0.0.1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("::1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("fc00::1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("fd12:3456::1")));
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByName("fe80::1")));
        // IPv4-mapped IPv6
        byte[] mappedLoopback = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1};
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByAddress(mappedLoopback)));
        byte[] mappedMeta = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 169, (byte) 254, (byte) 169, (byte) 254};
        assertTrue(SafePublicDns.isBlockedAddress(InetAddress.getByAddress(mappedMeta)));
    }

    @Test
    void isBlockedAddress_allowsPublicAddresses() throws Exception {
        assertFalse(SafePublicDns.isBlockedAddress(InetAddress.getByName("8.8.8.8")));
        assertFalse(SafePublicDns.isBlockedAddress(InetAddress.getByName("1.1.1.1")));
        assertFalse(SafePublicDns.isBlockedAddress(InetAddress.getByName("100.63.255.255")));
        assertFalse(SafePublicDns.isBlockedAddress(InetAddress.getByName("100.128.0.0")));
        assertFalse(SafePublicDns.isBlockedAddress(InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")));
    }

    @Test
    void lookup_blocksPrivateAddressWhenNotWhitelisted() throws Exception {
        Dns delegate = hostname -> List.of(InetAddress.getByName("10.0.0.2"));
        SafePublicDns dns = new SafePublicDns(false, List.of(), delegate);
        assertThrows(UnknownHostException.class, () -> dns.lookup("internal.service"));
    }

    @Test
    void lookup_allowsWhitelistedHostAndGlobalAllowFlag() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        Dns delegate = hostname -> List.of(loopback);

        SafePublicDns whitelisted = new SafePublicDns(false, List.of("local.test"), delegate);
        assertEquals(List.of(loopback), whitelisted.lookup("LOCAL.TEST"));
        assertTrue(whitelisted.isExplicitlyWhitelistedHost("local.test"));
        assertFalse(whitelisted.isExplicitlyWhitelistedHost("other.test"));

        SafePublicDns permissive = new SafePublicDns(true, List.of(), delegate);
        assertEquals(List.of(loopback), permissive.lookup("any.internal"));
    }

    @Test
    void forTestingAllowLocalhost_allowsLoopbackOnly() throws Exception {
        SafePublicDns dns = SafePublicDns.forTestingAllowLocalhost();
        assertTrue(dns.isExplicitlyWhitelistedHost("127.0.0.1"));
        assertTrue(dns.isExplicitlyWhitelistedHost("localhost"));
        assertTrue(dns.isExplicitlyWhitelistedHost("::1"));
        assertFalse(dns.isExplicitlyWhitelistedHost("192.168.1.1"));
        assertFalse(dns.lookup("127.0.0.1").isEmpty());
    }
}
