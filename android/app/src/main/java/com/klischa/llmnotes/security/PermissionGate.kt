package com.klischa.llmnotes.security

import java.io.File
import java.security.MessageDigest

/**
 * Память разрешений одного ViewModel. Session grant привязан к точному JSON
 * вызова, folder grant — к инструменту и канонической папке конкретного чата.
 * Опасные операции не должны попадать в эти наборы: eligible проверяет вызывающий
 * [com.klischa.llmnotes.AgentTools.buildApprovalPrompt].
 */
class PermissionGate {
    private data class SessionKey(val chatId: String, val tool: String, val argsHash: String)
    private data class FolderKey(val chatId: String, val tool: String, val folder: String)

    private val sessionGrants = mutableSetOf<SessionKey>()
    private val folderGrants = mutableSetOf<FolderKey>()

    @Synchronized
    fun isAllowed(chatId: String, tool: String, argsJson: String, folderPath: String): Boolean {
        if (chatId.isBlank() || tool.isBlank()) return false
        val sessionKey = SessionKey(chatId, tool, fingerprint(argsJson))
        if (sessionKey in sessionGrants) return true
        if (folderPath.isBlank()) return false
        val candidate = canonicalFolder(folderPath)
        return folderGrants.any { grant ->
            grant.chatId == chatId && grant.tool == tool &&
                (candidate == grant.folder ||
                    candidate.startsWith(grant.folder.trimEnd(File.separatorChar) + File.separator))
        }
    }

    @Synchronized
    fun grantSession(chatId: String, tool: String, argsJson: String) {
        if (chatId.isBlank() || tool.isBlank()) return
        sessionGrants += SessionKey(chatId, tool, fingerprint(argsJson))
    }

    @Synchronized
    fun grantFolder(chatId: String, tool: String, folderPath: String) {
        if (chatId.isBlank() || tool.isBlank() || folderPath.isBlank()) return
        folderGrants += FolderKey(chatId, tool, canonicalFolder(folderPath))
    }

    @Synchronized
    fun clearChat(chatId: String) {
        sessionGrants.removeAll { it.chatId == chatId }
        folderGrants.removeAll { it.chatId == chatId }
    }

    @Synchronized
    fun clear() {
        sessionGrants.clear()
        folderGrants.clear()
    }

    private fun canonicalFolder(value: String): String {
        return try {
            File(value).canonicalPath
        } catch (_: Exception) {
            value
        }
    }

    private fun fingerprint(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        private val DD_REGEX = Regex(
            "(^|[\\s;&|])(?:[^\\s;&|]*/)?dd(?:\\s|$)",
            RegexOption.IGNORE_CASE
        )
        private val MKFS_REGEX = Regex(
            "(^|[\\s;&|])(?:[^\\s;&|]*/)?mkfs(?:\\.[a-z0-9]+)?(?:\\s|$)",
            RegexOption.IGNORE_CASE
        )
        private val FORMAT_REGEX = Regex(
            "(^|[\\s;&|])(?:[^\\s;&|]*/)?format(?:\\.com)?(?:\\s|$)",
            RegexOption.IGNORE_CASE
        )
        private val RM_REGEX = Regex(
            "(^|[\\s;&|])(?:[^\\s;&|]*/)?rm\\s+([^;&|\\r\\n]*)",
            RegexOption.IGNORE_CASE
        )
        private val ROOT_TARGET_REGEX = Regex(
            "^(?:/{1,2}|/\\*|/sdcard/?|/sdcard/\\*|/storage/emulated/0/?|/storage/emulated/0/\\*|/\\*|~/?|~/\\*|\\.|\\.\\.|\\*)$",
            RegexOption.IGNORE_CASE
        )

        /** Консервативный blacklist: опасную команду нельзя скрыть session/folder grant. */
        fun isDangerousTermuxCommand(command: String): Boolean {
            if (command.isBlank()) return false
            // Кавычки и обратные кавычки не должны позволять обойти проверку корневого rm.
            val normalized = command.lowercase()
                .replace("\"", "")
                .replace("'", "")
                .replace("`", "")
                .replace("${'$'}{home}", "~")
                .replace("${'$'}home", "~")
            if (DD_REGEX.containsMatchIn(normalized) ||
                MKFS_REGEX.containsMatchIn(normalized) ||
                FORMAT_REGEX.containsMatchIn(normalized)
            ) {
                return true
            }

            for (match in RM_REGEX.findAll(normalized)) {
                val args = match.groupValues[2]
                val tokens = args.split(Regex("\\s+")).filter { it.isNotBlank() }
                val recursive = tokens.any { token ->
                    val option = token.lowercase()
                    option == "--recursive" || option.startsWith("--recursive=") ||
                        (option.startsWith("-") && !option.startsWith("--") &&
                            option.drop(1).any { it == 'r' })
                }
                if (recursive && tokens.any { ROOT_TARGET_REGEX.matches(it) }) return true
            }
            return false
        }
    }
}
