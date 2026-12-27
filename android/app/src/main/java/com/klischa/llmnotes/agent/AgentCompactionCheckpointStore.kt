package com.klischa.llmnotes.agent

import android.content.Context
import com.klischa.llmnotes.api.ApiChatMessage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest

/**
 * App-private persistence for the compacted model history of one chat.
 *
 * Chat messages remain the user-visible source of truth. This checkpoint is only
 * a model-context optimization: it is loaded when the last visible message is
 * the assistant message that produced it, and is ignored after a rollback or any
 * other change to the visible transcript.
 */
class AgentCompactionCheckpointStore(context: Context) {
    private val directory = File(context.filesDir, "agent-compaction")

    /** Returns the checkpoint only when it belongs to the latest visible message. */
    fun load(chatId: String, sourceMessageId: String): List<ApiChatMessage>? {
        if (chatId.isBlank() || sourceMessageId.isBlank()) return null
        val file = fileFor(chatId)
        if (!file.isFile) return null
        return try {
            val root = JSONObject(file.readText())
            if (root.optString("sourceMessageId") != sourceMessageId) return null
            val array = root.optJSONArray("history") ?: return null
            val history = ArrayList<ApiChatMessage>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val role = item.optString("role")
                val content = item.optString("content")
                if (role.isBlank()) return null
                val images = ArrayList<String>(item.optJSONArray("images")?.length() ?: 0)
                val imageArray = item.optJSONArray("images")
                if (imageArray != null) {
                    for (imageIndex in 0 until imageArray.length()) {
                        imageArray.optString(imageIndex).takeIf { it.isNotBlank() }?.let(images::add)
                    }
                }
                history.add(ApiChatMessage(role = role, content = content, imageDataUrls = images))
            }
            if (history.isEmpty()) null else history
        } catch (_: Exception) {
            null
        }
    }

    /** Saves a new checkpoint and invalidates the previous source message atomically enough for this use case. */
    fun save(chatId: String, sourceMessageId: String, history: List<ApiChatMessage>): Boolean {
        if (chatId.isBlank() || sourceMessageId.isBlank() || history.isEmpty()) return false
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) return false
            val root = JSONObject()
            root.put("sourceMessageId", sourceMessageId)
            val array = JSONArray()
            for (message in history) {
                val item = JSONObject()
                item.put("role", message.role)
                item.put("content", message.content)
                val images = JSONArray()
                for (image in message.imageDataUrls) images.put(image)
                item.put("images", images)
                array.put(item)
            }
            root.put("history", array)

            val file = fileFor(chatId)
            val temporary = File(directory, file.name + ".tmp")
            temporary.writeText(root.toString())
            if (!temporary.renameTo(file)) {
                // Some Android filesystems do not replace an existing file with
                // renameTo. A direct write is a safe fallback for this small,
                // app-private checkpoint; readers validate the source ID.
                file.writeText(root.toString())
                temporary.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Called when the visible transcript is rolled back or otherwise replaced. */
    fun clear(chatId: String) {
        if (chatId.isBlank()) return
        fileFor(chatId).delete()
        File(directory, fileFor(chatId).name + ".tmp").delete()
    }

    private fun fileFor(chatId: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(chatId.toByteArray(Charsets.UTF_8))
        val name = BigInteger(1, digest).toString(16).padStart(64, '0')
        return File(directory, "$name.json")
    }
}
