package com.klischa.llmnotes.web

import com.klischa.llmnotes.AgentSkill
import com.klischa.llmnotes.TermuxStatus
import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.browser.BrowserSearchEngine
import com.klischa.llmnotes.ui.DEEPSEEK_HIDDEN_HOST_ALPHA
import com.klischa.llmnotes.ui.buildDeepSeekSystemPrefix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekWebLogicTest {

    @Test
    fun decodesEvaluateJavascriptStringResultsWithoutManglingContent() {
        val raw = "\"{\\\"t\\\":\\\"line\\\\nquote \\\\\\\" and \\\\\\\\ backslash\\\\u0442\\\",\\\"len\\\":12,\\\"gen\\\":true}\""
        val probe = DeepSeekWebLogic.parseWaitProbe(raw)
        assertEquals("line\nquote \" and \\ backslashт", probe?.text)
        assertEquals(12, probe?.bodyLen)
        assertEquals(true, probe?.generating)

        assertNull(DeepSeekWebLogic.decodeEvaluatedString("null"))
        assertNull(DeepSeekWebLogic.decodeEvaluatedString(null))
        assertEquals("true", DeepSeekWebLogic.decodeEvaluatedString("true"))
    }

    @Test
    fun parsesSubmitStateAndHandlesBrokenPayload() {
        val raw = "\"{\\\"answers\\\":4,\\\"busy\\\":false,\\\"draftLen\\\":0,\\\"lastLen\\\":120,\\\"sendReady\\\":true,\\\"url\\\":\\\"https://chat.deepseek.com/a/chat/s/1\\\",\\\"textLen\\\":900}\""
        val state = DeepSeekWebLogic.parseSubmitState(raw)!!
        assertEquals(4, state.answers)
        assertEquals(120, state.lastLen)
        assertEquals(0, state.draftLen)
        assertEquals("https://chat.deepseek.com/a/chat/s/1", state.url)
        assertEquals(900, state.textLen)
        assertNull(DeepSeekWebLogic.parseSubmitState("not-json"))
        assertNull(DeepSeekWebLogic.parseSubmitState(null))
    }

    @Test
    fun seedAndWaitScriptsQuoteUserTextSafely() {
        val prompt = "He said \"hi\"\nline2 \\ end"
        val seed = DeepSeekWebLogic.buildSeedPromptScript(
            "(function(){ const val = %s; return val; })()",
            prompt
        )
        assertTrue(seed.contains("He said \\\"hi\\\"\\nline2 \\\\ end"))
        assertFalse(seed.contains("%s"))

        val script = DeepSeekWebLogic.buildWaitProbeScript(
            "const BASE_RAW = __BASE__; const SENT_RAW = __SENT__;",
            baseline = "old __SENT__ \"answer\"",
            sentPrompt = "new \"question\"\n__BASE__"
        )
        assertFalse(script.contains("const BASE_RAW = __BASE__"))
        assertFalse(script.contains("const SENT_RAW = __SENT__"))
        assertTrue(script.contains("const BASE_RAW = \"old __SENT__ \\\"answer\\\"\";"))
        assertTrue(script.contains("const SENT_RAW = \"new \\\"question\\\"\\n__BASE__\";"))
    }

    @Test
    fun deliveryDetectionAcceptsAnyIndependentEvidence() {
        val before = DeepSeekSendBaseline(answersBefore = 14, lastLenBefore = 100, urlBefore = "u1")
        val base = DeepSeekSubmitState(answers = 14, busy = false, draftLen = 5, lastLen = 100, url = "u1")

        assertEquals(DeepSeekSendProgress.Pending, DeepSeekWebLogic.sendProgress(before, base, null))
        assertTrue(
            DeepSeekWebLogic.sendProgress(before, base.copy(answers = 15), null) is DeepSeekSendProgress.Delivered
        )
        assertTrue(
            DeepSeekWebLogic.sendProgress(before, base.copy(busy = true), null) is DeepSeekSendProgress.Delivered
        )
        // Virtualized message list may shrink; changed last answer length is still proof.
        assertTrue(
            DeepSeekWebLogic.sendProgress(
                before,
                base.copy(answers = 4, lastLen = 105),
                null
            ) is DeepSeekSendProgress.Delivered
        )
        assertTrue(
            DeepSeekWebLogic.sendProgress(
                before,
                base.copy(draftLen = 0, url = "u2"),
                null
            ) is DeepSeekSendProgress.Delivered
        )
        assertTrue(
            DeepSeekWebLogic.sendProgress(
                before,
                base.copy(draftLen = 0),
                DeepSeekWebLogic.DRAFT_CLEAR_GRACE_MS + 1
            ) is DeepSeekSendProgress.Delivered
        )
        assertEquals(
            DeepSeekSendProgress.Pending,
            DeepSeekWebLogic.sendProgress(
                before,
                base.copy(draftLen = 0),
                DeepSeekWebLogic.DRAFT_CLEAR_GRACE_MS
            )
        )
    }

    @Test
    fun submitFailureCodesProduceHonestReasons() {
        assertTrue(DeepSeekWebLogic.submitFailureReason("")!!.contains("не найдена"))
        assertTrue(DeepSeekWebLogic.submitFailureReason("no-input")!!.contains("Поле ввода"))
        assertTrue(DeepSeekWebLogic.submitFailureReason("disabled")!!.contains("заблокирована"))
        assertNull(DeepSeekWebLogic.submitFailureReason("click"))
        assertNull(DeepSeekWebLogic.submitFailureReason("enter"))
        assertTrue(DeepSeekWebLogic.sendFailureReason("enter", false).contains("Enter"))
        assertTrue(DeepSeekWebLogic.sendFailureReason("click", false).contains("не очистилось"))
        assertTrue(DeepSeekWebLogic.sendFailureReason("click", true).contains("VPN"))
    }

    @Test
    fun waitTrackerReturnsStableAnswerAndIgnoresBaseline() {
        val progress = mutableListOf<String>()
        val tracker = DeepSeekWaitTracker("old answer", onProgress = { progress += it })
        tracker.start(0L)
        assertNull(tracker.onProbe(DeepSeekWaitProbe("old answer", 100, false), 400L))
        // Stable text identical to baseline is never treated as a new answer.
        assertNull(tracker.onProbe(DeepSeekWaitProbe("old answer", 100, false), 5_000L))
        assertNull(tracker.onProbe(DeepSeekWaitProbe("new answer", 100, false), 5_400L))
        // Still generating: wait past normal stability, but not past hard stability.
        assertNull(tracker.onProbe(DeepSeekWaitProbe("new answer", 100, true), 8_000L))
        assertEquals("new answer", tracker.onProbe(DeepSeekWaitProbe("new answer", 100, true), 11_400L))
        assertEquals(listOf("new answer"), progress)
    }

    @Test
    fun waitTrackerHardStabilityExitsEvenWhenStopIndicatorSticks() {
        val tracker = DeepSeekWaitTracker("", onProgress = {})
        tracker.start(0L)
        assertNull(tracker.onProbe(DeepSeekWaitProbe("answer", 50, true), 400L))
        assertNull(tracker.onProbe(DeepSeekWaitProbe("answer", 50, true), 3_000L))
        assertEquals("answer", tracker.onProbe(DeepSeekWaitProbe("answer", 50, true), 6_500L))
    }

    @Test
    fun waitTrackerAcceptsBodyGrowthFallbackAndReturnsTailOnTimeout() {
        val tracker = DeepSeekWaitTracker("", onProgress = {})
        tracker.start(0L)
        assertNull(tracker.onProbe(DeepSeekWaitProbe("", 100, false), 400L))
        // body grew by >120 but selectors returned empty; empty text cannot be accepted yet.
        assertNull(tracker.onProbe(DeepSeekWaitProbe("", 400, false), 3_000L))
        assertNull(tracker.onProbe(DeepSeekWaitProbe("fallback answer", 400, false), 3_400L))
        assertEquals("fallback answer", tracker.onProbe(DeepSeekWaitProbe("fallback answer", 400, false), 12_000L))

        val silent = DeepSeekWaitTracker("baseline", onProgress = {})
        silent.start(0L)
        assertNull(silent.onProbe(DeepSeekWaitProbe("partial", 50, false), 400L))
        assertEquals("partial", silent.timeoutTail())
    }

    @Test
    fun waitTrackerTimeoutWithoutNewTextReturnsNull() {
        val tracker = DeepSeekWaitTracker("baseline", onProgress = {})
        tracker.start(0L)
        assertNull(tracker.onProbe(DeepSeekWaitProbe("baseline", 100, false), 400L))
        assertNull(tracker.timeoutTail())
    }

    @Test
    fun constantsMatchHistoricalTimeoutsAndHiddenHostRendering() {
        assertEquals(180_000L, DeepSeekWebController.TIMEOUT_MS)
        assertEquals(2_500L, DeepSeekWebController.STABLE_MS)
        assertEquals(6_000L, DeepSeekWebController.HARD_STABLE_MS)
        assertEquals(60_000L, DeepSeekWebLogic.SEND_TIMEOUT_MS)
        assertTrue(DeepSeekWebLogic.PAGE_READY_TEXT_LEN > 0)
        assertTrue(DEEPSEEK_HIDDEN_HOST_ALPHA > 0f)
        assertTrue(DEEPSEEK_HIDDEN_HOST_ALPHA <= 0.02f)
    }

    @Test
    fun systemPrefixAlwaysIncludesAgentInstructionsEvenWithoutSkills() {
        val skill = AgentSkill(
            id = "s1",
            name = "Skill",
            slug = "skill-one",
            description = "desc",
            instructions = "do things",
            enabled = true
        )
        val prefix = buildDeepSeekSystemPrefix(
            skillsEnabled = false,
            skills = listOf(skill),
            userPrompt = "hello",
            termuxStatus = TermuxStatus(false, false),
            searchEngine = BrowserSearchEngine.DUCKDUCKGO,
            executionMode = AgentExecutionMode.BUILD
        )
        assertTrue(prefix.contains("<tool_call>"))
        assertTrue(prefix.contains("read_file"))
        assertFalse(prefix.contains("/skill-one"))

        val withSkills = buildDeepSeekSystemPrefix(
            skillsEnabled = true,
            skills = listOf(skill),
            userPrompt = "hello",
            termuxStatus = TermuxStatus(false, false),
            searchEngine = BrowserSearchEngine.DUCKDUCKGO,
            executionMode = AgentExecutionMode.BUILD
        )
        assertTrue(withSkills.contains("/skill-one"))
        assertTrue(withSkills.contains("read_file"))

        val plan = buildDeepSeekSystemPrefix(
            skillsEnabled = false,
            skills = emptyList(),
            userPrompt = "hello",
            termuxStatus = TermuxStatus(false, false),
            searchEngine = BrowserSearchEngine.DUCKDUCKGO,
            executionMode = AgentExecutionMode.PLAN
        )
        assertFalse(plan.contains("<tool_call>"))
        assertTrue(plan.isNotBlank())
    }

    @Test
    fun internalHostAllowlistRejectsLookalikeSuffixesAndMissingHost() {
        assertTrue(DeepSeekWebLogic.isInternalHost("chat.deepseek.com"))
        assertTrue(DeepSeekWebLogic.isInternalHost("API.DEEPSEEK.COM."))
        assertTrue(DeepSeekWebLogic.isInternalHost("google.com"))
        assertTrue(DeepSeekWebLogic.isInternalHost("accounts.google.com"))
        assertTrue(DeepSeekWebLogic.isInternalHost("fonts.gstatic.com"))
        assertTrue(DeepSeekWebLogic.isInternalHost("challenges.cloudflare.com"))
        assertTrue(DeepSeekWebLogic.isInternalHost("abc.token.awswaf.com"))

        assertFalse(DeepSeekWebLogic.isInternalHost("evilgoogle.com"))
        assertFalse(DeepSeekWebLogic.isInternalHost("evilgstatic.com"))
        assertFalse(DeepSeekWebLogic.isInternalHost("evilcloudflare.com"))
        assertFalse(DeepSeekWebLogic.isInternalHost("evilawswaf.com"))
        assertFalse(DeepSeekWebLogic.isInternalHost("chat.deepseek.com.evil.example"))
        assertFalse(DeepSeekWebLogic.isInternalHost("deepseek.com.evil.example"))
        assertFalse(DeepSeekWebLogic.isInternalHost("localhost"))
        assertFalse(DeepSeekWebLogic.isInternalHost(null))
        assertFalse(DeepSeekWebLogic.isInternalHost(""))
    }

    @Test
    fun boundedSkillReadNeverConsumesMoreThanLimit() {
        val huge = ByteArray(100_000) { 'a'.code.toByte() }
        val limited = com.klischa.llmnotes.SkillManager.readBoundedBytes(
            java.io.ByteArrayInputStream(huge),
            1_024
        )
        assertEquals(1_024, limited.size)

        val small = "hello".toByteArray()
        val all = com.klischa.llmnotes.SkillManager.readBoundedBytes(
            java.io.ByteArrayInputStream(small),
            1_024
        )
        assertEquals("hello", String(all, Charsets.UTF_8))
    }

    @Test
    fun defaultSafeToolsExistInToolRegistryAndExcludeWriteOrTermux() {
        val all = com.klischa.llmnotes.agent.ToolRegistry.all.map { it.name }.toSet()
        assertTrue(all.containsAll(DeepSeekWebController.ALL_TOOLS))
        assertTrue(all.containsAll(DeepSeekWebController.DEFAULT_SAFE_TOOLS))
        assertTrue(DeepSeekWebController.DEFAULT_SAFE_TOOLS.none { it.contains("write") || it.contains("delete") || it.contains("termux") })
    }
}
