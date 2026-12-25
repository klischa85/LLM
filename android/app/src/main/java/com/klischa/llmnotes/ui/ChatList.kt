@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.klischa.llmnotes.ChatMessage
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.UiState
import com.klischa.llmnotes.api.LLMProviderType

@Composable
fun ChatList(
    uiState: UiState,
    onSelectModelClick: () -> Unit,
    onOpenProviderSettings: () -> Unit,
    onRollbackClick: (ChatMessage) -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current

    // Следуем за нижним краем растущего сообщения, а не за его началом.
    LaunchedEffect(uiState.messages.size, uiState.messages.lastOrNull()?.text) {
        if (uiState.messages.isNotEmpty()) {
            listState.scrollToItem(uiState.messages.size - 1, scrollOffset = Int.MAX_VALUE)
        }
    }

    Box(modifier = modifier) {
        if (uiState.messages.isEmpty()) {
            EmptyChatPlaceholder(
                uiState = uiState,
                onSelectModelClick = onSelectModelClick,
                onOpenProviderSettings = onOpenProviderSettings
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(uiState.messages, key = { it.id }) { message ->
                    ChatMessageBubble(
                        message = message,
                        showThinking = uiState.thinkingEnabled,
                        onCopyClick = {
                            val parsedCopy = ThoughtParser.parse(message.text, false)
                            val textToCopy = parsedCopy.answerText.ifBlank {
                                ThoughtParser.cleanStopTokens(message.text)
                            }
                            clipboardManager.setText(AnnotatedString(textToCopy))
                            Toast.makeText(context, "Текст ответа скопирован", Toast.LENGTH_SHORT).show()
                        },
                        onRollbackClick = { onRollbackClick(message) }
                    )
                }
            }
        }
    }
}

@Composable
fun EmptyChatPlaceholder(
    uiState: UiState,
    onSelectModelClick: () -> Unit,
    onOpenProviderSettings: () -> Unit
) {
    val isLocal = uiState.providerType == LLMProviderType.LOCAL_GGUF
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (isLocal) "Офлайн-чат с LLM" else "Чат с ${uiState.providerType.displayName}",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        isLocal && uiState.isModelLoaded -> "Модель готова к диалогу. Введите сообщение ниже или воспользуйтесь быстрыми кнопками."
                        isLocal -> "Загрузите GGUF-модель (Qwen 2.5, Llama 3.2), чтобы начать общение, либо подключите бесплатный облачный API."
                        !isLocal && uiState.isReadyToChat -> "Модель ${uiState.openCodeSelectedModel} готова к работе через ${uiState.providerType.displayName}."
                        uiState.providerType == LLMProviderType.CUSTOM_OPENAI -> "Укажите Base URL вашего OpenAI-совместимого сервера в настройках провайдера."
                        else -> "Введите API-ключ для доступа к ${uiState.providerType.displayName} (ключ шифруется в Android Keystore)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )

                Spacer(modifier = Modifier.height(14.dp))
                if (isLocal && !uiState.isModelLoaded) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onSelectModelClick,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Выбрать файл .gguf")
                        }
                        OutlinedButton(
                            onClick = onOpenProviderSettings,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Подключить бесплатный API / Облако")
                        }
                    }
                } else if (!isLocal && !uiState.isReadyToChat) {
                    Button(
                        onClick = onOpenProviderSettings,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (uiState.providerType == LLMProviderType.CUSTOM_OPENAI) "Настроить Base URL" else "Ввести API-ключ")
                    }
                }
            }
        }
    }
}
