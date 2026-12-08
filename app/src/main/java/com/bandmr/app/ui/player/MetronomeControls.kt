package com.bandmr.app.ui.player

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.MetronomeSettings
import com.bandmr.app.audio.MetronomeVisual
import com.bandmr.app.audio.PlayerController
import com.bandmr.app.data.MetronomeStyle
import com.bandmr.app.data.SongRhythm
import com.bandmr.app.data.SongRhythmDao
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.rhythm.RhythmStatus
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.ui.components.MetronomeVisualCanvas
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun MetronomeControls(songId: Long, player: PlayerController, playing: Boolean) {
    val dao = remember { Locator.database.songRhythmDao() }
    val rhythm by remember(songId) { dao.observe(songId) }.collectAsState(initial = null)
    val status by Locator.rhythmAnalysis.status.collectAsState()
    val selectedBeatModel by Locator.settings.beatModel.collectAsState(initial = BeatModel.SMALL)
    val metronomeStyle by Locator.settings.metronomeStyle.collectAsState(initial = MetronomeStyle.PENDULUM)
    val beatStates by Locator.beatModels.states.collectAsState()
    val sepState by SepBus.state.collectAsState()
    val saved = rhythm
    val detected = remember(saved?.beatPositions, saved?.downbeatPositions) {
        saved?.beatPositions?.let { BeatGrid.fromPositions(it, saved.downbeatPositions) }
    }
    val analyzedModel = remember(saved?.analyzedModel, detected) {
        if (detected == null) null else BeatModel.findById(saved?.analyzedModel)
    }
    val manualBpm = saved?.manualBpm
    val grid = remember(detected, manualBpm, saved?.anchorFrame) {
        if (manualBpm == null && detected != null) detected else {
            BeatGrid.manual(
                manualBpm ?: BeatGrid.DEFAULT_BPM,
                saved?.anchorFrame ?: detected?.anchorFrame ?: 0,
            )
        }
    }
    val enabled = saved?.clickEnabled ?: false
    val count = saved?.countInBeats ?: 0
    // 이 화면만 볼륨을 바꾸므로 한 번 조절한 뒤에는 화면의 값을 쓴다. 늦게 도착한 저장값이 드래그를 되돌리지 않는다.
    var editedVolume by remember(songId) { mutableStateOf<Int?>(null) }
    val volume = editedVolume ?: saved?.clickVolume ?: SongRhythm.DEFAULT_CLICK_VOLUME
    var editingTempo by remember(songId) { mutableStateOf(false) }
    var editingCountIn by remember(songId) { mutableStateOf(false) }
    var editingStyle by remember(songId) { mutableStateOf(false) }

    val measureNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        SeparationService.measureTempo(Locator.context, songId)
    }

    val songStatus = status[songId]
    val runningSep = sepState as? SepState.Running
    val sepRunning = runningSep != null
    // 서비스가 이 곡의 측정을 시작한 직후에는 분석 상태가 아직 등록되지 않았을 수 있다.
    val analyzingModel = (songStatus as? RhythmStatus.Analyzing)?.model
        ?: selectedBeatModel.takeIf { runningSep?.task == SepTask.TEMPO && runningSep.songId == songId }
    val analyzing = analyzingModel != null
    val beatModelChecking = beatStates[selectedBeatModel] == ModelState.Checking

    fun startMeasure() {
        if (analyzing || sepRunning || beatModelChecking) return
        if (Locator.beatModels.states.value[selectedBeatModel] == ModelState.Checking) return
        if (!Locator.beatModels.isDownloaded(selectedBeatModel)) {
            Locator.rhythmAnalysis.reportUnavailable(songId, selectedBeatModel)
            return
        }
        measureNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun save(edit: suspend SongRhythmDao.() -> Unit) {
        Locator.appScope.launch {
            dao.ensureSong(songId)
            dao.edit()
        }
    }

    LaunchedEffect(songId, grid, enabled, count, volume) {
        player.setMetronome(songId, MetronomeSettings(grid, enabled, count, volume))
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("메트로놈", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { editingTempo = true }) { Text(formatBpm(grid.bpm) + " BPM") }
            Switch(
                checked = enabled,
                onCheckedChange = { value -> save { setClickEnabled(songId, value) } },
                modifier = Modifier.semantics { contentDescription = "재생 중 클릭" },
            )
        }

        RhythmVisual(
            songId = songId,
            player = player,
            style = metronomeStyle,
            barBeats = grid.barBeats,
            animate = playing && (enabled || count > 0),
            onClick = { editingStyle = true },
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("카운트인", Modifier.weight(1f))
            TextButton(onClick = { editingCountIn = true }) { Text(countInLabel(count)) }
        }
        if (enabled || count > 0) {
            Text("클릭 볼륨", style = MaterialTheme.typography.labelMedium)
            Slider(
                value = volume.toFloat(),
                onValueChange = { editedVolume = it.roundToInt() },
                onValueChangeFinished = { editedVolume?.let { value -> save { setClickVolume(songId, value) } } },
                valueRange = 0f..100f,
                modifier = Modifier.semantics { contentDescription = "클릭 볼륨" },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("BPM 측정", style = MaterialTheme.typography.bodyMedium)
                Text(
                    when {
                        analyzingModel != null -> "${analyzingModel.label}로 원곡의 박자를 분석하고 있어요."
                        beatModelChecking -> "BPM 모델 파일을 확인하고 있어요…"
                        runningSep != null && runningSep.task == SepTask.SEPARATION ->
                            "AI 분리가 끝나면 측정할 수 있어요"
                        runningSep != null ->
                            "다른 곡의 BPM을 측정하고 있어요"
                        detected != null && analyzedModel != null && analyzedModel != selectedBeatModel ->
                            "${analyzedModel.label} 측정 · ${selectedBeatModel.label}로 다시 측정할 수 있어요"
                        detected != null && analyzedModel != null ->
                            "${analyzedModel.label} 측정 · ${formatBpm(detected.bpm)} BPM"
                        detected != null ->
                            "자동 측정됨 · ${formatBpm(detected.bpm)} BPM"
                        else ->
                            "${selectedBeatModel.label}로 원곡의 박자를 측정해요"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (analyzing) {
                TextButton(onClick = { SeparationService.cancel(Locator.context) }) { Text("취소") }
            } else {
                TextButton(
                    onClick = { startMeasure() },
                    enabled = !sepRunning && !beatModelChecking,
                ) {
                    Text(if (detected != null) "다시 측정" else "측정")
                }
            }
        }
        if (analyzing || beatModelChecking) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        when (songStatus) {
            is RhythmStatus.ModelUnavailable -> {
                if (songStatus.model == selectedBeatModel && beatStates[selectedBeatModel] != ModelState.Ready) {
                    Text(
                        "설정에서 '${songStatus.model.label}' 모델을 다운로드해 주세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            is RhythmStatus.Failed -> Text(
                songStatus.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            is RhythmStatus.Analyzing, null -> Unit
        }
    }

    if (editingTempo) {
        TempoDialog(
            currentBpm = grid.bpm,
            detectedBpm = detected?.bpm.takeIf { manualBpm != null },
            onDismiss = { editingTempo = false },
            onSave = { bpm, align ->
                val anchor = if (align) player.audibleFrame() else grid.anchorFrame
                save { setManualTempo(songId, bpm, anchor) }
                editingTempo = false
            },
            onRestore = {
                save { setManualTempo(songId, null, null) }
                editingTempo = false
            },
        )
    }
    if (editingCountIn) {
        CountInDialog(
            current = count,
            onSave = { beats ->
                save { setCountIn(songId, beats) }
                editingCountIn = false
            },
            onDismiss = { editingCountIn = false },
        )
    }
    if (editingStyle) {
        MetronomeStyleDialog(
            current = metronomeStyle,
            onSelect = { style ->
                Locator.appScope.launch { Locator.settings.setMetronomeStyle(style) }
                editingStyle = false
            },
            onDismiss = { editingStyle = false },
        )
    }
}

@Composable
private fun CountInDialog(current: Int, onSave: (Int) -> Unit, onDismiss: () -> Unit) {
    val maxBeats = MetronomeSettings.MAX_COUNT_IN_BEATS
    var beats by remember { mutableIntStateOf(current.coerceIn(0, maxBeats)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("카운트인") },
        text = {
            Column {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { beats-- },
                        enabled = beats > 0,
                        modifier = Modifier.semantics { contentDescription = "한 박 줄이기" },
                    ) { Text("−") }
                    Text(countInLabel(beats), style = MaterialTheme.typography.headlineSmall)
                    TextButton(
                        onClick = { beats++ },
                        enabled = beats < maxBeats,
                        modifier = Modifier.semantics { contentDescription = "한 박 늘리기" },
                    ) { Text("+") }
                }
                Slider(
                    value = beats.toFloat(),
                    onValueChange = { beats = it.roundToInt() },
                    valueRange = 0f..maxBeats.toFloat(),
                    steps = maxBeats - 1,
                    modifier = Modifier.semantics { contentDescription = "카운트인 박 수" },
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(beats) }) { Text("저장") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

private fun countInLabel(beats: Int): String = if (beats == 0) "끄기" else beats.toString() + "박"

@Composable
private fun TempoDialog(
    currentBpm: Double,
    detectedBpm: Double?,
    onSave: (Double, Boolean) -> Unit,
    onRestore: () -> Unit,
    onDismiss: () -> Unit,
) {
    var entry by remember { mutableStateOf(formatBpm(currentBpm)) }
    val bpm = entry.trim().toIntOrNull()?.toDouble()?.takeIf { it in BeatGrid.bpmRange }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("BPM 설정") },
        text = {
            Column {
                OutlinedTextField(
                    value = entry,
                    onValueChange = { entry = it },
                    label = { Text("BPM") },
                    isError = entry.isNotBlank() && bpm == null,
                    supportingText = { Text("30–300 BPM") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                TextButton(onClick = { bpm?.let { onSave(it, true) } }, enabled = bpm != null) {
                    Text("현재 위치를 기준 박으로")
                }
                if (detectedBpm != null) {
                    TextButton(onClick = onRestore) { Text("자동 측정값 사용 · " + formatBpm(detectedBpm) + " BPM") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { bpm?.let { onSave(it, false) } }, enabled = bpm != null) { Text("저장") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
private fun MetronomeStyleDialog(
    current: MetronomeStyle,
    onSelect: (MetronomeStyle) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("메트로놈 스타일") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()).selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetronomeStyle.entries.forEach { style ->
                    val selected = style == current
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(style) })
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RadioButton(selected = selected, onClick = null)
                            Column(Modifier.weight(1f)) {
                                Text(style.label, style = MaterialTheme.typography.titleSmall)
                                Text(style.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        val preview = previewVisualFor(style)
                        MetronomeVisualCanvas(
                            style = style,
                            visual = { preview },
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("닫기") } },
    )
}

private fun previewVisualFor(style: MetronomeStyle): MetronomeVisual = when (style) {
    MetronomeStyle.PENDULUM -> MetronomeVisual(beatInBar = 0, beatProgress = 0.69f, count = null)
    MetronomeStyle.TIMELINE -> MetronomeVisual(beatInBar = 0, beatProgress = 0.88f, count = null)
    MetronomeStyle.LAMP -> MetronomeVisual(beatInBar = 0, beatProgress = 0.25f, count = null)
    MetronomeStyle.BOUNCE -> MetronomeVisual(beatInBar = 0, beatProgress = 0.48f, count = null)
    MetronomeStyle.RHYTHM_SCROLL -> MetronomeVisual(beatInBar = 0, beatProgress = 0.10f, count = null)
    MetronomeStyle.CIRCULAR_DIAL -> MetronomeVisual(beatInBar = 1, beatProgress = 0.15f, count = null)
}

@Composable
private fun RhythmVisual(
    songId: Long,
    player: PlayerController,
    style: MetronomeStyle,
    barBeats: Int,
    animate: Boolean,
    onClick: () -> Unit,
) {
    var visual by remember(songId) { mutableStateOf<MetronomeVisual?>(null) }
    val count by remember(songId) { derivedStateOf { visual?.count } }
    val includeScrollBeats = style == MetronomeStyle.RHYTHM_SCROLL
    LaunchedEffect(songId, animate, includeScrollBeats) {
        if (!animate) {
            visual = null
            return@LaunchedEffect
        }
        while (isActive) {
            withFrameNanos { visual = player.metronomeVisual(songId, includeScrollBeats) }
        }
    }
    val accent = MaterialTheme.colorScheme.primary
    Box(
        Modifier
            .fillMaxWidth()
            .height(94.dp)
            .clickable(onClickLabel = "메트로놈 스타일 변경", role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "메트로놈 스타일"
                stateDescription = style.label
            },
        contentAlignment = Alignment.Center,
    ) {
        MetronomeVisualCanvas(style = style, visual = { visual }, modifier = Modifier.matchParentSize(), barBeats = barBeats)
        count?.let {
            Text(it.toString(), Modifier.align(Alignment.BottomEnd), style = MaterialTheme.typography.headlineMedium, color = accent)
        }
    }
}

private fun formatBpm(bpm: Double): String = bpm.roundToInt().toString()
