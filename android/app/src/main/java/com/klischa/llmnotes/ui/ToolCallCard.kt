@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klischa.llmnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klischa.llmnotes.PendingToolApproval
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
fun ActiveToolStatusCard(
    status: String,
    onOpenBrowser: () -> Unit
) {
    val isBrowserActive = status.contains("Браузер") || status.contains("browser_")
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = status,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            if (isBrowserActive) {
                TextButton(
                    onClick = onOpenBrowser,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Text("Открыть 🌐", fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun ToolApprovalCard(
    approval: PendingToolApproval,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onOpenBrowser: () -> Unit = {},
    onApproveSession: () -> Unit = {},
    onApproveFolder: () -> Unit = {}
) {
    val borderColor = if (approval.isHighRisk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val containerColor = if (approval.isHighRisk) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
    }
    var isDetailsExpanded by remember(approval) { mutableStateOf(false) }
    val targetScrollState = rememberScrollState()
    val detailScrollState = rememberScrollState()
    val canExpand = approval.targetDisplay.length > 100 ||
        approval.targetDisplay.count { it == '\n' } >= 3 ||
        approval.detailPreview.length > 140 ||
        approval.detailPreview.count { it == '\n' } >= 4

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.5.dp, borderColor.copy(alpha = 0.7f)),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${approval.riskClassLabel} · ${approval.riskLabel}",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = if (approval.isHighRisk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                if (canExpand) {
                    Text(
                        text = if (isDetailsExpanded) "Свернуть ▲" else "Развернуть ▼",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable { isDetailsExpanded = !isDetailsExpanded }
                            .padding(start = 8.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Подтвердите: ${approval.title}",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
            )
            Spacer(modifier = Modifier.height(6.dp))

            // Путь к файлу или команда Termux в моноширинном блоке
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                SelectionContainer {
                    Text(
                        text = approval.targetDisplay,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (isDetailsExpanded) Modifier.heightIn(max = 180.dp).verticalScroll(targetScrollState)
                                else Modifier
                            )
                            .padding(8.dp),
                        maxLines = if (isDetailsExpanded) Int.MAX_VALUE else 4,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

            if (approval.detailPreview.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                SelectionContainer {
                    Text(
                        text = approval.detailPreview,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (isDetailsExpanded) Modifier.heightIn(max = 220.dp).verticalScroll(detailScrollState)
                                else Modifier
                            ),
                        maxLines = if (isDetailsExpanded) Int.MAX_VALUE else 5,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

            if (approval.call.tool.startsWith("browser_")) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOpenBrowser,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("🌐 Открыть браузер и проверить страницу", fontSize = 11.5.sp)
                }
            }

            if (approval.alwaysConfirm) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "⛔ Команда из чёрного списка: подтверждайте каждое выполнение.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (approval.canGrantSession || approval.canGrantFolder) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Разрешить дальнейшие действия:",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (approval.canGrantSession) {
                        OutlinedButton(
                            onClick = onApproveSession,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Тот же вызов · сессия", fontSize = 11.sp)
                        }
                    }
                    if (approval.canGrantFolder) {
                        OutlinedButton(
                            onClick = onApproveFolder,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("В папке · до конца чата", fontSize = 11.sp)
                        }
                    }
                }
                if (approval.folderPath.isNotBlank()) {
                    Text(
                        text = "Папка: ${approval.folderPath}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onDeny,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("❌ Отклонить", fontSize = 12.sp)
                }
                Button(
                    onClick = onApprove,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = if (approval.isHighRisk) {
                        ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Text("✅ Один раз", fontSize = 12.sp)
                }
            }
        }
    }
}
