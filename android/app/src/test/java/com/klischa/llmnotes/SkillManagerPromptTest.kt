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
            userPrompt = "hello",
            isLocalCompact = true
        )

        assertEquals(listOf("file"), result.activeSkills.map { it.id })
        assertTrue(result.systemBlock.contains("/file-organizer"))
    }

    @Test
    fun `disabled automatic skills leave ordinary local prompt clean`() {
        val result = SkillManager.resolveSkillsForPrompt(
            allSkills = listOf(skill("file", "file-organizer", enabled = true)),
            userPrompt = "hello",
            isLocalCompact = true,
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
            isLocalCompact = true,
            includeEnabledSkills = false
        )

        assertEquals("sort downloads", result.cleanedPrompt)
        assertEquals(listOf("file"), result.activeSkills.map { it.id })
        assertTrue(result.systemBlock.contains("/file-organizer"))
        assertTrue(!result.systemBlock.contains("/other-skill"))
    }
}
