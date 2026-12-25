package com.klischa.llmnotes.agent

/** User-visible execution modes. PLAN never executes tools; BUILD uses the normal tool policy. */
enum class AgentExecutionMode {
    PLAN,
    BUILD
}
