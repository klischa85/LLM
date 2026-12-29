package com.klischa.llmnotes.security

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionGateTest {

    @Test
    fun sessionGrantIsBoundToChatToolAndExactArguments() {
        val gate = PermissionGate()
        gate.grantSession("chat", "write_file", "{\"path\":\"a\"}")

        assertTrue(gate.isAllowed("chat", "write_file", "{\"path\":\"a\"}", ""))
        assertFalse(gate.isAllowed("chat", "write_file", "{\"path\":\"b\"}", ""))
        assertFalse(gate.isAllowed("other", "write_file", "{\"path\":\"a\"}", ""))
        assertFalse(gate.isAllowed("chat", "read_file", "{\"path\":\"a\"}", ""))
    }

    @Test
    fun folderGrantUsesCanonicalPathAndCanBeCleared() {
        val root = Files.createTempDirectory("llm-permission-gate").toFile()
        try {
            val nested = File(root, "nested").apply { mkdir() }
            val gate = PermissionGate()
            gate.grantFolder("chat", "write_file", root.absolutePath)

            assertTrue(gate.isAllowed("chat", "write_file", "{}", nested.absolutePath))
            assertFalse(
                gate.isAllowed("chat", "write_file", "{}", File(root, "../outside").absolutePath)
            )

            gate.clearChat("chat")
            assertFalse(gate.isAllowed("chat", "write_file", "{}", nested.absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun dangerousTermuxCommandsRemainBlocked() {
        assertTrue(PermissionGate.isDangerousTermuxCommand("rm -rf /"))
        assertTrue(PermissionGate.isDangerousTermuxCommand("rm -rf /sdcard/*"))
        assertTrue(PermissionGate.isDangerousTermuxCommand("dd if=/dev/zero of=/dev/sda"))
        assertTrue(PermissionGate.isDangerousTermuxCommand("rm -rf /tmp/notes"))
        assertTrue(PermissionGate.isDangerousTermuxCommand("rm\${IFS}-rf\${IFS}/"))
        assertFalse(PermissionGate.isDangerousTermuxCommand("ls -la /tmp/notes"))
        assertFalse(PermissionGate.isDangerousTermuxCommand("echo hello"))
    }
}
