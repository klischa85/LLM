package com.klischa.llmnotes

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetModelLabelTest {

    @Test
    fun widgetLabelNeverShowsLegacyLocalLabelsInCloudUi() {
        assertEquals("Провайдер не выбран", resolveWidgetModelLabel("LOCAL_GGUF", "Qwen GGUF"))
        assertEquals("Провайдер не выбран", resolveWidgetModelLabel("local_gguf", "Qwen GGUF"))
        assertEquals("Провайдер не выбран", resolveWidgetModelLabel("OPENROUTER", "Офлайн GGUF"))
        assertEquals("Провайдер не выбран", resolveWidgetModelLabel("OPENROUTER", ""))
        assertEquals("Провайдер не выбран", resolveWidgetModelLabel("OPENROUTER", null))
        assertEquals("DeepSeek Web", resolveWidgetModelLabel("DEEPSEEK_WEB", "DeepSeek Web"))
        assertEquals("gemini-2.5-flash", resolveWidgetModelLabel("GEMINI", "gemini-2.5-flash"))
        assertEquals("gpt-4o", resolveWidgetModelLabel("GEMINI", "gpt-4o"))
    }
}
