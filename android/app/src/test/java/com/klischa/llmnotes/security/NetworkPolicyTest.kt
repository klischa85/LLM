package com.klischa.llmnotes.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPolicyTest {

    @Test
    fun blocksLoopbackPrivateLinkLocalAndReservedHosts() {
        val blocked = listOf(
            "localhost",
            "LOCALHOST.",
            "api.localhost",
            "printer.local",
            "service.internal",
            "127.0.0.1",
            "127.1",
            "2130706433",
            "0.0.0.0",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.10",
            "169.254.169.254",
            "100.64.0.1",
            "198.18.0.1",
            "224.0.0.1",
            "240.0.0.1",
            "[::1]",
            "::1",
            "::",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.0.1",
            "",
            null
        )
        for (host in blocked) {
            assertTrue("expected blocked host: $host", NetworkPolicy.isBlockedHost(host))
        }
    }

    @Test
    fun allowsPublicDnsHostsAndPublicIpLiterals() {
        val allowed = listOf(
            "example.com",
            "chat.deepseek.com",
            "raw.githubusercontent.com",
            "8.8.8.8",
            "1.1.1.1",
            "2606:4700:4700::1111"
        )
        for (host in allowed) {
            assertFalse("unexpected blocked host: $host", NetworkPolicy.isBlockedHost(host))
        }
    }

    @Test
    fun rejectsLocalHttpAndCredentialUrls() {
        assertTrue(NetworkPolicy.isPublicHttpUrl("https://example.com/page"))
        assertTrue(NetworkPolicy.isPublicHttpUrl("http://example.com/page"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("http://127.0.0.1:8080/"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("http://localhost:8080/"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("http://192.168.1.5/"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("http://[::1]:8080/"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("https://user:pass@example.com/"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("javascript:alert(1)"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("file:///etc/passwd"))
        assertFalse(NetworkPolicy.isPublicHttpUrl("https://[::ffff:127.0.0.1]/"))

        assertTrue(NetworkPolicy.isHttpsPublicUrl("https://raw.githubusercontent.com/a/b/SKILL.md"))
        assertFalse(NetworkPolicy.isHttpsPublicUrl("http://raw.githubusercontent.com/a/b/SKILL.md"))
        assertFalse(NetworkPolicy.isHttpsPublicUrl("https://127.0.0.1/SKILL.md"))
        assertFalse(NetworkPolicy.isHttpsPublicUrl("https://localhost/SKILL.md"))
    }

    @Test
    fun resolvesLiteralAddressesWithoutNetworkAccess() {
        assertFalse(NetworkPolicy.resolvesToPublicAddress("127.0.0.1"))
        assertFalse(NetworkPolicy.resolvesToPublicAddress("localhost"))
        assertTrue(NetworkPolicy.resolvesToPublicAddress("8.8.8.8"))
    }
}
