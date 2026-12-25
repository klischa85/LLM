package com.klischa.llmnotes.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Draws a compact scrollbar above a [LazyListState]-backed list.
 *
 * Lazy lists do not expose their full content height, so the thumb uses the
 * average item pitch of the currently visible items, including spacing. This
 * keeps the indicator useful for chat messages with different heights without
 * another dependency.
 */
internal fun Modifier.chatScrollbar(
    state: LazyListState,
    thumbColor: Color,
    trackColor: Color,
): Modifier = drawWithContent {
    drawContent()

    val layout = state.layoutInfo
    val viewportHeight = (layout.viewportEndOffset - layout.viewportStartOffset).toFloat()
    val visibleItems = layout.visibleItemsInfo
    val totalItems = layout.totalItemsCount
    if (viewportHeight <= 0f || totalItems <= 0 || visibleItems.isEmpty()) {
        return@drawWithContent
    }

    val averageItemHeight = visibleItems.sumOf { it.size }.toFloat() / visibleItems.size.toFloat()
    if (averageItemHeight <= 0f) return@drawWithContent

    // There are N - 1 gaps between N messages when the list uses Arrangement.spacedBy.
    val itemSpacing = layout.mainAxisItemSpacing.toFloat().coerceAtLeast(0f)
    val estimatedItemPitch = averageItemHeight + itemSpacing
    val estimatedContentHeight = averageItemHeight * totalItems.toFloat() +
        itemSpacing * (totalItems - 1).toFloat()
    if (estimatedContentHeight <= viewportHeight) return@drawWithContent

    val trackHeight = viewportHeight
    val trackTop = 0f
    val trackWidth = 4.dp.toPx()
    val minThumbHeight = 32.dp.toPx().coerceAtMost(trackHeight)
    val thumbHeight = (trackHeight / estimatedContentHeight * trackHeight)
        .coerceIn(minThumbHeight, trackHeight)

    val firstVisible = visibleItems.first()
    val scrollPosition = (estimatedItemPitch * firstVisible.index.toFloat() -
        firstVisible.offset.toFloat())
        .coerceAtLeast(0f)
    val maxThumbOffset = (trackHeight - thumbHeight).coerceAtLeast(0f)
    val thumbOffset = (scrollPosition / estimatedContentHeight * trackHeight)
        .coerceIn(0f, maxThumbOffset)

    val left = size.width - trackWidth - 2.dp.toPx()
    val cornerRadius = CornerRadius(trackWidth / 2f)
    drawRoundRect(
        color = trackColor,
        topLeft = Offset(left, trackTop),
        size = Size(trackWidth, trackHeight),
        cornerRadius = cornerRadius,
    )
    drawRoundRect(
        color = thumbColor,
        topLeft = Offset(left, trackTop + thumbOffset),
        size = Size(trackWidth, thumbHeight),
        cornerRadius = cornerRadius,
    )
}
