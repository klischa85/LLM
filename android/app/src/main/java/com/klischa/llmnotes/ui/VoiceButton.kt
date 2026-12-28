package com.klischa.llmnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Кнопка микрофона для поля ввода: запускает/останавливает голосовой ввод. */
@Composable
fun VoiceMicButton(
    isRecording: Boolean,
    isPreparing: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp
) {
    val active = isRecording || isPreparing
    IconButton(
        onClick = onClick,
        enabled = enabled || active,
        modifier = modifier
            .size(size)
            .background(
                when {
                    active -> MaterialTheme.colorScheme.error
                    enabled -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                CircleShape
            )
    ) {
        when {
            isPreparing -> Text(text = "…", fontSize = 14.sp, color = MaterialTheme.colorScheme.onError)
            isRecording -> Text(text = "⏹", fontSize = 14.sp, color = MaterialTheme.colorScheme.onError)
            else -> Text(
                text = "🎤",
                fontSize = 14.sp,
                color = if (enabled) MaterialTheme.colorScheme.onSecondaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
        }
    }
}
