package com.klischa.llmnotes.security

import java.io.File
import java.security.MessageDigest
import java.util.Locale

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
        /**
         * В AUTO без подтверждения допускаются только простые read-only команды
         * из этого allowlist. Всё остальное (rm, find -delete, sh -c, python -c,
         * любые пайпы, подстановки, перенаправления, обфускация через ${IFS},
         * обратные слеши, кавычки и т.п.) требует подтверждения — fail-closed.
         */
        private val SAFE_AUTO_COMMANDS = setOf(
            "echo", "printf", "ls", "pwd", "cat", "head", "tail", "wc",
            "grep", "egrep", "fgrep", "uname", "date", "whoami", "id",
            "df", "du", "ps", "true", "false", "stat", "file", "which",
            "uptime", "free", "getprop", "printenv"
        )

        /** Символы shell-контроля/подстановки/кавычек: команда с ними не считается простой. */
        private val SHELL_META_OR_QUOTE = Regex("""[;&|`$<>(){}\[\]\\*?~!#'"]""")

        /**
         * Консервативный blacklist-как-allowlist: true означает «требуется подтверждение
         * каждый раз, grant не применяется». Неизвестные/составные shell-команды
         * считаются опасными, потому что их нельзя надёжно разобрать без запуска shell.
         */
        fun isDangerousTermuxCommand(command: String): Boolean {
            val trimmed = command.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.contains('\n') || trimmed.contains('\r')) return true
            if (SHELL_META_OR_QUOTE.containsMatchIn(trimmed)) return true

            val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
            val executable = tokens.firstOrNull() ?: return false
            val baseName = executable.substringAfterLast('/').lowercase(Locale.US)
            if (baseName !in SAFE_AUTO_COMMANDS) return true

            // Простые read-only команды без управляющих символов и подстановок безопасны.
            return false
        }
    }
}
