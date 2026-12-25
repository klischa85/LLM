@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.ChatMessage
import com.klischa.llmnotes.FileStorageManager
import com.klischa.llmnotes.MessageRole
import com.klischa.llmnotes.ParsedMessage
import com.klischa.llmnotes.R
import com.klischa.llmnotes.ThoughtParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
fun ChatMessageBubble(
    message: ChatMessage,
    showThinking: Boolean = true,
    onCopyClick: () -> Unit,
    onRollbackClick: () -> Unit = {}
) {
    val isUser = message.role == MessageRole.USER
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeStr = remember(message.timestamp) { timeFormat.format(Date(message.timestamp)) }
    val context = LocalContext.current

    val parsed = remember(message.text, message.isStreaming) {
        if (!isUser) ThoughtParser.parse(message.text, message.isStreaming)
        else ParsedMessage(thinkingText = null, answerText = message.text, isStillThinking = false)
    }

    val displayAnswer = parsed.answerText
    // Рассуждения остаются видимыми и после завершения ответа; пользователь может свернуть вручную.
    var isThoughtExpanded by remember(message.id) { mutableStateOf(true) }

    val codeBlocks = remember(displayAnswer) {
        if (!isUser) FileStorageManager.extractCodeBlocks(displayAnswer) else emptyList()
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            shape = if (isUser) {
                RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp)
            } else {
                RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)
            },
            colors = CardDefaults.cardColors(
                containerColor = if (isUser) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                }
            ),
            modifier = Modifier.widthIn(min = 80.dp, max = if (!isUser && parsed.agentSteps.isNotEmpty()) 350.dp else 325.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                // Роль собеседника
                Text(
                    text = if (isUser) "Вы" else "Ассистент",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = if (isUser) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
                )

                Spacer(modifier = Modifier.height(4.dp))

                // Блок выполненных действий агента — разворачивается и список, и каждое действие с параметрами и результатом
                if (!isUser && parsed.agentSteps.isNotEmpty()) {
                    TraceSheet(
                        messageId = message.id,
                        steps = parsed.agentSteps,
                        isStreaming = message.isStreaming
                    )
                }

                // Индикатор подготовки команды агента во время стриминга
                if (!isUser && parsed.isPreparingToolCall) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 4.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(11.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "⚙️ Агент готовит действие...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Блок размышлений модели (скрывается при выключенном режиме размышления)
                if (showThinking && !isUser && parsed.thinkingText != null) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp)
                            .clickable { isThoughtExpanded = !isThoughtExpanded },
                        shape = RoundedCornerShape(8.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        )
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (parsed.isStillThinking) "💭 Размышление..." else "💭 Рассуждения",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    if (parsed.isStillThinking) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(10.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Text(
                                    text = if (isThoughtExpanded) "Свернуть ▲" else "Раскрыть ▼",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (isThoughtExpanded || (parsed.isStillThinking && displayAnswer.isEmpty())) {
                                Spacer(modifier = Modifier.height(4.dp))
                                SelectionContainer {
                                    Text(
                                        text = parsed.thinkingText,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontStyle = FontStyle.Italic,
                                            lineHeight = 16.sp
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                                    )
                                }
                            }
                        }
                    }
                }

                // Текст сообщения
                if (displayAnswer.isNotEmpty() || (!(showThinking && parsed.isStillThinking) && !parsed.isPreparingToolCall && parsed.agentStepsText == null)) {
                    SelectionContainer {
                        val showCursor = message.isStreaming && displayAnswer.isEmpty() && !(showThinking && parsed.isStillThinking) && !parsed.isPreparingToolCall
                        Text(
                            text = if (showCursor) "▌" else displayAnswer,
                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                            color = if (isUser) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                // Кнопки скачивания и копирования для каждого найденного блока кода
                if (!isUser && codeBlocks.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    codeBlocks.forEach { block ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)
                            )
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = block.language.uppercase(),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = block.suggestedFilename,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            FileStorageManager.copyToClipboard(context, block.code)
                                            Toast.makeText(context, "Код скопирован", Toast.LENGTH_SHORT).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_copy),
                                            contentDescription = "Скопировать",
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Скопировать", fontSize = 10.sp)
                                    }
                                    Button(
                                        onClick = {
                                            val saved = FileStorageManager.saveCodeToDownloads(
                                                context,
                                                block.code,
                                                block.suggestedFilename,
                                                block.language
                                            )
                                            Toast.makeText(context, "📥 Код сохранен: Download/${saved.name}", Toast.LENGTH_LONG).show()
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(id = R.drawable.ic_download),
                                            contentDescription = "Скачать код",
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Скачать код", fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Нижняя строка: скорость / кнопка отката, кнопка копирования и время
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isUser && message.tokensPerSec != null && message.tokensPerSec > 0) {
                        Text(
                            text = "${String.format("%.1f", message.tokensPerSec)} tok/s",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else if (isUser) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            modifier = Modifier.clickable { onRollbackClick() }
                        ) {
                            Text(
                                text = "↩ Отменить",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(1.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!isUser && message.text.isNotBlank()) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_copy),
                                contentDescription = "Копировать",
                                modifier = Modifier
                                    .size(14.dp)
                                    .clickable { onCopyClick() },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }

                        Text(
                            text = timeStr,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RollbackConfirmDialog(
    message: ChatMessage,
    affectedCount: Int,
    onConfirm: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var restoreToInput by remember(message.id) { mutableStateOf(true) }
    val preview = remember(message.text) {
        val clean = message.text.trim()
        if (clean.length > 140) clean.take(140) + "…" else clean
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "↩️ Откатить чат?",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Выбранное сообщение и все последующие сообщения после него (всего: $affectedCount) будут удалены из истории диалога.",
                    style = MaterialTheme.typography.bodySmall
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = preview,
                        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp),
                        maxLines = 4,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { restoreToInput = !restoreToInput },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = restoreToInput,
                        onCheckedChange = { restoreToInput = it }
                    )
                    Text(
                        text = "Вернуть текст сообщения в поле ввода",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена")
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(restoreToInput) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text("Откатить")
            }
        }
    )
}
