package com.klischa.llmnotes.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionGateDangerousCommandTest {

    @Test
    fun destructiveAndObfuscatedCommandsAlwaysRequireConfirmation() {
        val dangerous = listOf(
            "rm -fr /",
            "sudo rm --recursive /sdcard",
            "rm -r /*",
            "rm -rf ~",
            "rm -rf \$HOME",
            "echo x; rm -rf /storage/emulated/0",
            "`/bin/mkfs.ext4` /dev/block/x",
            "dd if=/dev/zero of=/dev/sda",
            "format.com c:",
            // Regression cases from the security audit: shell-equivalent bypasses.
            "rm -rf /sdcard/../../..",
            "rm\${IFS}-rf\${IFS}/",
            "r\\m -rf /",
            "find /sdcard -delete",
            "\$(echo /)",
            "python3 -c \"import shutil; shutil.rmtree('/')\"",
            "sh -c 'rm -rf /'",
            "echo / | xargs rm -rf",
            "env rm -rf /",
            "rm -rf ./build",
            "rm file.txt"
        )
        for (command in dangerous) {
            assertTrue("expected confirmation for: $command", PermissionGate.isDangerousTermuxCommand(command))
        }
    }

    @Test
    fun onlySimpleReadOnlyCommandsAreAutoSafe() {
        val safe = listOf(
            "echo hello",
            "ls -la /sdcard/Download",
            "pwd",
            "cat /sdcard/Download/notes.txt",
            "grep TODO /sdcard/Download/notes.txt",
            "uname -a",
            ""
        )
        for (command in safe) {
            assertFalse("unexpected confirmation for: $command", PermissionGate.isDangerousTermuxCommand(command))
        }
    }
}
