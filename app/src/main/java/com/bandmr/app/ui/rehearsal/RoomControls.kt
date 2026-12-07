package com.bandmr.app.ui.rehearsal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.data.Stem
import com.bandmr.app.rehearsal.RoomCommand
import com.bandmr.app.rehearsal.RoomPlayback
import com.bandmr.app.separation.StemLayout
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.components.StudioPanel
import kotlin.math.roundToInt

@Composable
internal fun RoomControls(state: RoomPlayback, send: (RoomCommand) -> Unit) {
    StudioPanel {
        if (state.preparing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text("메인폰에서 재생을 준비하고 있어요.")
        }
        if (state.failed) {
            Text("메인폰의 음원을 열지 못했어요.", color = MaterialTheme.colorScheme.error)
        }
        val playing = state.playing || state.pendingPlay
        var dragPosition by remember { mutableStateOf<Float?>(null) }
        val position = dragPosition?.toLong() ?: state.positionMs
        Text("${formatTime(position)} / ${formatTime(state.durationMs)}", style = MaterialTheme.typography.titleMedium)
        Slider(
            value = position.toFloat(),
            onValueChange = { dragPosition = it },
            onValueChangeFinished = {
                dragPosition?.let { send(RoomCommand.Seek(it.toLong())) }
                dragPosition = null
            },
            valueRange = 0f..state.durationMs.coerceAtLeast(1).toFloat(),
            enabled = state.durationMs > 0,
            modifier = Modifier.semantics { contentDescription = "재생 위치" },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { send(if (playing) RoomCommand.Pause else RoomCommand.Play) },
                modifier = Modifier.weight(1f),
            ) { Text(if (playing) "일시정지" else "재생") }
            OutlinedButton(onClick = { send(RoomCommand.Stop) }, modifier = Modifier.weight(1f)) { Text("정지") }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedButton(onClick = { send(RoomCommand.LoopPoint(true, position)) }, enabled = state.durationMs > 0) {
                Text(state.loopStartMs?.let { "A ${formatTime(it)}" } ?: "A 찍기")
            }
            OutlinedButton(onClick = { send(RoomCommand.LoopPoint(false, position)) }, enabled = state.durationMs > 0) {
                Text(state.loopEndMs?.let { "B ${formatTime(it)}" } ?: "B 찍기")
            }
            TextButton(
                onClick = { send(RoomCommand.ClearLoop) },
                enabled = state.loopStartMs != null || state.loopEndMs != null,
            ) { Text("해제") }
        }
        val start = state.loopStartMs
        val end = state.loopEndMs
        if (PlaybackLoop.isArmed(start, end)) {
            Text("A–B 반복 중", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        } else if (start != null && end != null) {
            Text("A와 B 사이를 0.5초 이상 띄워 주세요.", style = MaterialTheme.typography.bodySmall)
        }
    }
    StudioPanel {
        Text("키 · 배속", style = MaterialTheme.typography.titleMedium)
        RoomSlider(
            label = "키",
            value = state.semitones.toFloat(),
            range = -12f..12f,
            steps = 23,
            format = { "${it.roundToInt()} 반음" },
            change = { send(RoomCommand.Pitch(it.roundToInt())) },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(
                onClick = { send(RoomCommand.Pitch(state.semitones - 12)) },
                enabled = state.semitones >= 0,
            ) { Text("−1 옥타브") }
            TextButton(onClick = { send(RoomCommand.Pitch(0)) }, enabled = state.semitones != 0) { Text("원곡 키") }
            TextButton(
                onClick = { send(RoomCommand.Pitch(state.semitones + 12)) },
                enabled = state.semitones <= 0,
            ) { Text("+1 옥타브") }
        }
        RoomSlider(
            label = "배속",
            value = state.speed,
            range = PlaybackSpeed.MIN..PlaybackSpeed.MAX,
            steps = PlaybackSpeed.sliderSteps,
            format = PlaybackSpeed::formatMultiplier,
            change = { send(RoomCommand.Speed(it)) },
        )
    }
    StudioPanel {
        if (state.mixStems > 0) {
            Text("악기 볼륨", style = MaterialTheme.typography.titleMedium)
            val layout = if (state.mixStems == 4) StemLayout.FOUR else StemLayout.SIX
            layout.displayStems.forEach { stem ->
                RoomSlider(
                    label = Stem.labelFor(stem, layout == StemLayout.FOUR),
                    value = Stem.percentOf(state.stemGainsPacked, stem).toFloat(),
                    range = 0f..100f,
                    format = { "${it.roundToInt()}%" },
                    change = { send(RoomCommand.StemLevel(stem, it.roundToInt())) },
                )
            }
        } else {
            Text("제거할 소리", style = MaterialTheme.typography.titleMedium)
            Text("악기별 볼륨을 조절하려면 메인폰에서 곡을 AI 분리해 주세요.", style = MaterialTheme.typography.bodySmall)
            Stem.entries.filterNot { it.aiOnly }.forEach { stem ->
                val checked = Stem.percentOf(state.stemGainsPacked, stem) == 0
                Row(
                    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                        send(RoomCommand.StemLevel(stem, if (it) 0 else Stem.GAIN_FULL))
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stem.label)
                    Checkbox(checked, onCheckedChange = null)
                }
            }
        }
    }
}

@Composable
private fun RoomSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    format: (Float) -> String,
    change: (Float) -> Unit,
) {
    var dragValue by remember { mutableStateOf<Float?>(null) }
    val current = dragValue ?: value
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(format(current), color = MaterialTheme.colorScheme.primary)
    }
    Slider(
        value = current,
        onValueChange = { dragValue = it },
        onValueChangeFinished = {
            dragValue?.let(change)
            dragValue = null
        },
        valueRange = range,
        steps = steps,
        modifier = Modifier.semantics { contentDescription = label },
    )
}
