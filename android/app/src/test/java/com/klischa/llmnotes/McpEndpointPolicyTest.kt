package com.klischa.llmnotes

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEndpointPolicyTest {

    @Test
    fun acceptsHttpsAndExactLoopbackHttpOnly() {
        assertTrue(McpManager.isValidHttpEndpoint("https://mcp.example.com/mcp"))
        assertTrue(McpManager.isValidHttpEndpoint("https://mcp.example.com:8443/sse"))
        assertTrue(McpManager.isValidHttpEndpoint("http://localhost:8080/mcp"))
        assertTrue(McpManager.isValidHttpEndpoint("http://127.0.0.1:3000"))
        assertFalse(McpManager.isValidHttpEndpoint("http://[::1]:3000/mcp"))
    }

    @Test
    fun rejectsLookalikeHostsCleartextRemoteAndMalformedUrls() {
        val invalid = listOf(
            "http://127.0.0.1.evil.example/mcp",
            "http://localhost.evil.example/mcp",
            "http://localhost@evil.example/mcp",
            "http://127.0.0.1@evil.example/mcp",
            "http://192.168.1.10:8080/mcp",
            "http://10.0.0.5/mcp",
            "http://mcp.example.com/mcp",
            "ftp://mcp.example.com/mcp",
            "file:///etc/passwd",
            "//mcp.example.com/mcp",
            "https://user:pass@mcp.example.com/mcp",
            "not a url",
            ""
        )
        for (endpoint in invalid) {
            assertFalse("expected invalid endpoint: $endpoint", McpManager.isValidHttpEndpoint(endpoint))
        }
    }
}
