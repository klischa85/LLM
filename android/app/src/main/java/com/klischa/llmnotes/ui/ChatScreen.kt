@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.browser.AgentBrowserEngine
import com.klischa.llmnotes.ChatMessage
import com.klischa.llmnotes.LLMViewModel
import com.klischa.llmnotes.VoiceInput
import com.klischa.llmnotes.api.LLMProviderType
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
fun ChatScreen(
    viewModel: LLMViewModel,
    onSelectModelClick: () -> Unit,
    onAttachFileClick: () -> Unit = {},
    onImportSkillFileClick: () -> Unit = {},
    onRequestTermuxPermissionClick: () -> Unit = {},
    onOpenStoragePermissionClick: () -> Unit = {}
) {
    val uiState = viewModel.uiState.collectAsState().value
    val browserState = AgentBrowserEngine.state.collectAsState().value
    val context = LocalContext.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val coroutineScope = rememberCoroutineScope()
    val voiceInput = remember { VoiceInput(context.applicationContext, coroutineScope) }
    val voiceState = voiceInput.state.collectAsState().value
    DisposableEffect(Unit) {
        voiceInput.onFinalText = { text ->
            val current = viewModel.uiState.value.inputText
            viewModel.updateInputText(if (current.isBlank()) text else current.trimEnd() + " " + text)
        }
        onDispose { voiceInput.stop() }
    }
    val recordAudioPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voiceInput.start("ru")
        else Toast.makeText(context, "Нужно разрешение на микрофон", Toast.LENGTH_SHORT).show()
    }

    var chatSearchQuery by remember { mutableStateOf("") }
    var pendingRollbackMessage by remember { mutableStateOf<ChatMessage?>(null) }

    // Диалог подтверждения отмены отправленного сообщения и отката чата до этого момента
    val rollbackTarget = pendingRollbackMessage
    if (rollbackTarget != null) {
        val targetIndex = uiState.messages.indexOfFirst { it.id == rollbackTarget.id }
        val affectedCount = if (targetIndex >= 0) uiState.messages.size - targetIndex else 0
        RollbackConfirmDialog(
            message = rollbackTarget,
            affectedCount = affectedCount,
            onConfirm = { restoreToInput ->
                viewModel.rollbackToMessage(rollbackTarget.id, restoreToInput = restoreToInput)
                pendingRollbackMessage = null
                Toast.makeText(context, "Чат откачен", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pendingRollbackMessage = null }
        )
    }

    // Диалог настройки облачных провайдеров
    if (uiState.isProviderDialogVisible) {
        ProviderSettingsDialog(
            uiState = uiState,
            viewModel = viewModel,
            onDismiss = { viewModel.setProviderDialogVisible(false) }
        )
    }

    // Диалог настройки Режима Агента (файлы телефона и Termux RUN_COMMAND)
    // Persistent todo list for the currently selected chat.
    if (uiState.isTodoSheetVisible) {
        TodoSheet(
            todos = uiState.todos,
            onDismiss = { viewModel.setTodoSheetVisible(false) }
        )
    }

    if (uiState.isAgentDialogVisible) {
        AgentSettingsDialog(
            uiState = uiState,
            viewModel = viewModel,
            onRequestTermuxPermissionClick = onRequestTermuxPermissionClick,
            onOpenStoragePermissionClick = onOpenStoragePermissionClick,
            onDismiss = { viewModel.setAgentDialogVisible(false) }
        )
    }

    // Диалог управления скиллами (Agent Skills / SKILL.md)
    if (uiState.isSkillsDialogVisible) {
        SkillsDialog(
            uiState = uiState,
            viewModel = viewModel,
            onImportSkillFileClick = onImportSkillFileClick,
            onDismiss = { viewModel.setSkillsDialogVisible(false) }
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.width(310.dp)
            ) {
                // Заголовок боковой шторки
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "История диалогов",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    IconButton(
                        onClick = {
                            viewModel.createNewChat()
                            coroutineScope.launch { drawerState.close() }
                        }
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Новый диалог")
                    }
                }

                HorizontalDivider()

                // Поиск по названию диалогов
                OutlinedTextField(
                    value = chatSearchQuery,
                    onValueChange = { chatSearchQuery = it },
                    placeholder = { Text("Поиск диалога...", fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp),
                    singleLine = true
                )

                // Список диалогов
                val filteredSessions = if (chatSearchQuery.isBlank()) {
                    uiState.chatSessions
                } else {
                    uiState.chatSessions.filter { it.title.contains(chatSearchQuery, ignoreCase = true) }
                }

                val sessionDateFormat = remember { SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()) }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filteredSessions, key = { it.id }) { session ->
                        val isSelected = session.id == uiState.currentChatId
                        val timeStr = sessionDateFormat.format(Date(session.updatedAt))

                        NavigationDrawerItem(
                            label = {
                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                    Text(
                                        text = session.title,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        )
                                    )
                                    Text(
                                        text = timeStr,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                            },
                            selected = isSelected,
                            onClick = {
                                viewModel.selectChat(session.id)
                                coroutineScope.launch { drawerState.close() }
                            },
                            badge = {
                                IconButton(
                                    onClick = { viewModel.deleteChat(session.id) },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Удалить диалог",
                                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            },
                            modifier = Modifier.padding(vertical = 2.dp),
                            colors = NavigationDrawerItemDefaults.colors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                            )
                        )
                    }
                }

                // Кнопка создания нового диалога внизу шторки
                Button(
                    onClick = {
                        viewModel.createNewChat()
                        coroutineScope.launch { drawerState.close() }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Новый диалог")
                }
            }
        }
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { coroutineScope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = "Меню диалогов")
                        }
                    },
                    title = {
                        Column {
                            val currentTitle = uiState.chatSessions.find { it.id == uiState.currentChatId }?.title ?: "LLM"
                            Text(
                                text = currentTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                            val modelDisplayName = if (uiState.providerSelected) {
                                "${uiState.providerType.displayName} • ${uiState.openCodeSelectedModel}"
                            } else {
                                "Провайдер не выбран"
                            }
                            Text(
                                text = modelDisplayName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.setTodoSheetVisible(true) }) {
                            Text(text = "✅", fontSize = 16.sp)
                        }

                        // Настройки режима агента (файлы на телефоне и Termux)
                        IconButton(onClick = { viewModel.setAgentDialogVisible(true) }) {
                            Surface(
                                shape = CircleShape,
                                color = if (uiState.agentModeEnabled) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    Color.Transparent
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "🤖",
                                        fontSize = 16.sp
                                    )
                                }
                            }
                        }

                        // Выбор облачного провайдера
                        IconButton(onClick = { viewModel.setProviderDialogVisible(true) }) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Провайдер LLM",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }

                        // Кнопка настройки системного промпта
                        IconButton(onClick = { viewModel.toggleSystemPromptExpanded() }) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = "Системный промпт",
                                tint = if (uiState.isSystemPromptExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }

                        // Очистить историю диалога
                        if (uiState.messages.isNotEmpty()) {
                            IconButton(onClick = { viewModel.clearChat() }) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Очистить чат"
                                )
                            }
                        }

                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                )
            }
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .imePadding()
            ) {
                // 1. Панель параметров системного промпта
                AnimatedVisibility(visible = uiState.isSystemPromptExpanded) {
                    SystemPromptCard(uiState, viewModel)
                }

                // 2. Информационная плашка статуса модели и производительности
                DeviceStatusStrip(uiState)

                // 2.5. Панель быстрого управления: Режим размышления (Вкл/Выкл), Скиллы, Браузер, Провайдер, Агент
                QuickControlsBar(
                    uiState = uiState,
                    browserState = browserState,
                    onToggleThinking = { viewModel.toggleThinkingEnabled() },
                    onToggleExecutionMode = { viewModel.toggleExecutionMode() },
                    onOpenSkills = { viewModel.setSkillsDialogVisible(true) },
                    onOpenBrowser = { viewModel.setBrowserVisible(true) },
                    onOpenProviders = { viewModel.setProviderDialogVisible(true) },
                    onOpenAgent = { viewModel.setAgentDialogVisible(true) }
                )

                // 3. Область сообщений чата
                ChatList(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    uiState = uiState,
                    onSelectModelClick = onSelectModelClick,
                    onOpenProviderSettings = { viewModel.setProviderDialogVisible(true) },
                    onRollbackClick = { pendingRollbackMessage = it }
                )

                // 3.5. Интерактивная карточка подтверждения опасных действий агента (файлы, браузер, Termux)
                val approval = uiState.pendingToolApproval
                if (approval != null) {
                    ToolApprovalCard(
                        approval = approval,
                        onApprove = { viewModel.approveToolCall() },
                        onDeny = { viewModel.denyToolCall() },
                        onOpenBrowser = { viewModel.setBrowserVisible(true) },
                        onApproveSession = { viewModel.approveToolCallForSession() },
                        onApproveFolder = { viewModel.approveToolCallForFolder() }
                    )
                } else if (!uiState.activeToolStatus.isNullOrBlank()) {
                    ActiveToolStatusCard(
                        status = uiState.activeToolStatus.orEmpty(),
                        onOpenBrowser = { viewModel.setBrowserVisible(true) }
                    )
                }

                // 4. Панель быстрых подсказок (телеметрия, саммари, задачи)
                QuickPromptChips(
                    isReady = uiState.isReadyToChat,
                    onChipClick = { type -> viewModel.insertNotePrompt(type) }
                )

                // 5. Поле ввода сообщения, очередь дополнений и кнопки отправки/очереди/остановки
                ChatInputBar(
                    uiState = uiState,
                    onInputTextChange = { viewModel.updateInputText(it) },
                    onSendClick = { viewModel.sendMessage() },
                    onSendEnter = { viewModel.sendMessage() },
                    onEnqueueClick = { viewModel.enqueueFollowUp() },
                    onStopClick = { viewModel.stopGeneration() },
                    onAttachFileClick = onAttachFileClick,
                    onRemoveAttachmentClick = { viewModel.clearAttachment() },
                    onEditQueuedItem = { viewModel.editQueuedFollowUp(it) },
                    onRemoveQueuedItem = { viewModel.removeQueuedFollowUp(it) },
                    onClearQueue = { viewModel.clearQueuedFollowUps() },
                    onSendNextQueuedNow = { viewModel.sendNextQueuedNow() },
                    voiceState = voiceState,
                    onVoiceClick = {
                        if (voiceState.isRecording || voiceState.isPreparing) {
                            voiceInput.stop()
                        } else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            voiceInput.start("ru")
                        } else {
                            recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                )
            }
        }
        }

        // Полноценный встроенный интерактивный браузер агента (монтируется ТОЛЬКО при открытии!)
        if (uiState.isBrowserVisible) {
            AgentBrowserOverlay(
                browserState = browserState,
                isAgentGenerating = uiState.isGenerating,
                onClose = { viewModel.setBrowserVisible(false) },
                onStopAgent = { viewModel.stopGeneration() },
                onSelectSearchEngine = { viewModel.setBrowserSearchEngine(it) },
                onToggleIncognito = { viewModel.setBrowserIncognitoMode(it) },
                onToggleDesktopMode = { viewModel.setBrowserDesktopMode(it) },
                onClearCookies = { viewModel.clearBrowserData() },
                onAttachScreenshotToChat = { viewModel.attachBrowserScreenshotToChat() },
                onAttachTextToChat = { viewModel.attachBrowserTextToChat() }
            )
        }

        // Невидимый фоновый веб-чат DeepSeek: страница живёт постоянно,
        // чтобы сообщения уходили программно, без прыжков в полноэкранный сайт.
        // Полноэкранный экран монтируется отдельно и только для входа/капчи.
        if (uiState.providerSelected && uiState.providerType == LLMProviderType.DEEPSEEK_WEB && !uiState.isDeepSeekWebVisible) {
            DeepSeekHiddenHost()
        }

        // Встроенный веб-чат DeepSeek (провайдер без API-ключа)
        if (uiState.isDeepSeekWebVisible) {
            DeepSeekWebScreen(
                seedPrompt = uiState.deepSeekWebSeedPrompt,
                onSaveAnswer = { viewModel.saveDeepSeekWebAnswer(it) },
                onClose = { viewModel.setDeepSeekWebVisible(false) },
                onReturnToChat = { viewModel.returnToChatFromWeb() },
                toolLoopEnabled = uiState.deepSeekToolLoopEnabled,
                enabledTools = uiState.deepSeekEnabledTools,
                executionMode = uiState.executionMode,
                systemPrefix = buildDeepSeekSystemPrefix(
                    skillsEnabled = uiState.deepSeekSkillsEnabled,
                    skills = uiState.skills,
                    userPrompt = uiState.deepSeekWebSeedPrompt,
                    termuxStatus = uiState.termuxStatus,
                    searchEngine = uiState.browserSearchEngine,
                    executionMode = uiState.executionMode
                )
            )
        }
    }
}
