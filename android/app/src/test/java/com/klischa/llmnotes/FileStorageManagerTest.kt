package com.klischa.llmnotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class FileStorageManagerTest {

    @Test
    fun readsOnlyFilesInsideSharedStorageRoot() {
        val root = Files.createTempDirectory("llm-fs-root").toFile()
        try {
            val download = java.io.File(root, "Download").apply { mkdirs() }
            val documents = java.io.File(root, "Documents").apply { mkdirs() }
            val note = java.io.File(download, "note.txt").apply { writeText("hello") }
            val doc = java.io.File(documents, "doc.md").apply { writeText("doc") }
            val protectedDir = java.io.File(root, "Android/data/com.example.app/files").apply { mkdirs() }
            java.io.File(protectedDir, "secret.txt").apply { writeText("secret") }

            assertEquals(note.canonicalFile, FileStorageManager.resolveLocalFileInRoot(root, "/sdcard/Download/note.txt"))
            assertEquals(note.canonicalFile, FileStorageManager.resolveLocalFileInRoot(root, "Download/note.txt"))
            assertEquals(note.canonicalFile, FileStorageManager.resolveLocalFileInRoot(root, "note.txt"))
            assertEquals(doc.canonicalFile, FileStorageManager.resolveLocalFileInRoot(root, "Documents/doc.md"))
            assertEquals(
                doc.canonicalFile,
                FileStorageManager.resolveLocalFileInRoot(root, "/storage/emulated/0/Documents/doc.md")
            )

            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/sdcard/../../outside.txt"))
            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/data/data/com.klischa.llmnotes/databases/llm_chats.db"))
            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/proc/self/environ"))
            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/sdcard/Android/data/com.example.app/files/secret.txt"))
            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/storage/emulated/0/Android/obb/x/y"))
            assertNull(FileStorageManager.resolveLocalFileInRoot(root, "/system/etc/hosts"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pathPatternStillFindsUserFacingPathsButResolverRejectsInternalData() {
        val paths = FileStorageManager.extractFilePathsFromText(
            "Проверь /sdcard/Download/report.pdf и /data/data/com.klischa.llmnotes/databases/llm_chats.db"
        )
        assertTrue(paths.any { it.contains("report.pdf") })
        assertTrue(paths.any { it.contains("llm_chats.db") })
        // Паттерн лишь извлекает кандидатов; фактическое чтение приватной БД запрещено.
        assertNull(FileStorageManager.resolveLocalFile("/data/data/com.klischa.llmnotes/databases/llm_chats.db"))
    }

    @Test
    fun isWithinRootRequiresPathBoundary() {
        val root = Files.createTempDirectory("llm-root-boundary").toFile()
        try {
            val inside = java.io.File(root, "Download/a.txt").apply {
                parentFile?.mkdirs()
                writeText("x")
            }
            val sibling = java.io.File(root.parentFile, root.name + "-evil/a.txt").apply {
                parentFile?.mkdirs()
                writeText("x")
            }
            assertTrue(FileStorageManager.isWithinRoot(root, inside))
            assertFalse(FileStorageManager.isWithinRoot(root, sibling))
            assertFalse(FileStorageManager.isWithinRoot(root, root))
        } finally {
            root.deleteRecursively()
        }
    }
}
