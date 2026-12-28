@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.AgentConfirmationMode
import com.klischa.llmnotes.ui.ThemeMode
import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.browser.BrowserSearchEngine
import com.klischa.llmnotes.FileStorageManager
import com.klischa.llmnotes.LLMViewModel
import com.klischa.llmnotes.R
import com.klischa.llmnotes.TermuxBridge
import com.klischa.llmnotes.UiState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
fun AgentSettingsDialog(
    uiState: UiState,
    viewModel: LLMViewModel,
    onRequestTermuxPermissionClick: () -> Unit,
    onOpenStoragePermissionClick: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val hasAllFilesAccess = remember(uiState.isAgentDialogVisible) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }
    val termux = uiState.termuxStatus
    var showMcpSettings by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🤖 Агент: файлы, браузер и Termux", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Включение / выключение режима агента
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Режим агента",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = "Файлы в /sdcard, встроенный интерактивный веб-браузер и команды в Termux",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.agentModeEnabled,
                        onCheckedChange = { viewModel.setAgentModeEnabled(it) }
                    )
                }

                // Режим размышления (Thinking)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "💭 Режим размышления",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = "Генерация рассуждений модели перед ответом",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.thinkingEnabled,
                        onCheckedChange = { viewModel.setThinkingEnabled(it) }
                    )
                }

                // Режим выполнения: Plan / Build
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "📝 Plan / ⚡ Build",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = if (uiState.executionMode == AgentExecutionMode.PLAN)
                                "Plan: только планирование, без инструментов"
                            else "Build: выполнять инструменты",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.executionMode == AgentExecutionMode.BUILD,
                        onCheckedChange = { viewModel.toggleExecutionMode() }
                    )
                }

                HorizontalDivider()

                // Оформление приложения
                Text(
                    text = "🎨 Тема",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ThemeMode.values().forEach { mode ->
                        FilterChip(
                            selected = uiState.themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            label = { Text("${mode.emoji} ${mode.title}", fontSize = 11.sp) }
                        )
                    }
                }

                HorizontalDivider()

                OutlinedButton(
                    onClick = { showMcpSettings = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("🔌 Подключения MCP…")
                }

                HorizontalDivider()

                // Настройки встроенного браузера агента
                Text(
                    text = "🌐 Встроенный браузер агента:",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = "Поисковик по умолчанию (можно также менять в самом браузере):",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BrowserSearchEngine.values().forEach { engine ->
                        FilterChip(
                            selected = uiState.browserSearchEngine == engine,
                            onClick = { viewModel.setBrowserSearchEngine(engine) },
                            label = { Text(engine.chipLabel, fontSize = 11.sp) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "🕵️ Режим Инкогнито",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold)
                        )
                        Text(
                            text = "Если выкл. — входы на сайты и куки сохраняются; если вкл. — сессия чистится автоматически",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.browserIncognitoMode,
                        onCheckedChange = { viewModel.setBrowserIncognitoMode(it) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = {
                            onDismiss()
                            viewModel.setBrowserVisible(true)
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("🌐 Открыть браузер", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.clearBrowserData()
                            Toast.makeText(context, "🧹 Куки и кэш браузера очищены", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("🧹 Очистить куки", fontSize = 11.sp)
                    }
                }

                HorizontalDivider()

                // Политика подтверждения действий
                Text(
                    text = "Подтверждение операций:",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                )
                AgentConfirmationMode.values().forEach { mode ->
                    val selected = uiState.agentConfirmationMode == mode
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.setAgentConfirmationMode(mode) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = { viewModel.setAgentConfirmationMode(mode) }
                            )
                            Column(modifier = Modifier.padding(start = 4.dp)) {
                                Text(
                                    text = mode.title,
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold)
                                )
                                Text(
                                    text = mode.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 14.sp
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()

                // Статус доступа к файлам /sdcard
                Text(
                    text = "Память телефона (/sdcard):",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = if (hasAllFilesAccess) {
                        "✅ Доступ ко всем файлам выдан (системные папки Android/data защищены)"
                    } else {
                        "⚠️ Нет доступа ко всем файлам — агент не сможет создавать/удалять файлы в /sdcard"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasAllFilesAccess) Color(0xFF15803D) else MaterialTheme.colorScheme.error
                )
                if (!hasAllFilesAccess) {
                    OutlinedButton(
                        onClick = onOpenStoragePermissionClick,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Открыть доступ ко всем файлам", fontSize = 12.sp)
                    }
                }

                HorizontalDivider()

                // Диагностика и настройка Termux
                Text(
                    text = "Интеграция с Termux (RUN_COMMAND):",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = if (termux.isInstalled) {
                        "✅ Termux установлен${termux.versionName?.let { " (v$it)" } ?: ""}"
                    } else {
                        "❌ Termux не найден (установите с F-Droid или GitHub)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (termux.isInstalled) Color(0xFF15803D) else MaterialTheme.colorScheme.error
                )
                Text(
                    text = if (termux.hasRunPermission) {
                        "✅ Разрешение RUN_COMMAND выдано"
                    } else {
                        "⚠️ Разрешение RUN_COMMAND ещё не выдано"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (termux.hasRunPermission) Color(0xFF15803D) else Color(0xFFB45309)
                )

                if (termux.isInstalled && !termux.hasRunPermission) {
                    Button(
                        onClick = onRequestTermuxPermissionClick,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Выдать разрешение Termux", fontSize = 12.sp)
                    }
                }

                // Одноразовая настройка allow-external-apps в Termux
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Text(
                            text = "Один раз выполните в Termux (для приёма команд от других приложений):",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "allow-external-apps=true → ~/.termux/termux.properties",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    FileStorageManager.copyToClipboard(context, TermuxBridge.SETUP_PROPERTIES_CMD)
                                    Toast.makeText(context, "Команда скопирована — вставьте её в Termux", Toast.LENGTH_LONG).show()
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Скопировать", fontSize = 11.sp)
                            }
                            Button(
                                onClick = { viewModel.testTermuxConnection() },
                                enabled = termux.isInstalled && !uiState.isTestingTermux,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    if (uiState.isTestingTermux) "Проверка..." else "Тест Termux",
                                    fontSize = 11.sp
                                )
                            }
                        }
                        if (uiState.termuxTestOutput.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = uiState.termuxTestOutput,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Готово")
            }
        }
    )

    if (showMcpSettings) {
        McpSettingsDialog(onDismiss = { showMcpSettings = false })
    }
}
