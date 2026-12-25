@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.api.LLMProviderType
import com.klischa.llmnotes.api.OpenCodeClient
import com.klischa.llmnotes.security.SecureKeyStore
import com.klischa.llmnotes.ui.LLMNotesTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Компактное окно быстрого ввода запроса (Quick Prompt) поверх рабочего стола.
 * Вызывается по клику на виджет, генерирует ответ и обновляет виджет на рабочем столе.
 */
class QuickPromptActivity : ComponentActivity() {

    private var attachedDoc by mutableStateOf<AttachedDoc?>(null)

    private val openAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { targetUri ->
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val parsed = UniversalFileParser.parseUri(this@QuickPromptActivity, targetUri)
                    withContext(Dispatchers.Main) {
                        attachedDoc = parsed
                        Toast.makeText(
                            this@QuickPromptActivity,
                            "${parsed.category.emoji} Прикреплён файл '${parsed.name}'",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@QuickPromptActivity,
                            "Ошибка чтения файла: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            LLMNotesTheme {
                QuickPromptDialogContent(
                    onDismiss = { finish() },
                    onAttachClick = {
                        openAttachmentLauncher.launch(arrayOf("*/*"))
                    },
                    attachedDoc = attachedDoc,
                    onRemoveAttachment = {
                        attachedDoc = null
                    },
                    onOpenFullApp = { query ->
                        val intent = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            if (query.isNotBlank()) {
                                putExtra(MainActivity.EXTRA_PREFILL_PROMPT, query.trim())
                            }
                        }
                        startActivity(intent)
                        finish()
                    }
                )
            }
        }
    }
}

@Composable
fun QuickPromptDialogContent(
    onDismiss: () -> Unit,
    onAttachClick: () -> Unit,
    attachedDoc: AttachedDoc?,
    onRemoveAttachment: () -> Unit,
    onOpenFullApp: (String) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var inputText by remember { mutableStateOf("") }
    var responseText by remember { mutableStateOf("") }
    var responseReasoning by remember { mutableStateOf<String?>(null) }
    var isReasoningExpanded by remember { mutableStateOf(false) }
    var isReasoningStreaming by remember { mutableStateOf(false) }
    var isGenerating by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var currentJob by remember { mutableStateOf<Job?>(null) }
    val cancelRequested = remember { AtomicBoolean(false) }

    // Чтение настроек провайдера из SharedPreferences и зашифрованного SecureKeyStore
    val prefs = remember { context.getSharedPreferences("llm_app_prefs", Context.MODE_PRIVATE) }
    val providerStr = prefs.getString("provider_type", LLMProviderType.OPENROUTER.name)
    val provider = try {
        LLMProviderType.valueOf(providerStr ?: "")
            .takeUnless { it == LLMProviderType.LOCAL_GGUF }
            ?: LLMProviderType.OPENROUTER
    } catch (_: Exception) {
        LLMProviderType.OPENROUTER
    }
    val customBaseUrl = prefs.getString("custom_openai_base_url", "") ?: ""
    val thinkingEnabled = prefs.getBoolean("thinking_enabled", true)

    val modelName = when (provider) {
        LLMProviderType.LOCAL_GGUF -> prefs.getString("last_model_name", "Офлайн GGUF") ?: "Офлайн GGUF"
        LLMProviderType.DEEPSEEK -> prefs.getString("deepseek_model", null)
            ?: prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
        LLMProviderType.OPENROUTER -> prefs.getString("openrouter_model", null)
            ?: prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
        LLMProviderType.GROQ -> prefs.getString("groq_model", null)
            ?: prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
        LLMProviderType.OPENCODE_ZEN -> prefs.getString("opencode_model_zen", null)
            ?: prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
        LLMProviderType.OPENCODE_GO -> prefs.getString("opencode_model_go", null)
            ?: prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
        else -> prefs.getString("model_${provider.name}", OpenCodeClient.getDefaultModel(provider))
            ?: OpenCodeClient.getDefaultModel(provider)
    }

    val hasSavedKey = remember(provider) { SecureKeyStore.hasKey(context, provider) }

    val stopCurrentGeneration = {
        cancelRequested.set(true)
        if (provider == LLMProviderType.LOCAL_GGUF) {
            LlamaBridge.stopGeneration()
        }
        currentJob?.cancel()
        currentJob = null
        isGenerating = false
        isReasoningStreaming = false
        statusText = "Остановлено"
    }

    DisposableEffect(Unit) {
        onDispose {
            if (isGenerating) {
                cancelRequested.set(true)
                if (provider == LLMProviderType.LOCAL_GGUF) {
                    LlamaBridge.stopGeneration()
                }
                currentJob?.cancel()
            }
        }
    }

    // Извлеченные блоки кода для кнопок скачивания и копирования
    val codeBlocks = remember(responseText) {
        FileStorageManager.extractCodeBlocks(responseText)
    }

    Dialog(
        onDismissRequest = {
            if (isGenerating) stopCurrentGeneration()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 24.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                // Шапка диалога
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_widget_sparkle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Быстрый запрос",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "${provider.displayName} • $modelName",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            if (isGenerating) stopCurrentGeneration()
                            onDismiss()
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Быстрые чипы телеметрии
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SuggestionChip(
                        onClick = { inputText = "Сколько фото сохранено на моем телефоне?" },
                        label = { Text("📸 Фото", fontSize = 11.sp) }
                    )
                    SuggestionChip(
                        onClick = { inputText = "Сколько свободно памяти на телефоне?" },
                        label = { Text("💾 Память", fontSize = 11.sp) }
                    )
                    SuggestionChip(
                        onClick = { inputText = "Какой заряд аккумулятора?" },
                        label = { Text("🔋 Батарея", fontSize = 11.sp) }
                    )
                }

                // Превью прикреплённого файла любого формата (с миниатюрой для скриншотов/фото)
                if (attachedDoc != null) {
                    val previewBitmap = remember(attachedDoc.imageBase64) {
                        attachedDoc.imageBase64?.let { b64 ->
                            try {
                                val bytes = Base64.decode(b64, Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            } catch (_: Exception) { null }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (previewBitmap != null) {
                                    Image(
                                        bitmap = previewBitmap,
                                        contentDescription = attachedDoc.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                    )
                                } else {
                                    Text(
                                        text = attachedDoc.category.emoji,
                                        fontSize = 18.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = attachedDoc.name,
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        maxLines = 1
                                    )
                                    val sub = attachedDoc.summaryBadge.ifBlank {
                                        UniversalFileParser.formatSize(attachedDoc.sizeBytes)
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                            IconButton(onClick = onRemoveAttachment, modifier = Modifier.size(20.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Удалить", modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Поле ввода запроса со скрепкой
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Введите запрос или прикрепите любой файл...", fontSize = 13.sp) },
                    trailingIcon = {
                        IconButton(onClick = onAttachClick) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_attach),
                                contentDescription = "Прикрепить файл",
                                tint = if (attachedDoc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    maxLines = 3
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Кнопка отправки / остановки (исправлено: активна при генерации для реальной отмены!)
                Button(
                    onClick = {
                        if (isGenerating) {
                            stopCurrentGeneration()
                            return@Button
                        }

                        val currentAttached = attachedDoc
                        if (inputText.isBlank() && currentAttached == null) return@Button
                        if (provider == LLMProviderType.CUSTOM_OPENAI && customBaseUrl.isBlank()) {
                            Toast.makeText(context, "Укажите Base URL для Custom API в настройках приложения", Toast.LENGTH_LONG).show()
                            return@Button
                        }
                        if (provider != LLMProviderType.LOCAL_GGUF && provider.requiresApiKey && !hasSavedKey) {
                            Toast.makeText(context, "Укажите API-ключ для ${provider.displayName} в настройках приложения", Toast.LENGTH_LONG).show()
                            return@Button
                        }

                        val queryText = inputText.trim().ifEmpty {
                            if (currentAttached?.category == AttachmentCategory.IMAGE) {
                                "Опиши и проанализируй это изображение (${currentAttached.name})"
                            } else {
                                "Проанализируй прикреплённый файл (${currentAttached?.name ?: "документ"})"
                            }
                        }
                        cancelRequested.set(false)
                        isGenerating = true
                        responseText = ""
                        responseReasoning = null
                        isReasoningExpanded = false
                        isReasoningStreaming = false
                        statusText = "Генерация ответа..."

                        currentJob = coroutineScope.launch(Dispatchers.IO) {
                            try {
                                val imageDataUrls = mutableListOf<String>()
                                val filePrefix = if (currentAttached != null) {
                                    if (currentAttached.imageBase64 != null) {
                                        imageDataUrls.add("data:image/jpeg;base64,${currentAttached.imageBase64}")
                                    }
                                    val sizeLabel = UniversalFileParser.formatSize(currentAttached.sizeBytes)
                                    if (currentAttached.category == AttachmentCategory.TEXT) {
                                        "[Прикреплённый файл: ${currentAttached.name} ($sizeLabel)]:\n```\n${currentAttached.content}\n```\n\n"
                                    } else {
                                        "[Прикреплённый файл: ${currentAttached.name} ($sizeLabel, ${currentAttached.mimeType})]:\n${currentAttached.content}\n\n"
                                    }
                                } else ""

                                val (enrichedQuery, loadedFiles, localImages) =
                                    FileStorageManager.enrichPromptWithLocalFilesAndImages(context, queryText)
                                imageDataUrls.addAll(localImages)
                                val finalPrompt = filePrefix + enrichedQuery

                                if (loadedFiles.isNotEmpty()) {
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(context, "Прочитан файл: ${loadedFiles.joinToString()}", Toast.LENGTH_SHORT).show()
                                    }
                                }

                                val baseSystem = if (DeviceTools.isDeviceQuery(queryText)) {
                                    DeviceTools.buildTelemetryContext(context)
                                } else {
                                    "Ты — краткий, умный и точный русскоязычный персональный ассистент."
                                }
                                val systemContext = if (!thinkingEnabled) {
                                    "$baseSystem\nОтвечай сразу и по существу, без промежуточных рассуждений и без блоков <think>. /no_think"
                                } else {
                                    baseSystem
                                }

                                val responseBuilder = StringBuilder()
                                var didRunInference = false

                                if (provider != LLMProviderType.LOCAL_GGUF) {
                                    didRunInference = true
                                    val decryptedKey = SecureKeyStore.getKey(context, provider)
                                    val messages = listOf(
                                        ApiChatMessage("system", systemContext),
                                        ApiChatMessage("user", finalPrompt, imageDataUrls = imageDataUrls)
                                    )
                                    OpenCodeClient.streamChatCompletions(
                                        provider = provider,
                                        apiKey = decryptedKey,
                                        model = modelName,
                                        messages = messages,
                                        customBaseUrl = customBaseUrl,
                                        thinkingEnabled = thinkingEnabled,
                                        onToken = { token ->
                                            responseBuilder.append(token)
                                            val cur = ThoughtParser.cleanStopTokens(responseBuilder.toString())
                                            val parsed = ThoughtParser.parse(cur, isStreaming = true)
                                            coroutineScope.launch(Dispatchers.Main) {
                                                responseText = parsed.answerText
                                                responseReasoning = parsed.thinkingText
                                                isReasoningStreaming = parsed.isStillThinking
                                            }
                                        },
                                        isCancelled = { cancelRequested.get() }
                                    )
                                } else {
                                    if (LlamaBridge.isModelLoaded) {
                                        didRunInference = true
                                        val formatted = LlamaBridge.nativeFormatChat(
                                            arrayOf("system", "user"),
                                            arrayOf(systemContext, finalPrompt)
                                        )
                                        val callback = LlamaBridge.TokenCallback { token ->
                                            responseBuilder.append(token)
                                            for (marker in ThoughtParser.STOP_MARKERS) {
                                                val idx = responseBuilder.indexOf(marker)
                                                if (idx != -1) {
                                                    LlamaBridge.stopGeneration()
                                                    responseBuilder.setLength(idx)
                                                    break
                                                }
                                            }
                                            val cur = ThoughtParser.cleanStopTokens(responseBuilder.toString())
                                            val parsed = ThoughtParser.parse(cur, isStreaming = true)
                                            coroutineScope.launch(Dispatchers.Main) {
                                                responseText = parsed.answerText
                                                responseReasoning = parsed.thinkingText
                                                isReasoningStreaming = parsed.isStillThinking
                                            }
                                        }
                                        LlamaBridge.nativeGenerate(
                                            formatted,
                                            1024,
                                            0.6f,
                                            0.9f,
                                            callback
                                        )
                                    } else {
                                        withContext(Dispatchers.Main) {
                                            isGenerating = false
                                            statusText = "Модель не загружена"
                                            responseText = "⚠️ Локальная модель GGUF не загружена в память.\nОткройте приложение LLM и выберите модель GGUF, либо переключитесь на облачные провайдеры (DeepSeek / Groq / OpenRouter)."
                                        }
                                    }
                                }

                                if (didRunInference) {
                                    val cleaned = ThoughtParser.cleanStopTokens(responseBuilder.toString())
                                    val parsedFinal = ThoughtParser.parse(cleaned, isStreaming = false)
                                    // Widget behavior remains unchanged; the dialog separates
                                    // the visible answer from the collapsible reasoning block.
                                    val finalResp = parsedFinal.answerText.ifBlank {
                                        parsedFinal.thinkingText ?: cleaned
                                    }
                                    val finalAnswer = parsedFinal.answerText.ifBlank {
                                        if (parsedFinal.thinkingText == null) cleaned else ""
                                    }
                                    val wasCancelled = cancelRequested.get()

                                    withContext(Dispatchers.Main) {
                                        isGenerating = false
                                        isReasoningStreaming = false
                                        responseReasoning = parsedFinal.thinkingText
                                        if (finalAnswer.isNotBlank()) {
                                            responseText = finalAnswer
                                        }
                                        statusText = if (wasCancelled) "Остановлено" else "Готово"
                                        if (finalResp.isNotBlank()) {
                                            LLMWidgetProvider.updateAllWidgets(
                                                context = context,
                                                query = queryText,
                                                response = finalResp,
                                                modelName = "${provider.displayName} • $modelName"
                                            )
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                if (!cancelRequested.get()) {
                                    withContext(Dispatchers.Main) {
                                        isGenerating = false
                                        statusText = "Ошибка: ${e.message}"
                                        responseText = "⚠️ Ошибка: ${e.message}"
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    enabled = isGenerating || inputText.isNotBlank() || attachedDoc != null,
                    colors = if (isGenerating) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    if (isGenerating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onError
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Остановить")
                    } else {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Отправить")
                    }
                }

                // Размышления не скрываются настройкой Thinking и сворачиваются отдельно от ответа.
                val reasoning = responseReasoning
                if (reasoning != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { isReasoningExpanded = !isReasoningExpanded }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (isReasoningStreaming) "💭 Размышление..." else "💭 Рассуждения",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    if (isReasoningStreaming) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Text(
                                    text = if (isReasoningExpanded) "Свернуть ▲" else "Раскрыть ▼",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (isReasoningExpanded) {
                                SelectionContainer {
                                    Text(
                                        text = reasoning,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                                        lineHeight = 18.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }
                    }
                }

                // Область вывода ответа модели
                if (responseText.isNotBlank() || isGenerating) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 90.dp, max = 280.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            SelectionContainer {
                                Text(
                                    text = responseText.ifBlank { statusText },
                                    style = MaterialTheme.typography.bodyMedium,
                                    lineHeight = 20.sp
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Панель действий: Скопировать, Скачать код, Открыть в приложении
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                FileStorageManager.copyToClipboard(context, responseText)
                                Toast.makeText(context, "Текст скопирован", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_copy),
                                contentDescription = "Скопировать",
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Скопировать", fontSize = 11.sp)
                        }

                        if (codeBlocks.isNotEmpty()) {
                            Button(
                                onClick = {
                                    val block = codeBlocks.first()
                                    val saved = FileStorageManager.saveCodeToDownloads(
                                        context,
                                        block.code,
                                        block.suggestedFilename,
                                        block.language
                                    )
                                    Toast.makeText(context, "📥 Код сохранен: Download/${saved.name}", Toast.LENGTH_LONG).show()
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_download),
                                    contentDescription = "Скачать код",
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Скачать код", fontSize = 11.sp)
                            }
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        TextButton(
                            onClick = { onOpenFullApp(inputText) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text("В чат ➔", fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}
