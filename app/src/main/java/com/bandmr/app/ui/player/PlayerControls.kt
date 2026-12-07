package com.bandmr.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.bandmr.app.R
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.data.AppDesign
import com.bandmr.app.data.Stem
import com.bandmr.app.ui.components.SectionHeading
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.theme.LocalAppDesign
import kotlin.math.roundToInt

@Composable
internal fun TransportCard(
    isPlaying: Boolean,
    durationMs: Long,
    posMs: Long,
    dragging: Boolean,
    dragPosMs: Float,
    onDraggingChange: (Boolean) -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkip: (Long) -> Unit,
    onPlayPause: () -> Unit,
    loopStartMs: Long?,
    loopEndMs: Long?,
    waveformPeaks: FloatArray?,
    onSetLoopPoint: (isStart: Boolean) -> Unit,
    onClearLoop: () -> Unit,
    onStop: (() -> Unit)? = null,
    pendingPlay: Boolean = false,
) {
    val design = LocalAppDesign.current
    val showPause = isPlaying || pendingPlay
    StudioPanel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("플레이어", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            if (onStop != null) TextButton(onClick = onStop) { Text("정지") }
            val status = when {
                isPlaying -> "재생 중"
                pendingPlay -> "재생 준비 중"
                else -> "일시정지"
            }
            StatusBadge(status, active = isPlaying)
        }
        val peaks = waveformPeaks
        if (peaks != null && peaks.isNotEmpty()) {
            WaveformBar(
                peaks = peaks,
                durationMs = durationMs,
                posMs = posMs,
                dragging = dragging,
                dragPosMs = dragPosMs,
                loopStartMs = loopStartMs,
                loopEndMs = loopEndMs,
                onDraggingChange = onDraggingChange,
                onDrag = onDrag,
                onDragEnd = onDragEnd,
                onSeek = onSeek,
            )
        } else {
            Box(Modifier.fillMaxWidth().height(112.dp), contentAlignment = Alignment.Center) {
                Slider(
                    value = when {
                        dragging -> dragPosMs
                        durationMs > 0 -> posMs.toFloat().coerceIn(0f, durationMs.toFloat())
                        else -> 0f
                    },
                    onValueChange = {
                        if (!dragging) onDraggingChange(true)
                        onDrag(it)
                    },
                    onValueChangeFinished = onDragEnd,
                    valueRange = 0f..maxOf(1f, durationMs.toFloat()),
                    modifier = Modifier.semantics { contentDescription = "재생 위치" },
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                formatTime(if (dragging) dragPosMs.toLong() else posMs),
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(formatTime(durationMs), style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 264.dp
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (compact) {
                    Column {
                        SkipControl(R.drawable.ic_replay_10, "10초 뒤로") { onSkip(-PlaybackSkip.LARGE_MS) }
                        SkipControl(R.drawable.ic_replay_5, "5초 뒤로") { onSkip(-PlaybackSkip.SMALL_MS) }
                    }
                } else {
                    SkipControl(R.drawable.ic_replay_10, "10초 뒤로") { onSkip(-PlaybackSkip.LARGE_MS) }
                    SkipControl(R.drawable.ic_replay_5, "5초 뒤로") { onSkip(-PlaybackSkip.SMALL_MS) }
                }
                FilledIconButton(
                    onClick = onPlayPause,
                    modifier = Modifier.size(72.dp),
                    shape = when (design) {
                        AppDesign.AMP -> MaterialTheme.shapes.small
                        AppDesign.AURORA -> MaterialTheme.shapes.large
                        else -> CircleShape
                    },
                ) {
                    Icon(
                        painterResource(if (showPause) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = if (showPause) "일시정지" else "재생",
                        modifier = Modifier.size(32.dp),
                    )
                }
                if (compact) {
                    Column {
                        SkipControl(R.drawable.ic_forward_10, "10초 앞으로") { onSkip(PlaybackSkip.LARGE_MS) }
                        SkipControl(R.drawable.ic_forward_5, "5초 앞으로") { onSkip(PlaybackSkip.SMALL_MS) }
                    }
                } else {
                    SkipControl(R.drawable.ic_forward_5, "5초 앞으로") { onSkip(PlaybackSkip.SMALL_MS) }
                    SkipControl(R.drawable.ic_forward_10, "10초 앞으로") { onSkip(PlaybackSkip.LARGE_MS) }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        val start = loopStartMs
        val end = loopEndMs
        val armed = PlaybackLoop.isArmed(start, end)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("구간 반복", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(onClick = onClearLoop, enabled = start != null || end != null) { Text("해제") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LoopPointButton("A", start, "시작 지점", Modifier.weight(1f)) { onSetLoopPoint(true) }
            LoopPointButton("B", end, "끝 지점", Modifier.weight(1f)) { onSetLoopPoint(false) }
        }
        Text(
            when {
                armed && start != null && durationMs > 0 && !PlaybackLoop.startsInside(start, durationMs) -> "시작 지점이 곡 길이를 넘어 반복하지 않아요"
                armed && start != null && end != null -> "${formatTime(start)} – ${formatTime(end)} 구간을 반복해요"
                start != null && end != null -> "구간은 ${PlaybackLoop.MIN_GAP_MS / 1000.0}초 이상이어야 해요"
                start != null -> "끝 지점을 지정하면 반복이 시작돼요"
                end != null -> "시작 지점을 지정하면 반복이 시작돼요"
                else -> "반복할 위치에서 A와 B를 눌러 주세요"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (start != null && end != null && !armed) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SkipControl(@androidx.annotation.DrawableRes icon: Int, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(icon), contentDescription = description)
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
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(timeMs?.let { formatTime(it) } ?: hint, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun PlayerTabs(
    selected: Int,
    exporting: Boolean = false,
    showExport: Boolean = true,
    onSelect: (Int) -> Unit,
) {
    val design = LocalAppDesign.current
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (design == AppDesign.MONO) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(if (design == AppDesign.MONO) 0.dp else 4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val labels = if (showExport) listOf("믹서", "연습 도구", if (exporting) "저장 중…" else "저장")
        else listOf("믹서", "연습 도구")
        labels.forEachIndexed { index, label ->
            val active = selected == index
            Column(
                Modifier.weight(1f).clip(MaterialTheme.shapes.small)
                    .background(if (active && design != AppDesign.MONO) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent)
                    .selectable(selected = active, role = Role.Tab, onClick = { onSelect(index) })
                    .heightIn(min = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    label,
                    Modifier.padding(horizontal = 4.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = when {
                        active && design != AppDesign.MONO -> MaterialTheme.colorScheme.onPrimary
                        active -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (design == AppDesign.MONO) {
                    Box(Modifier.fillMaxWidth().height(3.dp), contentAlignment = Alignment.BottomCenter) {
                        HorizontalDivider(
                            thickness = if (active) 3.dp else 1.dp,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun StemCard(
    separated: Boolean,
    stems: List<Stem>,
    fourStem: Boolean,
    stemGainsPacked: Long,
    onToggle: (Stem, Boolean) -> Unit,
    onLevel: (Stem, Int) -> Unit,
    onLevelDone: (Stem) -> Unit,
    onResetLevels: () -> Unit,
    vocalRemovalControls: (@Composable () -> Unit)? = null,
) {
    StudioPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionHeading(
                if (separated) "나만의 믹스" else "제거할 소리",
                if (separated) "0%는 음소거, 100%는 원래 볼륨이에요" else "선택한 소리를 실시간으로 줄여요",
                Modifier.weight(1f),
            )
            if (separated) TextButton(onClick = onResetLevels) { Text("초기화") }
        }
        if (separated) {
            stems.forEachIndexed { index, stem ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                val percent = Stem.percentOf(stemGainsPacked, stem)
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StemIcon(stem, active = percent > 0)
                        Text(Stem.labelFor(stem, fourStem), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        StatusBadge(
                            if (percent == 0) "음소거" else "$percent%",
                            active = percent > 0,
                        )
                    }
                    Slider(
                        value = percent.toFloat(),
                        onValueChange = { onLevel(stem, it.toInt()) },
                        onValueChangeFinished = { onLevelDone(stem) },
                        valueRange = 0f..Stem.GAIN_FULL.toFloat(),
                        modifier = Modifier.semantics { contentDescription = "${Stem.labelFor(stem, fourStem)} 볼륨" },
                    )
                }
            }
        } else {
            val muteMask = Stem.muteMaskFromPacked(stemGainsPacked)
            Stem.entries.forEachIndexed { index, stem ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                val enabled = !stem.aiOnly
                val checked = muteMask and stem.bit != 0
                Row(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle(stem, it) })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StemIcon(stem, active = checked && enabled)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stem.label, style = MaterialTheme.typography.titleSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            stem.dspHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                }
                if (stem == Stem.VOCAL && checked) vocalRemovalControls?.invoke()
            }
            Text("빠른 제거는 주변 악기 소리에도 영향을 줄 수 있어요. 정교한 조절이 필요하면 AI 분리를 사용해 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun VocalRemovalStrength(value: Float, onChange: (Float) -> Unit, onChangeFinished: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("보컬 제거 강도", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                Text("${(value * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = value,
                onValueChange = onChange,
                onValueChangeFinished = onChangeFinished,
                valueRange = 0f..1f,
                modifier = Modifier.semantics { contentDescription = "보컬 제거 강도" },
            )
            Text("낮게 설정할수록 반주 손상이 적어요", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StemIcon(stem: Stem, active: Boolean) {
    val icon = when (stem) {
        Stem.VOCAL -> R.drawable.ic_stem_vocal
        Stem.DRUMS -> R.drawable.ic_stem_drums
        Stem.BASS -> R.drawable.ic_stem_bass
        Stem.GUITAR -> R.drawable.ic_stem_guitar
        Stem.PIANO -> R.drawable.ic_stem_piano
        Stem.OTHER -> R.drawable.ic_stem_other
    }
    Surface(
        modifier = Modifier.size(38.dp),
        shape = MaterialTheme.shapes.small,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp)) }
    }
}

@Composable
internal fun PitchCard(
    semitones: Int,
    onChange: (Int) -> Unit,
    onSlide: (Int) -> Unit = onChange,
    onSlideEnd: (() -> Unit)? = null,
    showOctave: Boolean = false,
) {
    StudioPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionHeading("키 조절", "나에게 편한 음역으로 연습해요", Modifier.weight(1f))
            TextButton(onClick = { onChange(0) }, enabled = semitones != 0) { Text("초기화") }
        }
        Text(
            if (semitones == 0) "원곡 키" else "${if (semitones > 0) "+" else ""}$semitones 반음",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            AdjustButton("−", "키 한 반음 낮추기", semitones > -12) { onChange((semitones - 1).coerceIn(-12, 12)) }
            Slider(
                value = semitones.toFloat(),
                onValueChange = { onSlide(it.roundToInt()) },
                onValueChangeFinished = onSlideEnd,
                valueRange = -12f..12f,
                steps = 23,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "키 조절" },
                colors = SliderDefaults.colors(inactiveTickColor = MaterialTheme.colorScheme.outlineVariant),
            )
            AdjustButton("+", "키 한 반음 높이기", semitones < 12) { onChange((semitones + 1).coerceIn(-12, 12)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (showOctave) {
                TextButton(onClick = { onChange(semitones - 12) }, enabled = semitones >= 0) { Text("−1 옥타브") }
                TextButton(onClick = { onChange(semitones + 12) }, enabled = semitones <= 0) { Text("+1 옥타브") }
            } else {
                Text("−12 반음", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("+12 반음", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun SpeedCard(
    speed: Float,
    onChange: (Float) -> Unit,
    onSlide: (Float) -> Unit = onChange,
    onSlideEnd: (() -> Unit)? = null,
    showExportHint: Boolean = true,
) {
    StudioPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionHeading("재생 속도", "어려운 구간은 천천히 익혀 보세요", Modifier.weight(1f))
            TextButton(onClick = { onChange(PlaybackSpeed.DEFAULT) }, enabled = speed != PlaybackSpeed.DEFAULT) { Text("초기화") }
        }
        Text(PlaybackSpeed.formatLabel(speed), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            AdjustButton("−", "재생 속도 낮추기", speed > PlaybackSpeed.MIN) { onChange(PlaybackSpeed.step(speed, -1)) }
            Slider(
                value = speed,
                onValueChange = onSlide,
                onValueChangeFinished = onSlideEnd,
                valueRange = PlaybackSpeed.MIN..PlaybackSpeed.MAX,
                steps = PlaybackSpeed.sliderSteps,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "재생 속도" },
                colors = SliderDefaults.colors(inactiveTickColor = MaterialTheme.colorScheme.outlineVariant),
            )
            AdjustButton("+", "재생 속도 높이기", speed < PlaybackSpeed.MAX) { onChange(PlaybackSpeed.step(speed, 1)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { onChange(PlaybackSpeed.MIN) }) { Text("0.25×") }
            TextButton(onClick = { onChange(PlaybackSpeed.DEFAULT) }) { Text("1× 원속도") }
            TextButton(onClick = { onChange(PlaybackSpeed.MAX) }) { Text("2×") }
        }
        val hint = if (showExportHint) "음정은 유지돼요. 저장할 때는 원래 속도로 내보내요." else "음정은 유지돼요."
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AdjustButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = description }) {
            Text(label, style = MaterialTheme.typography.titleLarge)
        }
    }
}
