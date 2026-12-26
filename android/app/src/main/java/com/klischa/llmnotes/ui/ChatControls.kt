@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.browser.BrowserUiState
import com.klischa.llmnotes.LLMViewModel
import com.klischa.llmnotes.SystemPromptPreset
import com.klischa.llmnotes.UiState
import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.api.LLMProviderType

@Composable
fun DeviceStatusStrip(uiState: UiState) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)
        )
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .background(
                                when {
                                    uiState.isReadyToChat -> Color(0xFF4CAF50)
                                    uiState.isLoadingModel -> Color(0xFF2196F3)
                                    else -> Color(0xFFFF9800)
                                },
                                shape = CircleShape
                            )
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = when {
                            !uiState.providerSelected -> "Провайдер не выбран"
                            uiState.isReadyToChat -> {
                                val lock = if (uiState.hasCurrentApiKey) " 🔒" else ""
                                "${uiState.providerType.displayName}$lock"
                            }
                            uiState.providerType == LLMProviderType.CUSTOM_OPENAI -> "Требуется Base URL"
                            else -> "Требуется API-ключ"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Облачный API",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = if (uiState.tokensPerSecond > 0.0f) {
                            "~${String.format("%.1f", uiState.tokensPerSecond)} tok/s"
                        } else {
                            "${String.format("%.1f", uiState.tokensPerSecond)} tok/s"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            if (uiState.isLoadingModel) {
                Spacer(modifier = Modifier.height(4.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (uiState.statusMessage.isNotBlank()) {
                Text(
                    text = uiState.statusMessage,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = if (uiState.statusMessage.contains("Ошибка")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

@Composable
fun QuickControlsBar(
    uiState: UiState,
    browserState: BrowserUiState,
    onToggleThinking: () -> Unit,
    onToggleExecutionMode: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenAgent: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1-клик переключатель режима размышления (Вкл / Выкл)
        FilterChip(
            selected = uiState.thinkingEnabled,
            onClick = onToggleThinking,
            label = {
                Text(
                    text = if (uiState.thinkingEnabled) "💭 Размышления: Вкл" else "⚡ Размышления: Выкл",
                    fontSize = 11.sp
                )
            }
        )

        // PLAN is a planning-only mode, not a read-only tool session.
        val planSelected = uiState.executionMode == AgentExecutionMode.PLAN
        FilterChip(
            selected = planSelected,
            onClick = onToggleExecutionMode,
            label = {
                Text(
                    text = if (planSelected) "📝 Plan: без инструментов" else "⚡ Build: выполнять",
                    fontSize = 11.sp
                )
            }
        )

        // 1-клик открытие каталога и управления скиллами (Skills)
        FilterChip(
            selected = uiState.activeSkillsCount > 0,
            onClick = onOpenSkills,
            label = {
                val badge = if (uiState.activeSkillsCount > 0) " (${uiState.activeSkillsCount})" else ""
                Text(
                    text = "🧩 Скиллы$badge",
                    fontSize = 11.sp
                )
            }
        )

        // Встроенный интерактивный браузер агента
        FilterChip(
            selected = browserState.hasLoadedPage || !browserState.agentActionLabel.isNullOrBlank(),
            onClick = onOpenBrowser,
            label = {
                val icon = if (browserState.incognitoMode) "🕵️" else "🌐"
                val host = browserState.shortHost
                val labelText = when {
                    !browserState.agentActionLabel.isNullOrBlank() -> "$icon Браузер • активен"
                    host.isNotBlank() -> "$icon ${host.take(18)}"
                    else -> "$icon Браузер"
                }
                Text(text = labelText, fontSize = 11.sp)
            }
        )

        // Быстрый доступ к выбору API-провайдера
        FilterChip(
            selected = uiState.providerSelected,
            onClick = onOpenProviders,
            label = {
                Text(
                    text = if (uiState.providerSelected) uiState.providerType.chipLabel else "Выбрать провайдер",
                    fontSize = 11.sp
                )
            }
        )

        // Индикатор режима агента
        FilterChip(
            selected = uiState.agentModeEnabled,
            onClick = onOpenAgent,
            label = {
                Text(
                    text = if (uiState.agentModeEnabled) "🤖 Агент: Вкл" else "🤖 Агент: Выкл",
                    fontSize = 11.sp
                )
            }
        )
    }
}

@Composable
fun SystemPromptCard(uiState: UiState, viewModel: LLMViewModel) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(
                text = "Системный промпт диалога:",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Пресеты (горизонтальная прокрутка для узких экранов)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SystemPromptPreset.values().forEach { preset ->
                    FilterChip(
                        selected = uiState.systemPrompt == preset.prompt,
                        onClick = { viewModel.applyPreset(preset) },
                        label = { Text(preset.title, fontSize = 11.sp) },
                        modifier = Modifier.padding(vertical = 1.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            OutlinedTextField(
                value = uiState.systemPrompt,
                onValueChange = { viewModel.updateSystemPrompt(it) },
                label = { Text("Пользовательская инструкция") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 70.dp, max = 130.dp),
                shape = RoundedCornerShape(10.dp)
            )

            // Переключатель режима размышления (Thinking)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "💭 Режим размышления (Thinking)",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                    )
                    Text(
                        text = if (uiState.thinkingEnabled) {
                            "Генерация рассуждений включена; блок свёрнут в сообщении"
                        } else {
                            "Генерация выключена; ранее полученные рассуждения остаются доступны"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = uiState.thinkingEnabled,
                    onCheckedChange = { viewModel.setThinkingEnabled(it) }
                )
            }

        }
    }
}
