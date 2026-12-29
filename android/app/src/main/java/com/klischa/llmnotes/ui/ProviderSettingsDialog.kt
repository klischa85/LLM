@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.LLMViewModel
import com.klischa.llmnotes.UiState
import com.klischa.llmnotes.api.LLMProviderType
import com.klischa.llmnotes.api.OpenCodeClient
import com.klischa.llmnotes.api.providerChoices
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
fun ProviderSettingsDialog(
    uiState: UiState,
    viewModel: LLMViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val provider = uiState.providerType
    val allProviders = remember { providerChoices() }
    val freeProviders = remember { allProviders.filter { it.hasFreeTier } }

    var showOnlyFree by remember { mutableStateOf(uiState.providerSelected && provider.hasFreeTier) }
    var apiKeyDraft by remember(provider) { mutableStateOf("") }
    var isEditingKey by remember(provider, uiState.hasCurrentApiKey) {
        mutableStateOf(!uiState.hasCurrentApiKey)
    }

    fun openProviderKeyPage(url: String) {
        if (url.isBlank()) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, "Не удалось открыть браузер: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun saveDraftIfPresent() {
        if (!uiState.providerSelected) return
        val trimmed = apiKeyDraft.trim()
        if (trimmed.isNotEmpty()) {
            val saved = viewModel.saveProviderApiKey(trimmed, provider)
            if (saved) {
                apiKeyDraft = ""
                isEditingKey = false
                Toast.makeText(context, "🔒 API-ключ зашифрован и скрыт", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Не удалось сохранить ключ в Android Keystore", Toast.LENGTH_LONG).show()
            }
        }
    }

    val displayedProviders = if (showOnlyFree) {
        if (provider in freeProviders) freeProviders else freeProviders + provider
    } else {
        allProviders
    }

    AlertDialog(
        onDismissRequest = {
            saveDraftIfPresent()
            onDismiss()
        },
        title = {
            Column {
                Text(
                    text = "Провайдеры LLM и API-ключи",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = "🔒 Все ключи шифруются в Android Keystore",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF2E7D32)
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Фильтр: Бесплатные vs Все провайдеры
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = showOnlyFree,
                        onClick = { showOnlyFree = true },
                        label = { Text("🆓 С бесплатным тарифом (${freeProviders.size})", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = !showOnlyFree,
                        onClick = { showOnlyFree = false },
                        label = { Text("Все (${allProviders.size})", fontSize = 11.sp) }
                    )
                }

                // Провайдер без API-ключа: вход выполняется на сайте DeepSeek
                if (uiState.providerSelected && provider == LLMProviderType.DEEPSEEK_WEB) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "🐳 Ключ не нужен — вход выполняется один раз на сайте DeepSeek и сохраняется в приложении.",
                                style = MaterialTheme.typography.labelSmall
                            )
                            Button(
                                onClick = {
                                    viewModel.setDeepSeekWebVisible(true)
                                    onDismiss()
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("🐳 Открыть веб-чат DeepSeek", fontSize = 11.sp)
                            }

                            DeepSeekToolLoopSettings(
                                enabled = uiState.deepSeekToolLoopEnabled,
                                enabledTools = uiState.deepSeekEnabledTools,
                                skillsEnabled = uiState.deepSeekSkillsEnabled,
                                onToggleEnabled = { viewModel.setDeepSeekToolLoopEnabled(it) },
                                onToggleTool = { tool, on -> viewModel.setDeepSeekToolEnabled(tool, on) },
                                onToggleSkills = { viewModel.setDeepSeekSkillsEnabled(it) }
                            )
                        }
                    }
                }

                // Горизонтальная карусель чипов провайдеров (с индикатором сохранённого ключа 🔒)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    displayedProviders.forEach { item ->
                        val hasKey = uiState.savedKeyMasks.containsKey(item)
                        val labelSuffix = when {
                            hasKey -> " 🔒"
                            item.hasFreeTier && item != LLMProviderType.CUSTOM_OPENAI -> " • Free"
                            else -> ""
                        }
                        FilterChip(
                            selected = uiState.providerSelected && provider == item,
                            onClick = {
                                saveDraftIfPresent()
                                viewModel.setProviderType(item)
                            },
                            label = {
                                Text(
                                    text = item.chipLabel + labelSuffix,
                                    fontSize = 11.sp
                                )
                            }
                        )
                    }
                }

                if (uiState.providerSelected) {
                    // Карточка провайдера + кнопка перехода на страницу получения API-ключа прямо в браузере
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = provider.displayName,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                                )
                                if (provider.hasFreeTier) {
                                    Surface(
                                        color = Color(0xFF2E7D32).copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            text = "FREE TIER",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = Color(0xFF2E7D32),
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }

                            Text(
                                text = provider.description,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp)
                            )

                            if (provider.apiKeyUrl.isNotBlank() && provider != LLMProviderType.CUSTOM_OPENAI) {
                                OutlinedButton(
                                    onClick = { openProviderKeyPage(provider.apiKeyUrl) },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = "🌐 Получить API-ключ → ${provider.apiKeyUrlLabel}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // Произвольный Base URL для CUSTOM_OPENAI (Ollama, LM Studio, Together, свой прокси)
                    if (provider == LLMProviderType.CUSTOM_OPENAI) {
                        OutlinedTextField(
                            value = uiState.customBaseUrl,
                            onValueChange = { viewModel.setCustomBaseUrl(it) },
                            label = { Text("Base URL (OpenAI-совместимый) *", fontSize = 11.sp) },
                            placeholder = { Text("https://api.together.xyz/v1 (HTTP только для localhost)", fontSize = 11.sp) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        )
                    }

                    // Защищённое хранилище API-ключа: после сохранения ключ скрыт и зашифрован!
                    if (uiState.hasCurrentApiKey && !isEditingKey) {
                        Surface(
                            color = Color(0xFF2E7D32).copy(alpha = 0.10f),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color(0xFF2E7D32).copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "🔒 Ключ зашифрован и скрыт",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = Color(0xFF2E7D32)
                                    )
                                    Text(
                                        text = uiState.currentKeyMask,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = "Хранится в AES-256-GCM (Android Keystore). Просмотр исходного ключа отключён для защиты от утечки.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            apiKeyDraft = ""
                                            isEditingKey = true
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text("🔄 Заменить ключ", fontSize = 11.sp)
                                    }
                                    TextButton(
                                        onClick = {
                                            viewModel.deleteProviderApiKey(provider)
                                            apiKeyDraft = ""
                                            isEditingKey = true
                                            Toast.makeText(context, "Ключ удалён", Toast.LENGTH_SHORT).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text("🗑️ Удалить", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = apiKeyDraft,
                                onValueChange = { apiKeyDraft = it },
                                label = {
                                    Text(
                                        if (provider.requiresApiKey) "Новый API-ключ ${provider.displayName}"
                                        else "API-ключ (опционально)"
                                    )
                                },
                                placeholder = { Text(provider.keyPlaceholder) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = { saveDraftIfPresent() },
                                    enabled = apiKeyDraft.isNotBlank(),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("🔒 Зашифровать и сохранить", fontSize = 11.sp)
                                }
                                if (uiState.hasCurrentApiKey) {
                                    TextButton(
                                        onClick = {
                                            apiKeyDraft = ""
                                            isEditingKey = false
                                        }
                                    ) {
                                        Text("Отмена", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }

                    // Выбор модели из каталога
                    val canFetchModels = !uiState.isFetchingModels && (
                        uiState.hasCurrentApiKey ||
                            (provider == LLMProviderType.CUSTOM_OPENAI && uiState.customBaseUrl.isNotBlank())
                        )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Модель (${uiState.openCodeAvailableModels.size} в списке):",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        TextButton(
                            onClick = { viewModel.fetchRemoteModels() },
                            enabled = canFetchModels
                        ) {
                            Text(if (uiState.isFetchingModels) "Загрузка..." else "🔄 Обновить", fontSize = 11.sp)
                        }
                    }

                    // Список моделей
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        uiState.openCodeAvailableModels.forEach { modelName ->
                            val isSelected = modelName == uiState.openCodeSelectedModel
                            val isFree = OpenCodeClient.isFreeModel(provider, modelName)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.setOpenCodeSelectedModel(modelName) }
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                                        else Color.Transparent,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = { viewModel.setOpenCodeSelectedModel(modelName) }
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = modelName,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                    ),
                                    modifier = Modifier.weight(1f)
                                )
                                val badgeText = when {
                                    isFree -> "Free"
                                    provider == LLMProviderType.DEEPSEEK && modelName == "deepseek-chat" -> "V3"
                                    provider == LLMProviderType.DEEPSEEK && modelName == "deepseek-reasoner" -> "R1"
                                    else -> null
                                }
                                if (badgeText != null) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.tertiaryContainer,
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            text = badgeText,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // Поле ввода произвольного имени модели
                    OutlinedTextField(
                        value = uiState.openCodeSelectedModel,
                        onValueChange = { viewModel.setOpenCodeSelectedModel(it) },
                        label = { Text("Выбранная модель (можно ввести вручную)", fontSize = 11.sp) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    )

                    if (provider.tip.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = provider.tip,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Провайдер не выбран",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "Локальная модель отключена. Выберите облачный API или свой OpenAI-совместимый сервер выше.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    saveDraftIfPresent()
                    onDismiss()
                }
            ) {
                Text("Готово")
            }
        }
    )
}
