package com.bandmr.app.ui.player

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlayerController
import com.bandmr.app.data.AppDesign
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.theme.LocalAppDesign
import kotlinx.coroutines.launch

/** 플레이어 카드 하단 슬라이드 영역의 페이지 순서 */
private enum class TransportToolPage(val label: String) {
    LOOP("구간 반복"),
    METRONOME("메트로놈"),
    COUNT_IN("카운트인"),
}

internal fun isLoopArmedInTrack(loopStartMs: Long?, loopEndMs: Long?, durationMs: Long): Boolean {
    if (!PlaybackLoop.isArmed(loopStartMs, loopEndMs)) return false
    val start = loopStartMs ?: return false
    return durationMs <= 0L || PlaybackLoop.startsInside(start, durationMs)
}

@Composable
internal fun TransportToolDeck(
    songId: Long,
    ctrl: PlayerController,
    isPlaying: Boolean,
    durationMs: Long,
    loopStartMs: Long?,
    loopEndMs: Long?,
    onSetLoopPoint: (isStart: Boolean) -> Unit,
    onClearLoop: () -> Unit,
) {
    val rhythm = rememberRhythmControlState(songId, ctrl)
    val pages = TransportToolPage.entries
    val pagerState = rememberPagerState(pageCount = { pages.size })
    val scope = rememberCoroutineScope()

    val loopActive = isLoopArmedInTrack(loopStartMs, loopEndMs, durationMs)
    val metronomeActive = rhythm.enabled || rhythm.analyzing
    val countInActive = rhythm.count > 0

    fun activeOf(page: TransportToolPage): Boolean = when (page) {
        TransportToolPage.LOOP -> loopActive
        TransportToolPage.METRONOME -> metronomeActive
        TransportToolPage.COUNT_IN -> countInActive
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ToolPageTabs(
            pages = pages,
            selectedIndex = pagerState.targetPage,
            isActive = ::activeOf,
            onSelect = { index ->
                scope.launch { pagerState.animateScrollToPage(index) }
            },
        )

        HorizontalPager(
            state = pagerState,
            pageSpacing = 12.dp,
            verticalAlignment = Alignment.Top,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(),
        ) { pageIndex ->
            when (pages[pageIndex]) {
                TransportToolPage.LOOP -> LoopToolPage(
                    durationMs = durationMs,
                    loopStartMs = loopStartMs,
                    loopEndMs = loopEndMs,
                    onSetLoopPoint = onSetLoopPoint,
                    onClearLoop = onClearLoop,
                )
                TransportToolPage.METRONOME -> MetronomeToolPage(
                    songId = songId,
                    player = ctrl,
                    playing = isPlaying,
                    state = rhythm,
                )
                TransportToolPage.COUNT_IN -> CountInToolPage(
                    songId = songId,
                    player = ctrl,
                    playing = isPlaying,
                    state = rhythm,
                )
            }
        }

        ToolPageIndicator(
            pages = pages,
            selectedIndex = pagerState.targetPage,
            isActive = ::activeOf,
        )
    }
}

@Composable
private fun ToolPageTabs(
    pages: List<TransportToolPage>,
    selectedIndex: Int,
    isActive: (TransportToolPage) -> Boolean,
    onSelect: (Int) -> Unit,
) {
    val design = LocalAppDesign.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(if (design == AppDesign.MONO) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(if (design == AppDesign.MONO) 0.dp else 3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        pages.forEachIndexed { index, page ->
            val selected = index == selectedIndex
            val active = isActive(page)
            Column(
                Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(
                        if (selected && design != AppDesign.MONO) MaterialTheme.colorScheme.primaryContainer
                        else Color.Transparent,
                    )
                    .selectable(
                        selected = selected,
                        role = Role.Tab,
                        onClick = { onSelect(index) },
                    )
                    .semantics {
                        if (active) contentDescription = "${page.label}, 켜짐"
                    }
                    .heightIn(min = 44.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        page.label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        color = when {
                            selected && design != AppDesign.MONO -> MaterialTheme.colorScheme.onPrimaryContainer
                            selected -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (active) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                }
                if (design == AppDesign.MONO) {
                    Box(Modifier.fillMaxWidth().height(2.dp), contentAlignment = Alignment.BottomCenter) {
                        HorizontalDivider(
                            thickness = if (selected) 2.dp else 1.dp,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolPageIndicator(
    pages: List<TransportToolPage>,
    selectedIndex: Int,
    isActive: (TransportToolPage) -> Boolean,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        pages.forEachIndexed { index, page ->
            val selected = index == selectedIndex
            val active = isActive(page)
            Box(
                Modifier
                    .width(if (selected) 18.dp else 6.dp)
                    .height(5.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            selected -> MaterialTheme.colorScheme.primary
                            active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            else -> MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
            )
        }
    }
}

@Composable
private fun LoopToolPage(
    durationMs: Long,
    loopStartMs: Long?,
    loopEndMs: Long?,
    onSetLoopPoint: (isStart: Boolean) -> Unit,
    onClearLoop: () -> Unit,
) {
    val start = loopStartMs
    val end = loopEndMs
    val armed = PlaybackLoop.isArmed(start, end)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LoopPointButton("A", start, "시작 지점", Modifier.weight(1f)) { onSetLoopPoint(true) }
            LoopPointButton("B", end, "끝 지점", Modifier.weight(1f)) { onSetLoopPoint(false) }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                when {
                    armed && start != null && durationMs > 0 && !PlaybackLoop.startsInside(start, durationMs) ->
                        "시작 지점이 곡 길이를 넘어 반복하지 않아요"
                    armed && start != null && end != null ->
                        "${formatTime(start)} – ${formatTime(end)} 구간을 반복해요"
                    start != null && end != null ->
                        "구간은 ${PlaybackLoop.MIN_GAP_MS / 1000.0}초 이상이어야 해요"
                    start != null ->
                        "끝 지점을 지정하면 반복이 시작돼요"
                    end != null ->
                        "시작 지점을 지정하면 반복이 시작돼요"
                    else ->
                        "반복할 위치에서 A와 B를 눌러 주세요"
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = if (start != null && end != null && !armed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onClearLoop, enabled = start != null || end != null) { Text("해제") }
        }
    }
}

@Composable
private fun LoopPointButton(label: String, timeMs: Long?, hint: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.small,
        color = if (timeMs != null) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (timeMs != null) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(timeMs?.let { formatTime(it) } ?: hint, style = MaterialTheme.typography.labelMedium)
        }
    }
}
