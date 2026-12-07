package com.bandmr.app.ui.rehearsal

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.bandmr.app.data.Stem
import com.bandmr.app.rehearsal.RoomCommand
import com.bandmr.app.rehearsal.RoomPlayback
import com.bandmr.app.separation.StemLayout
import com.bandmr.app.ui.player.PitchCard
import com.bandmr.app.ui.player.PlayerTabs
import com.bandmr.app.ui.player.SpeedCard
import com.bandmr.app.ui.player.StemCard
import com.bandmr.app.ui.player.TransportCard

@Composable
internal fun RoomControls(
    state: RoomPlayback,
    waveformPeaks: FloatArray? = null,
    send: (RoomCommand) -> Unit,
) {
    if (state.preparing) {
        Text(
            "메인폰에서 재생을 준비하고 있어요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (state.failed) {
        Text(
            "메인폰의 음원을 열지 못했어요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    val canPause = state.playing || state.pendingPlay
    val playPauseEnabled = canPause || state.canStartPlayback
    if (!playPauseEnabled) {
        Text(
            "메인폰에서 합주방 화면을 열면 재생할 수 있어요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    var dragging by remember { mutableStateOf(false) }
    var dragPosMs by remember { mutableFloatStateOf(0f) }
    TransportCard(
        isPlaying = state.playing,
        durationMs = state.durationMs,
        posMs = state.positionMs,
        dragging = dragging,
        dragPosMs = dragPosMs,
        onDraggingChange = { dragging = it },
        onDrag = { dragPosMs = it },
        onDragEnd = {
            if (dragging) send(RoomCommand.Seek(dragPosMs.toLong()))
            dragging = false
        },
        onSeek = { send(RoomCommand.Seek(it)) },
        onSkip = { delta ->
            dragging = false
            send(RoomCommand.Skip(delta))
        },
        onPlayPause = { send(if (canPause) RoomCommand.Pause else RoomCommand.Play) },
        loopStartMs = state.loopStartMs,
        loopEndMs = state.loopEndMs,
        waveformPeaks = waveformPeaks,
        onSetLoopPoint = { isStart ->
            val position = if (dragging) dragPosMs.toLong() else state.positionMs
            send(RoomCommand.LoopPoint(isStart, position))
        },
        onClearLoop = { send(RoomCommand.ClearLoop) },
        pendingPlay = state.pendingPlay,
        playPauseEnabled = playPauseEnabled,
    )

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    PlayerTabs(selected = selectedTab, showExport = false, onSelect = { selectedTab = it })
    if (selectedTab == 0) {
        val layout = when (state.mixStems) {
            4 -> StemLayout.FOUR
            6 -> StemLayout.SIX
            else -> null
        }
        val stems = layout?.displayStems ?: Stem.entries
        val pendingLevels = remember(layout) { mutableStateMapOf<Stem, Int>() }
        val previewLevels = pendingLevels.entries.fold(state.stemGainsPacked) { packed, (stem, level) ->
            Stem.withPercent(packed, stem, level)
        }
        StemCard(
            separated = layout != null,
            stems = stems,
            fourStem = layout == StemLayout.FOUR,
            stemGainsPacked = previewLevels,
            onToggle = { stem, checked -> send(RoomCommand.StemLevel(stem, if (checked) 0 else Stem.GAIN_FULL)) },
            onLevel = { stem, percent -> pendingLevels[stem] = percent },
            onLevelDone = { stem ->
                pendingLevels.remove(stem)?.let { send(RoomCommand.StemLevel(stem, it)) }
            },
            onResetLevels = {
                pendingLevels.clear()
                send(RoomCommand.ResetLevels)
            },
        )
    } else {
        var pitchPreview by remember { mutableStateOf<Int?>(null) }
        var speedPreview by remember { mutableStateOf<Float?>(null) }
        PitchCard(
            semitones = pitchPreview ?: state.semitones,
            onChange = {
                pitchPreview = null
                send(RoomCommand.Pitch(it))
            },
            onSlide = { pitchPreview = it },
            onSlideEnd = {
                pitchPreview?.let { send(RoomCommand.Pitch(it)) }
                pitchPreview = null
            },
            showOctave = true,
            onStep = {
                pitchPreview = null
                send(RoomCommand.PitchStep(it))
            },
        )
        SpeedCard(
            speed = speedPreview ?: state.speed,
            onChange = {
                speedPreview = null
                send(RoomCommand.Speed(it))
            },
            onSlide = { speedPreview = it },
            onSlideEnd = {
                speedPreview?.let { send(RoomCommand.Speed(it)) }
                speedPreview = null
            },
            showExportHint = false,
            onStep = {
                speedPreview = null
                send(RoomCommand.SpeedStep(it))
            },
        )
    }
}
