package com.family.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.*
import com.family.tv.data.Channel
import com.family.tv.data.EpgProgram
import com.family.tv.data.SubtitleSize
import kotlinx.coroutines.delay

private fun livePreviewRowKey(ch: Channel): String =
    "${ch.section}_${ch.name}_${ch.url}_${ch.seriesId}"

private fun tryRequestPreviewFocus(requester: FocusRequester): Boolean = try {
    requester.requestFocus()
} catch (_: IllegalStateException) {
    false
}

private suspend fun requestPreviewFocusBounded(
    maxAttempts: Int = 8,
    delayMs: Long = 25L,
    requesterProvider: () -> FocusRequester?,
): Boolean {
    repeat(maxAttempts) { attempt ->
        withFrameNanos { }
        val requester = requesterProvider()
        if (requester != null && tryRequestPreviewFocus(requester)) {
            return true
        }
        if (attempt + 1 < maxAttempts) {
            delay(delayMs)
        }
    }
    return false
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LiveTvScreen(
    session: LivePlaybackSession,
    currentChannel: Channel,
    epgMap: Map<String, List<EpgProgram>>,
    strings: AppStrings,
    subtitleSize: SubtitleSize,
    onSetSubtitleSize: (SubtitleSize) -> Unit,
    onTuneChannel: (Channel) -> Unit,
    onEnterFullscreen: (Channel) -> Unit,
    onSwitchChannel: (Int) -> Unit,
    onBack: () -> Unit,
) {
    val isPreview = !session.isFullscreen
    val listState = rememberLazyListState()
    val rowFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }
    val currentRowKey = livePreviewRowKey(currentChannel)

    val programs = epgMap[currentChannel.url].orEmpty()
    val nowProgram = programs.getOrNull(0)
    val nextProgram = programs.getOrNull(1)
    val fullscreenEpgSubtitle = nowProgram?.let { "${it.title} (${it.startTime}–${it.endTime})" }

    // Parent preview owns Back; fullscreen Back is handled by PlayerScreen.
    BackHandler(enabled = isPreview) {
        onBack()
    }

    // Scroll current channel row into view and focus it when entering or returning to preview.
    LaunchedEffect(isPreview) {
        if (!isPreview || session.channels.isEmpty()) return@LaunchedEffect
        val targetIdx = session.channels
            .indexOfFirst { livePreviewRowKey(it) == currentRowKey }
            .coerceAtLeast(0)
        val targetRowKey = livePreviewRowKey(session.channels[targetIdx])
        val isVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == targetIdx }
        if (!isVisible) {
            runCatching { listState.scrollToItem(targetIdx) }.fold(onSuccess = {}, onFailure = {})
        }
        requestPreviewFocusBounded { rowFocusRequesters[targetRowKey] }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0E1015))
            .then(if (isPreview) Modifier.testTag("live_preview") else Modifier),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(if (isPreview) 24.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(if (isPreview) 20.dp else 0.dp),
        ) {
            if (isPreview) {
                Column(
                    modifier = Modifier
                        .width(320.dp)
                        .fillMaxHeight()
                        .background(Color(0xFF151821), RoundedCornerShape(18.dp))
                        .padding(16.dp),
                ) {
                    Text(
                        text = session.listTitle,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = strings.livePreviewHint,
                        fontSize = 12.sp,
                        color = Color(0xFF8E95A5),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    Spacer(Modifier.height(12.dp))

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .testTag("live_preview_channels"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(
                            items = session.channels,
                            key = { _, ch -> livePreviewRowKey(ch) },
                        ) { index, ch ->
                            val rowKey = livePreviewRowKey(ch)
                            val isSelected = rowKey == currentRowKey
                            val rowFocus = remember(rowKey) { FocusRequester() }
                            var isFocused by remember(rowKey) { mutableStateOf(false) }

                            DisposableEffect(rowKey, rowFocus) {
                                rowFocusRequesters[rowKey] = rowFocus
                                onDispose {
                                    if (rowFocusRequesters[rowKey] === rowFocus) {
                                        rowFocusRequesters.remove(rowKey)
                                    }
                                }
                            }

                            Surface(
                                onClick = {
                                    if (isSelected) {
                                        onEnterFullscreen(ch)
                                    } else {
                                        onTuneChannel(ch)
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(rowFocus)
                                    .onFocusChanged { state ->
                                        isFocused = state.isFocused
                                    },
                                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
                                colors = ClickableSurfaceDefaults.colors(
                                    containerColor = when {
                                        isFocused -> MaterialTheme.colorScheme.primary
                                        isSelected -> Color(0xFF283149)
                                        else -> Color(0xFF1B2030)
                                    },
                                    focusedContainerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = if (isFocused) Color(0xFF0B0D12) else Color.White,
                                    focusedContentColor = Color(0xFF0B0D12),
                                ),
                                border = ClickableSurfaceDefaults.border(
                                    focusedBorder = Border(
                                        BorderStroke(2.dp, Color.White),
                                        shape = RoundedCornerShape(12.dp),
                                    ),
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "${index + 1}",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isFocused) Color(0xFF0B0D12).copy(alpha = 0.75f) else Color(0xFF8E95A5),
                                        modifier = Modifier.widthIn(min = 24.dp),
                                    )
                                    Text(
                                        text = ch.name,
                                        fontSize = 15.sp,
                                        fontWeight = if (isSelected || isFocused) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isSelected) {
                                        Text(
                                            text = "●",
                                            fontSize = 10.sp,
                                            color = if (isFocused) Color(0xFF0B0D12) else Color(0xFFEF4444),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            key("live_player_column") {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(if (isPreview) 14.dp else 0.dp),
                ) {
                    key("live_player_slot") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .then(
                                    if (isPreview) {
                                        Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .border(1.dp, Color(0xFF2B3245), RoundedCornerShape(16.dp))
                                    } else {
                                        Modifier
                                    }
                                ),
                        ) {
                            PlayerScreen(
                                channel = currentChannel,
                                subtitleOverride = fullscreenEpgSubtitle,
                                strings = strings,
                                subtitleSize = subtitleSize,
                                onSetSubtitleSize = onSetSubtitleSize,
                                onSwitchChannel = onSwitchChannel,
                                onBack = onBack,
                                embedded = isPreview,
                            )
                        }
                    }

                    if (isPreview) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF151821), RoundedCornerShape(16.dp))
                                .border(1.dp, Color(0xFF262C3D), RoundedCornerShape(16.dp))
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = currentChannel.name,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = currentChannel.group,
                                        fontSize = 13.sp,
                                        color = Color(0xFF8E95A5),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = strings.pressOkFullscreen,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF93C5FD),
                                    modifier = Modifier
                                        .background(Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }

                            if (nowProgram == null && nextProgram == null) {
                                Text(
                                    text = strings.noGuideAvailable,
                                    fontSize = 14.sp,
                                    color = Color(0xFF8E95A5),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                if (nowProgram != null) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "${strings.nowPlayingTag}:",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF93C5FD),
                                        )
                                        Text(
                                            text = "${nowProgram.title} (${nowProgram.startTime}–${nowProgram.endTime})",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (nextProgram != null) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "${strings.upNextTag}:",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF9AA1B2),
                                        )
                                        Text(
                                            text = "${nextProgram.title} (${nextProgram.startTime}–${nextProgram.endTime})",
                                            fontSize = 13.sp,
                                            color = Color(0xFFD1D5DB),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
