package com.klischa.llmnotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillManagerPromptTest {

    private fun skill(id: String, slug: String, enabled: Boolean) = AgentSkill(
        id = id,
        name = id,
        slug = slug,
        description = "test skill",
        instructions = "instructions for $slug",
        enabled = enabled
    )

    @Test
    fun `default keeps automatic enabled skills for existing callers`() {
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(skill("file", "file-organizer", enabled = true)),
            userPrompt = "hello"
        )

        assertEquals(listOf("file"), result.activeSkills.map { it.id })
        assertTrue(result.systemBlock.contains("/file-organizer"))
    }

    @Test
    fun `disabled automatic skills leave ordinary prompt clean`() {
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(skill("file", "file-organizer", enabled = true)),
            userPrompt = "hello",
            includeEnabledSkills = false
        )

        assertEquals("", result.systemBlock)
        assertEquals("hello", result.cleanedPrompt)
        assertTrue(result.activeSkills.isEmpty())
    }

    @Test
    fun `explicit slug still works when automatic skills are disabled`() {
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(
                skill("file", "file-organizer", enabled = false),
                skill("other", "other-skill", enabled = true)
            ),
            userPrompt = "/file-organizer sort downloads",
            includeEnabledSkills = false
        )

        assertEquals("sort downloads", result.cleanedPrompt)
        assertEquals(listOf("file"), result.activeSkills.map { it.id })
        assertTrue(result.systemBlock.contains("/file-organizer"))
        assertTrue(!result.systemBlock.contains("/other-skill"))
    }

    @Test
    fun `unknown explicit slug leaves prompt untouched and automatic skills disabled`() {
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(skill("file", "file-organizer", enabled = true)),
            userPrompt = "/missing keep this",
            includeEnabledSkills = false
        )
        assertEquals("/missing keep this", result.cleanedPrompt)
        assertTrue(result.systemBlock.isEmpty())
        assertTrue(result.activeSkills.isEmpty())
    }

    @Test
    fun `huge skill block is bounded and keeps explicit skill`() {
        val huge = skill("huge", "huge-skill", enabled = false).copy(
            instructions = "x".repeat(10_000)
        )
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(huge),
            userPrompt = "/huge-skill do it",
            includeEnabledSkills = false
        )
        assertTrue(result.systemBlock.length <= 10_050)
        assertTrue(result.systemBlock.contains("сокращён") || result.systemBlock.contains("huge-skill"))
        assertEquals("do it", result.cleanedPrompt)
    }
}
