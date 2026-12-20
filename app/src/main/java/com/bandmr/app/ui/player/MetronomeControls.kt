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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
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
import com.bandmr.app.ui.components.StatusBadge
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/**
 * 메트로놈·카운트인 설정과 BPM 측정 상태를 한 곳에 모아 둔다.
 * 슬라이드 페이지가 화면 밖에 있어도 엔진의 메트로놈 설정과 다이얼로그·권한 요청이 끊기지 않게
 * 페이저 바깥([rememberRhythmControlState])에서 관찰하고 반영한다.
 */
@Stable
internal data class RhythmControlState(
    val grid: BeatGrid,
    val metronomeStyle: MetronomeStyle,
    val enabled: Boolean,
    val count: Int,
    val volume: Int,
    val subdivision: Int,
    val analyzing: Boolean,
    val measureError: String?,
    val onToggleClick: (Boolean) -> Unit,
    val onStepBpm: (Int) -> Unit,
    val onSetCountIn: (Int) -> Unit,
    val onSetSubdivision: (Int) -> Unit,
    val onVolumeChange: (Int) -> Unit,
    val onVolumeCommit: () -> Unit,
    val onEditTempo: () -> Unit,
    val onEditStyle: () -> Unit,
)

private sealed interface RhythmLoadState {
    data object Loading : RhythmLoadState
    data class Loaded(val rhythm: SongRhythm?) : RhythmLoadState
}

/** Room이 방출할 때마다 새 ByteArray 인스턴스가 생기므로 내용 기반 동등성으로 키를 안정화한다. */
private class AnalysisBytesKey(val beats: ByteArray?, val downbeats: ByteArray?) {
    override fun equals(other: Any?): Boolean = other is AnalysisBytesKey &&
        beats.contentEquals(other.beats) && downbeats.contentEquals(other.downbeats)

    override fun hashCode(): Int =
        31 * (beats?.contentHashCode() ?: 0) + (downbeats?.contentHashCode() ?: 0)
}

internal fun shouldClearPendingManualBpm(
    pendingManualBpm: Double?,
    pendingEditEpoch: Long,
    completedEpoch: Long,
    savedManualBpm: Double?,
    inFlightTempoSaves: Int,
): Boolean {
    if (pendingManualBpm == null || inFlightTempoSaves > 0) return false
    if (savedManualBpm == pendingManualBpm) return true
    return savedManualBpm == null && completedEpoch > pendingEditEpoch
}

@Composable
internal fun rememberRhythmControlState(songId: Long, player: PlayerController): RhythmControlState {
    val dao = remember { Locator.database.songRhythmDao() }
    val saveMutex = remember(songId) { Mutex() }
    var inFlightTempoSaves by remember(songId) { mutableIntStateOf(0) }
    val rhythmLoad by remember(songId) {
        dao.observe(songId).map<SongRhythm?, RhythmLoadState> { RhythmLoadState.Loaded(it) }
    }.collectAsState(initial = RhythmLoadState.Loading)
    val rhythmLoaded = rhythmLoad is RhythmLoadState.Loaded
    val saved = (rhythmLoad as? RhythmLoadState.Loaded)?.rhythm
    val songStatus by remember(songId) {
        Locator.rhythmAnalysis.status.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.rhythmAnalysis.status.value[songId])
    val selectedBeatModel by Locator.settings.beatModel.collectAsState(initial = BeatModel.SMALL)
    val metronomeStyle by Locator.settings.metronomeStyle.collectAsState(initial = MetronomeStyle.PENDULUM)
    // 서비스가 이 곡의 측정을 시작한 직후에는 분석 상태가 아직 등록되지 않았을 수 있다.
    val measuringThisSong by remember(songId) {
        SepBus.state.map { state ->
            val running = state as? SepState.Running
            running?.task == SepTask.TEMPO && running.songId == songId
        }.distinctUntilChanged()
    }.collectAsState(
        initial = (SepBus.state.value as? SepState.Running)?.let {
            it.task == SepTask.TEMPO && it.songId == songId
        } == true,
    )
    val completedEpoch by remember(songId) {
        Locator.rhythmAnalysis.completedEpoch.map { it[songId] ?: 0L }.distinctUntilChanged()
    }.collectAsState(initial = Locator.rhythmAnalysis.completedEpoch.value[songId] ?: 0L)
    val analysisKey = AnalysisBytesKey(saved?.beatPositions, saved?.downbeatPositions)
    val detected = remember(analysisKey) {
        analysisKey.beats?.let { BeatGrid.fromPositions(it, analysisKey.downbeats) }
    }
    // 빠른 ±1 BPM 연타 중 이전 Room 값이 되돌리지 않게 확정 전 수동 BPM을 유지한다.
    var pendingManualBpm by remember(songId) { mutableStateOf<Double?>(null) }
    var pendingEditEpoch by remember(songId) { mutableLongStateOf(completedEpoch) }
    LaunchedEffect(saved?.manualBpm, pendingManualBpm, pendingEditEpoch, completedEpoch, inFlightTempoSaves) {
        if (shouldClearPendingManualBpm(
                pendingManualBpm = pendingManualBpm,
                pendingEditEpoch = pendingEditEpoch,
                completedEpoch = completedEpoch,
                savedManualBpm = saved?.manualBpm,
                inFlightTempoSaves = inFlightTempoSaves,
            )
        ) {
            pendingManualBpm = null
        }
    }
    val manualBpm = pendingManualBpm ?: saved?.manualBpm
    val grid = remember(detected, manualBpm, saved?.anchorFrame) {
        if (manualBpm == null && detected != null) detected else {
            BeatGrid.manual(
                manualBpm ?: BeatGrid.DEFAULT_BPM,
                saved?.anchorFrame ?: detected?.anchorFrame ?: 0,
            )
        }
    }
    val enabled = saved?.clickEnabled ?: false
    // 이 화면만 카운트인·볼륨·분할을 바꾸므로 한 번 조절한 뒤에는 화면의 값을 쓴다. 늦게 도착한 저장값이 빠른 탭·드래그를 되돌리지 않는다.
    var editedCount by remember(songId) { mutableStateOf<Int?>(null) }
    val count = clampCountInBeats(editedCount ?: saved?.countInBeats ?: 0)
    var editedVolume by remember(songId) { mutableStateOf<Int?>(null) }
    val volume = editedVolume ?: saved?.clickVolume ?: SongRhythm.DEFAULT_CLICK_VOLUME
    var editedSubdivision by remember(songId) { mutableStateOf<Int?>(null) }
    val subdivision = BeatGrid.normalizeSubdivision(editedSubdivision ?: saved?.subdivision ?: SongRhythm.DEFAULT_SUBDIVISION)
    var editingTempo by remember(songId) { mutableStateOf(false) }
    var editingStyle by remember(songId) { mutableStateOf(false) }

    val measureNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        SeparationService.measureTempo(Locator.context, songId)
    }

    val analyzing = songStatus is RhythmStatus.Analyzing || measuringThisSong

    fun startMeasure() {
        if (analyzing || SepBus.state.value is SepState.Running) return
        val beatState = Locator.beatModels.states.value[selectedBeatModel]
        if (beatState == ModelState.Checking || beatState is ModelState.Downloading) return
        if (!Locator.beatModels.isDownloaded(selectedBeatModel)) {
            Locator.rhythmAnalysis.reportUnavailable(songId, selectedBeatModel)
            return
        }
        Locator.rhythmAnalysis.clearError(songId)
        measureNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun save(edit: suspend SongRhythmDao.() -> Unit) {
        Locator.appScope.launch {
            saveMutex.withLock {
                dao.ensureSong(songId)
                dao.edit()
            }
        }
    }

    fun saveTempo(edit: suspend SongRhythmDao.() -> Unit) {
        inFlightTempoSaves++
        Locator.appScope.launch {
            try {
                saveMutex.withLock {
                    val committedEpoch = Locator.rhythmAnalysis.withWriteLock(songId) {
                        dao.ensureSong(songId)
                        dao.edit()
                    }
                    pendingEditEpoch = committedEpoch
                }
            } finally {
                inFlightTempoSaves--
            }
        }
    }

    LaunchedEffect(songId, rhythmLoaded, grid, enabled, count, volume, subdivision) {
        if (!rhythmLoaded) return@LaunchedEffect
        player.setMetronome(songId, MetronomeSettings(grid, enabled, count, volume, subdivision))
    }

    if (editingTempo) {
        TempoDialog(
            songId = songId,
            currentBpm = grid.bpm,
            detected = detected,
            manualOverride = manualBpm != null,
            analyzedModelId = saved?.analyzedModel,
            selectedBeatModel = selectedBeatModel,
            songStatus = songStatus,
            completedEpoch = completedEpoch,
            onDismiss = {
                if (songStatus is RhythmStatus.ModelUnavailable) Locator.rhythmAnalysis.clearError(songId)
                editingTempo = false
            },
            onSave = { bpm, align ->
                val anchor = if (align) player.audibleFrame() else grid.anchorFrame
                Locator.rhythmAnalysis.clearError(songId)
                pendingManualBpm = bpm
                pendingEditEpoch = completedEpoch
                saveTempo { setManualTempo(songId, bpm, anchor) }
                editingTempo = false
            },
            onRestore = {
                Locator.rhythmAnalysis.clearError(songId)
                pendingManualBpm = null
                saveTempo { setManualTempo(songId, null, null) }
                editingTempo = false
            },
            onStartMeasure = ::startMeasure,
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

    return RhythmControlState(
        grid = grid,
        metronomeStyle = metronomeStyle,
        enabled = enabled,
        count = count,
        volume = volume,
        subdivision = subdivision,
        analyzing = analyzing,
        measureError = (songStatus as? RhythmStatus.Failed)?.message.takeUnless { analyzing },
        onToggleClick = { value -> save { setClickEnabled(songId, value) } },
        onStepBpm = { delta ->
            val next = stepBpm(grid.bpm, delta)
            if (next != grid.bpm) {
                Locator.rhythmAnalysis.clearError(songId)
                pendingManualBpm = next
                pendingEditEpoch = completedEpoch
                val anchor = grid.anchorFrame
                saveTempo { setManualTempo(songId, next, anchor) }
            }
        },
        onSetCountIn = { beats ->
            val clamped = clampCountInBeats(beats)
            if (clamped != count) {
                editedCount = clamped
                save { setCountIn(songId, clamped) }
            }
        },
        onSetSubdivision = { value ->
            val normalized = BeatGrid.normalizeSubdivision(value)
            if (normalized != subdivision) {
                editedSubdivision = normalized
                save { setSubdivision(songId, normalized) }
            }
        },
        onVolumeChange = { editedVolume = it.coerceIn(0, 100) },
        onVolumeCommit = { editedVolume?.let { value -> save { setClickVolume(songId, value) } } },
        onEditTempo = { editingTempo = true },
        onEditStyle = { editingStyle = true },
    )
}

@Composable
internal fun MetronomeToolPage(
    songId: Long,
    player: PlayerController,
    playing: Boolean,
    state: RhythmControlState,
) {
    val visual = remember(songId) { mutableStateOf<MetronomeVisual?>(null) }
    val countIn = remember(songId) { derivedStateOf { visual.value?.count } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val bpmInt = state.grid.bpm.roundToInt()
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AdjustButton("−", "BPM 1 낮추기", enabled = bpmInt > BeatGrid.bpmRange.start.toInt()) {
                    state.onStepBpm(-1)
                }
                TempoLabel(
                    bpm = bpmInt,
                    analyzing = state.analyzing,
                    countIn = { countIn.value },
                    onClick = state.onEditTempo,
                    modifier = Modifier.weight(1f),
                )
                AdjustButton("+", "BPM 1 높이기", enabled = bpmInt < BeatGrid.bpmRange.endInclusive.toInt()) {
                    state.onStepBpm(1)
                }
            }
            Switch(
                checked = state.enabled,
                onCheckedChange = state.onToggleClick,
                modifier = Modifier.semantics { contentDescription = "메트로놈 켜기" },
            )
        }

        RhythmVisual(
            songId = songId,
            player = player,
            visual = visual,
            style = state.metronomeStyle,
            barBeats = state.grid.barBeats,
            animate = playing && (state.enabled || state.count > 0),
            clickEnabled = state.enabled,
            onClick = state.onEditStyle,
        )

        if (state.analyzing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        state.measureError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (state.enabled) {
            SubdivisionControl(
                subdivision = state.subdivision,
                onSelect = state.onSetSubdivision,
            )
            ClickVolumeControl(
                volume = state.volume,
                onVolumeChange = state.onVolumeChange,
                onVolumeCommit = state.onVolumeCommit,
            )
        }
    }
}

@Composable
internal fun CountInToolPage(
    songId: Long,
    player: PlayerController,
    playing: Boolean,
    state: RhythmControlState,
) {
    var activeCountBeat by remember(songId) { mutableStateOf<Int?>(null) }
    val observeCountIn = playing && state.count > 0
    LaunchedEffect(songId, observeCountIn) {
        if (!observeCountIn) {
            activeCountBeat = null
            return@LaunchedEffect
        }
        while (isActive) {
            val beat = player.countInBeat(songId)
            if (beat == null) {
                activeCountBeat = null
                break
            }
            activeCountBeat = beat.takeIf { it > 0 }
            delay(COUNT_IN_POLL_MS)
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            COUNT_IN_PRESETS.forEach { preset ->
                val selected = state.count == preset
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.small)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { state.onSetCountIn(preset) },
                        ),
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp)) {
                        Text(countInLabel(preset), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AdjustButton("−", "한 박 줄이기", enabled = state.count > 0) {
                state.onSetCountIn(state.count - 1)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        countInLabel(state.count),
                        style = MaterialTheme.typography.titleMedium,
                        color = if (state.count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    activeCountBeat?.let { beat ->
                        StatusBadge("카운트 $beat", active = true)
                    }
                }
                Text(
                    "${formatBpm(state.grid.bpm)} BPM 기준",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AdjustButton("+", "한 박 늘리기", enabled = state.count < MetronomeSettings.MAX_COUNT_IN_BEATS) {
                state.onSetCountIn(state.count + 1)
            }
        }

        if (state.count > 0) {
            ClickVolumeControl(
                volume = state.volume,
                onVolumeChange = state.onVolumeChange,
                onVolumeCommit = state.onVolumeCommit,
            )
        }

        Text(
            if (state.count > 0) {
                "재생을 시작하면 ${formatBpm(state.grid.bpm)} BPM으로 ${state.count}박을 먼저 세어요"
            } else {
                "재생 시작 전에 박자를 미리 세고 들어갈 수 있어요"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SubdivisionControl(
    subdivision: Int,
    onSelect: (Int) -> Unit,
) {
    val active = BeatGrid.normalizeSubdivision(subdivision)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("박자 분할", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Text(
                subdivisionDescription(active),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SUBDIVISION_PRESETS.forEach { preset ->
                val selected = active == preset
                val description = subdivisionDescription(preset)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.small)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelect(preset) },
                        )
                        .semantics { contentDescription = description },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
                        Text(
                            subdivisionLabel(preset),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClickVolumeControl(
    volume: Int,
    onVolumeChange: (Int) -> Unit,
    onVolumeCommit: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("클릭 볼륨", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Text(
                "$volume%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = volume.toFloat(),
            onValueChange = { onVolumeChange(it.roundToInt()) },
            onValueChangeFinished = onVolumeCommit,
            valueRange = 0f..100f,
            modifier = Modifier.semantics { contentDescription = "클릭 볼륨" },
        )
    }
}

private val COUNT_IN_PRESETS = listOf(0, 2, 4, 8)
private val SUBDIVISION_PRESETS = listOf(1, 2, 3, 4)
private const val COUNT_IN_POLL_MS = 33L

internal fun clampCountInBeats(beats: Int): Int = beats.coerceIn(0, MetronomeSettings.MAX_COUNT_IN_BEATS)

internal fun stepBpm(currentBpm: Double, delta: Int): Double =
    (currentBpm.roundToInt() + delta).toDouble().coerceIn(BeatGrid.bpmRange)

internal fun countInLabel(beats: Int): String = if (beats <= 0) "끄기" else "${beats}박"

internal fun subdivisionLabel(subdivision: Int): String = when (BeatGrid.normalizeSubdivision(subdivision)) {
    2 -> "8분"
    3 -> "셋잇단"
    4 -> "16분"
    else -> "정박"
}

internal fun subdivisionDescription(subdivision: Int): String = when (BeatGrid.normalizeSubdivision(subdivision)) {
    2 -> "8분음표"
    3 -> "셋잇단음표"
    4 -> "16분음표"
    else -> "4분음표"
}

private fun formatBpm(bpm: Double): String = bpm.roundToInt().toString()

@Composable
private fun TempoDialog(
    songId: Long,
    currentBpm: Double,
    detected: BeatGrid?,
    manualOverride: Boolean,
    analyzedModelId: String?,
    selectedBeatModel: BeatModel,
    songStatus: RhythmStatus?,
    completedEpoch: Long,
    onSave: (Double, Boolean) -> Unit,
    onRestore: () -> Unit,
    onStartMeasure: () -> Unit,
    onDismiss: () -> Unit,
) {
    val beatState by remember(selectedBeatModel) {
        Locator.beatModels.states.map { it[selectedBeatModel] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.beatModels.states.value[selectedBeatModel])
    val runningSep by remember {
        SepBus.state.map { state ->
            (state as? SepState.Running)?.let { it.songId to it.task }
        }.distinctUntilChanged()
    }.collectAsState(
        initial = (SepBus.state.value as? SepState.Running)?.let { it.songId to it.task },
    )
    val analyzedModel = remember(analyzedModelId, detected) {
        if (detected == null) null else BeatModel.findById(analyzedModelId)
    }
    val beatModelChecking = beatState == ModelState.Checking
    val beatModelDownloading = beatState as? ModelState.Downloading
    val beatModelReady = beatState == ModelState.Ready
    val runningSepTask = runningSep?.second
    val analyzingModel = (songStatus as? RhythmStatus.Analyzing)?.model
        ?: selectedBeatModel.takeIf { runningSep?.second == SepTask.TEMPO && runningSep?.first == songId }
    val analyzing = analyzingModel != null
    val sepRunning = runningSepTask != null

    var entry by remember { mutableStateOf(formatBpm(currentBpm)) }
    LaunchedEffect(currentBpm, detected, manualOverride, completedEpoch) {
        entry = formatBpm(currentBpm)
    }
    val bpm = entry.trim().toIntOrNull()?.toDouble()?.takeIf { it in BeatGrid.bpmRange }
    val changed = bpm != null && bpm.roundToInt() != currentBpm.roundToInt()
    val detectedBpm = detected?.bpm.takeIf { manualOverride }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("BPM 설정") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = entry,
                    onValueChange = { entry = it },
                    label = { Text("BPM") },
                    isError = entry.isNotBlank() && bpm == null,
                    supportingText = { Text("30–300 BPM") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Column {
                    TextButton(onClick = { bpm?.let { onSave(it, true) } }, enabled = bpm != null) {
                        Text("현재 위치를 기준 박으로")
                    }
                    if (detectedBpm != null) {
                        TextButton(onClick = onRestore) { Text("자동 측정값 사용 · " + formatBpm(detectedBpm) + " BPM") }
                    }
                }
                HorizontalDivider()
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
                                beatModelDownloading != null ->
                                    "${selectedBeatModel.label} 모델을 다운로드하고 있어요 · ${(beatModelDownloading.progress * 100).toInt()}%"
                                runningSepTask == SepTask.SEPARATION ->
                                    "AI 분리가 끝나면 측정할 수 있어요"
                                sepRunning ->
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
                            onClick = onStartMeasure,
                            enabled = !sepRunning && !beatModelChecking && beatModelDownloading == null,
                        ) {
                            Text(if (detected != null) "다시 측정" else "측정")
                        }
                    }
                }
                when {
                    analyzing || beatModelChecking -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    beatModelDownloading != null -> LinearProgressIndicator(
                        progress = { beatModelDownloading.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (!analyzing) {
                    when (songStatus) {
                        is RhythmStatus.ModelUnavailable -> {
                            if (songStatus.model == selectedBeatModel && !beatModelReady && beatModelDownloading == null) {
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
            }
        },
        confirmButton = {
            TextButton(
                onClick = { bpm?.let { onSave(it, false) } },
                enabled = changed,
            ) { Text("저장") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("닫기") } },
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

/**
 * BPM 표시. 카운트인 동안에는 같은 자리에 세는 숫자를 크게 보여 준다(시각화를 가리거나 줄이지 않는다).
 * [countIn]은 여기서 읽어, 숫자가 바뀔 때 이 표시만 다시 그린다.
 */
@Composable
private fun TempoLabel(
    bpm: Int,
    analyzing: Boolean,
    countIn: () -> Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = countIn()
    Box(
        modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = "BPM 설정", role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 숫자를 보여 줄 때도 자리를 지켜 높이가 바뀌지 않게 한다.
        Column(
            Modifier.alpha(if (count == null) 1f else 0f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "$bpm BPM",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (analyzing) "측정 중…" else "눌러서 설정",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        count?.let {
            Text(
                it.toString(),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RhythmVisual(
    songId: Long,
    player: PlayerController,
    visual: MutableState<MetronomeVisual?>,
    style: MetronomeStyle,
    barBeats: Int,
    animate: Boolean,
    clickEnabled: Boolean,
    onClick: () -> Unit,
) {
    val includeScrollBeats = style == MetronomeStyle.RHYTHM_SCROLL
    LaunchedEffect(songId, animate, clickEnabled, includeScrollBeats) {
        if (!animate) {
            visual.value = null
            return@LaunchedEffect
        }
        while (isActive) {
            val drawn = withFrameNanos {
                player.metronomeVisual(songId, includeScrollBeats).also { visual.value = it }
            }
            if (drawn == null && !clickEnabled && player.countInBeat(songId) == null) break
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(78.dp)
            .clickable(onClickLabel = "메트로놈 스타일 변경", role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "메트로놈 스타일"
                stateDescription = style.label
            },
        contentAlignment = Alignment.Center,
    ) {
        MetronomeVisualCanvas(style = style, visual = { visual.value }, modifier = Modifier.matchParentSize(), barBeats = barBeats)
    }
}
