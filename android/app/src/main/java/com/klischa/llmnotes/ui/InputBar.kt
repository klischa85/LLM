@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.QueuedFollowUp
import com.klischa.llmnotes.R
import com.klischa.llmnotes.UiState
import com.klischa.llmnotes.UniversalFileParser
import com.klischa.llmnotes.VoiceState
import com.klischa.llmnotes.api.LLMProviderType

@Composable
fun QuickPromptChips(
    isReady: Boolean,
    onChipClick: (String) -> Unit
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            SuggestionChip(
                onClick = { onChipClick("photos") },
                label = { Text("📸 Сколько фото?", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("storage") },
                label = { Text("💾 Память", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("battery") },
                label = { Text("🔋 Батарея", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("device") },
                label = { Text("📱 Телефон", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("summary") },
                label = { Text("📝 Саммари", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("tasks") },
                label = { Text("✅ Задачи", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("format") },
                label = { Text("✨ Markdown", fontSize = 11.sp) },
                enabled = isReady
            )
        }
        item {
            SuggestionChip(
                onClick = { onChipClick("explain") },
                label = { Text("💡 Объясни", fontSize = 11.sp) },
                enabled = isReady
            )
        }
    }
}

@Composable
fun QueuedFollowUpsCard(
    queue: List<QueuedFollowUp>,
    isGenerating: Boolean,
    onEditItem: (String) -> Unit,
    onRemoveItem: (String) -> Unit,
    onClearQueue: () -> Unit,
    onSendNextNow: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isGenerating) {
                        "🕒 В очереди (${queue.size}) — отправится после ответа"
                    } else {
                        "🕒 В очереди (${queue.size})"
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isGenerating) {
                        Text(
                            text = "▶ Отправить",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable { onSendNextNow() }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = "Очистить",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .clickable { onClearQueue() }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }

            queue.forEachIndexed { idx, item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                            RoundedCornerShape(6.dp)
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val attBadge = item.attachedDoc?.let { "${it.category.emoji} " } ?: ""
                    Text(
                        text = "${idx + 1}. $attBadge${item.text.replace("\n", " ")}",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "✎",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable { onEditItem(item.id) }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                    Text(
                        text = "✕",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .clickable { onRemoveItem(item.id) }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun ChatInputBar(
    uiState: UiState,
    onInputTextChange: (String) -> Unit,
    onSendClick: () -> Unit,
    onSendEnter: () -> Unit,
    onEnqueueClick: () -> Unit,
    onStopClick: () -> Unit,
    onAttachFileClick: () -> Unit,
    onRemoveAttachmentClick: () -> Unit,
    onRemoveAttachmentAt: (Int) -> Unit = { onRemoveAttachmentClick() },
    onEditQueuedItem: (String) -> Unit,
    onRemoveQueuedItem: (String) -> Unit,
    onClearQueue: () -> Unit,
    onSendNextQueuedNow: () -> Unit,
    voiceState: VoiceState = VoiceState(),
    onVoiceClick: (() -> Unit)? = null
) {
    val isReady = uiState.isReadyToChat
    val attached = uiState.attachedDoc
    val attachedList = if (uiState.attachedDocs.isNotEmpty()) uiState.attachedDocs
        else listOfNotNull(uiState.attachedDoc)
    val hasDraft = uiState.inputText.isNotBlank() || attachedList.isNotEmpty()

    Surface(
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Очередь дополнений (отправляются строго после завершения текущего ответа)
            if (uiState.queuedFollowUps.isNotEmpty()) {
                QueuedFollowUpsCard(
                    queue = uiState.queuedFollowUps,
                    isGenerating = uiState.isGenerating,
                    onEditItem = onEditQueuedItem,
                    onRemoveItem = onRemoveQueuedItem,
                    onClearQueue = onClearQueue,
                    onSendNextNow = onSendNextQueuedNow
                )
            }

            // Превью прикреплённых файлов (несколько файлов в одном сообщении)
            if (attachedList.isNotEmpty()) {
                val isTextOnlyProvider = uiState.providerSelected &&
                    !uiState.providerType.supportsVision

                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        if (attachedList.size > 1) {
                            Text(
                                text = "📎 Прикреплено файлов: ${attachedList.size}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                        attachedList.forEachIndexed { index, doc ->
                            val previewBitmap = remember(doc.imageBase64) {
                                doc.imageBase64?.let { b64 ->
                                    try {
                                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                    } catch (_: Exception) { null }
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    if (previewBitmap != null) {
                                        Image(
                                            bitmap = previewBitmap,
                                            contentDescription = doc.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(text = doc.category.emoji, fontSize = 16.sp)
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = doc.name,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                        val badge = doc.summaryBadge.ifBlank {
                                            UniversalFileParser.formatSize(doc.sizeBytes)
                                        }
                                        Text(
                                            text = badge,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onRemoveAttachmentAt(index) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Удалить вложение",
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        if (attachedList.any { it.imageBase64 != null } && isTextOnlyProvider) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "ℹ️ ${uiState.providerType.displayName} работает в текстовом режиме (будут переданы метаданные). Для визуального анализа выберите Vision-провайдер.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFB45309),
                                lineHeight = 14.sp
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Кнопка скрепки остаётся активной даже во время ответа (можно прикрепить файл к дополнению в очередь!)
                IconButton(
                    onClick = onAttachFileClick,
                    enabled = isReady,
                    modifier = Modifier
                        .size(44.dp)
                        .align(Alignment.CenterVertically)
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_attach),
                        contentDescription = "Прикрепить любой файл",
                        tint = if (attached != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Поле ввода НЕ блокируется при генерации — можно спокойно дописывать дополнение в очередь!
                OutlinedTextField(
                    value = uiState.inputText,
                    onValueChange = onInputTextChange,
                    placeholder = {
                        Text(
                            when {
                                !uiState.providerSelected -> "Выберите облачный провайдер..."
                                !isReady && uiState.providerType == LLMProviderType.CUSTOM_OPENAI -> "Укажите Base URL в настройках..."
                                !isReady -> "Укажите API-ключ ${uiState.providerType.displayName}..."
                                uiState.isGenerating -> "Дополнить вопрос (встанет в очередь)..."
                                else -> "Сообщение, /скилл или файл..."
                            }
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp, max = 130.dp),
                    shape = RoundedCornerShape(22.dp),
                    enabled = isReady,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = { onSendEnter() }
                    ),
                    trailingIcon = if (onVoiceClick != null) {
                        {
                            VoiceMicButton(
                                isRecording = voiceState.isRecording,
                                isPreparing = voiceState.isPreparing,
                                enabled = isReady,
                                onClick = onVoiceClick
                            )
                        }
                    } else null
                )

                if (uiState.isGenerating) {
                    // Кнопка постановки дополнения в очередь (не перебивает текущий ответ!)
                    IconButton(
                        onClick = onEnqueueClick,
                        enabled = isReady && hasDraft,
                        modifier = Modifier
                            .size(44.dp)
                            .background(
                                if (isReady && hasDraft) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant,
                                CircleShape
                            )
                    ) {
                        Text(
                            text = "🕒",
                            fontSize = 17.sp,
                            color = if (isReady && hasDraft) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                    }

                    // Кнопка остановки текущей генерации
                    IconButton(
                        onClick = onStopClick,
                        modifier = Modifier
                            .size(44.dp)
                            .background(MaterialTheme.colorScheme.errorContainer, CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Остановить",
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                } else {
                    IconButton(
                        onClick = onSendClick,
                        enabled = isReady && hasDraft,
                        modifier = Modifier
                            .size(48.dp)
                            .background(
                                if (isReady && hasDraft)
                                    MaterialTheme.colorScheme.primary
                                else
                                    MaterialTheme.colorScheme.surfaceVariant,
                                CircleShape
                            )
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Отправить",
                            tint = if (isReady && hasDraft)
                                MaterialTheme.colorScheme.onPrimary
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        )
                    }
                }
            }

            val voicePartial = voiceState.partialText
            if (voicePartial.isNotBlank()) {
                Text(
                    text = voicePartial,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp)
                )
            }
        }
    }
}
