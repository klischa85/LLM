package com.klischa.llmnotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentPromptBuilderTest {

    private val textDoc = AttachedDoc(
        name = "notes.txt",
        sizeBytes = 12,
        content = "hello attachment",
        category = AttachmentCategory.TEXT
    )

    private val imageDoc = AttachedDoc(
        name = "photo.jpg",
        sizeBytes = 2048,
        content = "image description",
        category = AttachmentCategory.IMAGE,
        mimeType = "image/jpeg",
        imageBase64 = "QUJD"
    )

    @Test
    fun textAttachmentsAreIncludedInWebPrompt() {
        val prompt = AttachmentPromptBuilder.build(listOf(textDoc), supportsVision = false)
        assertTrue(prompt.contains("notes.txt"))
        assertTrue(prompt.contains("hello attachment"))
    }

    @Test
    fun imagesAreExplicitlyReportedWhenChannelHasNoVision() {
        val prompt = AttachmentPromptBuilder.build(listOf(imageDoc), supportsVision = false)
        assertTrue(prompt.contains("photo.jpg"))
        assertTrue(prompt.contains("не передаёт изображения"))
        assertFalse(prompt.contains("QUJD"))
    }

    @Test
    fun cloudVisionStillReceivesImageDescriptionAndMetadata() {
        val prompt = AttachmentPromptBuilder.build(listOf(imageDoc), supportsVision = true)
        assertTrue(prompt.contains("photo.jpg"))
        assertTrue(prompt.contains("image description"))
    }

    @Test
    fun emptyAttachmentsProduceNoPrefix() {
        assertEquals("", AttachmentPromptBuilder.build(emptyList(), supportsVision = true))
    }
}
