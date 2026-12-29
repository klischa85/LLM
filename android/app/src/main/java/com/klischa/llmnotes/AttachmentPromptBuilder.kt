package com.klischa.llmnotes

/**
 * Собирает текстовый префикс с прикреплёнными файлами для сообщения модели.
 *
 * Для текстовых провайдеров (например, веб-чата DeepSeek) изображения не
 * отправляются как vision-вложения, но пользователь получает явное уведомление
 * вместо молчаливой потери файла.
 */
object AttachmentPromptBuilder {
    fun build(attached: List<AttachedDoc>, supportsVision: Boolean): String {
        if (attached.isEmpty()) return ""
        val sb = StringBuilder()
        for (doc in attached) {
            val sizeLabel = UniversalFileParser.formatSize(doc.sizeBytes)
            if (doc.category == AttachmentCategory.IMAGE && !supportsVision) {
                sb.append(
                    "[Прикреплённое изображение: ${doc.name} ($sizeLabel, ${doc.mimeType})]. " +
                        "Этот текстовый канал не передаёт изображения; используйте облачного провайдера с поддержкой Vision.\n\n"
                )
                continue
            }
            if (doc.category == AttachmentCategory.TEXT) {
                val ext = doc.name.substringAfterLast('.', "").lowercase()
                sb.append("[Прикреплённый файл: ${doc.name} ($sizeLabel)]:\n```$ext\n${doc.content}\n```\n\n")
            } else {
                sb.append("[Прикреплённый файл: ${doc.name} ($sizeLabel, ${doc.mimeType})]:\n${doc.content}\n\n")
            }
        }
        return sb.toString()
    }
}
