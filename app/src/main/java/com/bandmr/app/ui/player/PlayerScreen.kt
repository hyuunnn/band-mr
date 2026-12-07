package com.bandmr.app.ui.player

import android.Manifest
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.data.Stem
import com.bandmr.app.export.Exporter
import com.bandmr.app.export.ExportStatus
import com.bandmr.app.playback.PlaybackService
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.rehearsal.roomHostSlot
import com.bandmr.app.separation.StemLayout
import com.bandmr.app.separation.Tier
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.PlayerHeading
import com.bandmr.app.ui.components.SectionHeading
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.rehearsal.RoomHostStatusText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun PlayerScreen(songId: Long, onLibrary: () -> Unit, onOpenRoom: () -> Unit) {
    val songs = remember(songId) { Locator.songDao.observe(songId) }
    val songState = rememberPlayerSongState(songId, songs)
    val song = (songState as? PlayerSongState.Ready)?.song
    val scope = rememberCoroutineScope()
    val ctrl = remember { Locator.playerController }
    val hosting by roomHostSlot.status.collectAsState()
    LaunchedEffect(songId, songState == PlayerSongState.Missing) {
        if (songState == PlayerSongState.Missing && ctrl.currentSongId() == songId) {
            // 임포트 롤백 등으로 열린 곡이 삭제되면, 삭제 직전 재준비 요청도 무효화한다.
            ctrl.release()
        }
    }

    val aiOn by Locator.settings.aiEnabled.collectAsState(initial = false)
    val selectedTierId by Locator.settings.modelTier.collectAsState(initial = Tier.DEMUCS_6.id)
    val sepState by SepBus.state.collectAsState()

    // 알림 '종료'로 해제된 엔진도 현재 편집값으로 다시 준비한다.
    val releaseEpoch by ctrl.releaseEpoch.collectAsState()
    val parameters = rememberPlayerParameters(song, aiOn, releaseEpoch) { s, current ->
        ctrl.setLoop(current.loopStartMs, current.loopEndMs, apply = false)
        ctrl.ensureLoaded(s, aiOn, current.stemGainsPacked, current.semitones, current.speed)
    }
    var stemGainsPacked by parameters::stemGainsPacked
    var semitones by parameters::semitones
    var speed by parameters::speed
    var vocalStrength by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf(false) }
    var dragPosMs by remember { mutableFloatStateOf(0f) }
    var lastScrubSeekAt by remember { mutableLongStateOf(0L) }
    var posMs by remember { mutableLongStateOf(0L) }
    var loopStartMs by parameters::loopStartMs
    var loopEndMs by parameters::loopEndMs
    val exportStates by Locator.exportTasks.states.collectAsState()
    val exportStatus = exportStates[songId]
    val exporting = exportStatus?.running == true
    var selectedTab by rememberSaveable(songId) { mutableIntStateOf(0) }

    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // 권한 여부와 무관하게 진행 (거부 시 알림만 숨김)
        SeparationService.start(Locator.context, songId)
    }
    val playbackNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // 권한 창이 떠 있는 동안 재생을 끝낸 경우에는 서비스를 다시 띄우지 않는다.
        if (granted && ctrl.isPlaying.value) PlaybackService.start(Locator.context)
    }

    val preparingSongId by ctrl.preparingSongId.collectAsState()
    val prepareFailedSongId by ctrl.prepareFailedSongId.collectAsState()
    // 저장된 보컬 제거 강도 로드 후 컨트롤러에 반영
    LaunchedEffect(Unit) {
        vocalStrength = Locator.settings.vocalStrength.first()
        ctrl.setVocalStrength(vocalStrength)
    }

    val waveformPeaks = rememberPlayerWaveform(songId, song?.uri, prepareFailedSongId)

    val playing by ctrl.isPlaying.collectAsState()

    // 알림 권한이 없으면 재생 시작 때 요청한다. FGS 기동 자체는 PlayerController가
    // 재생 의도 시점에 한다 — 여기서 띄우면 준비 완료 자동 재생이 화면 이탈 뒤에 일어날 때
    // 백그라운드 startForegroundService로 죽거나, 화면이 dispose돼 아예 안 뜬다
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            Locator.context, Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            playbackNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val seekEpoch by ctrl.seekEpoch.collectAsState()
    // 위치는 재생 중에만 주기적으로 읽는다. 멈춰 있으면 시크·해제·준비 상태가 바뀔 때 한 번만 읽는다.
    LaunchedEffect(playing, seekEpoch, releaseEpoch, preparingSongId) {
        posMs = ctrl.positionMs()
        while (playing) {
            delay(200)
            posMs = ctrl.positionMs()
        }
    }

    val s = song
    if (s == null) {
        Box(Modifier.fillMaxSize()) {
            DesignBackdrop()
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (songState == PlayerSongState.Loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("곡을 불러오는 중…")
                } else {
                    Text("곡을 찾을 수 없어요")
                    Button(onClick = onLibrary) { Text("라이브러리로 돌아가기") }
                }
            }
        }
        return
    }
    val separated = s.isSeparated
    val selectedTier = Tier.fromId(selectedTierId)
    val modelChecking = if (aiOn) isModelChecking(Locator.modelManager.states, selectedTier) else false
    val separatedTier = if (separated) Tier.findById(s.separatedTier) else null
    val legacyLayout by produceState<StemLayout?>(
        initialValue = null,
        key1 = s.separatedTier,
        key2 = s.stemsDir,
    ) {
        value = null
        if (separated && separatedTier == null) {
            val dir = s.stemsDir?.let(::File)
            if (dir != null) {
                value = withContext(Dispatchers.IO) { StemFiles.detectLayout(dir) }
            }
        }
    }
    val separatedLayout = separatedTier?.layout ?: legacyLayout
    val separatedLabel = if (separated) separatedTier?.label ?: Tier.LEGACY_LABEL else null
    val separatedChipLabel = separatedTier?.chipLabel ?: legacyLayout?.label ?: Tier.LEGACY_LABEL
    val mixerStems = separatedLayout?.displayStems ?: Stem.entries
    val fourStemMixer = separatedLayout == StemLayout.FOUR
    val runningSep = sepState as? SepState.Running
    val running = runningSep?.songId == songId
    val otherRunning = runningSep != null && runningSep.songId != songId
    val sepProgress = runningSep
    val loadedDurationMs by ctrl.durationMs.collectAsState()
    var confirmReseparation by remember(songId, selectedTier, s.separatedTier, aiOn, running, otherRunning) {
        mutableStateOf(false)
    }

    fun startSeparation() {
        if (running || otherRunning || modelChecking) return
        // 확인 중은 미다운로드가 아니다.
        if (Locator.modelManager.states.value[selectedTier] == ModelState.Checking) return
        // 파일이 없으면 서비스가 곧바로 실패한다.
        if (!Locator.modelManager.isDownloaded(selectedTier)) {
            SepBus.state.value = SepState.Error(
                songId,
                "먼저 설정에서 '${selectedTier.label}' 모델을 다운로드하세요",
            )
            return
        }
        // 재생은 그대로 둔다. 열린 스템 리더는 교체 뒤에도 유효하고, 완료 시 ensureLoaded가 위치를 유지하며 다시 연다.
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun persistStemLevels(packed: Long = stemGainsPacked) {
        scope.launch {
            Locator.songDao.updateStemLevels(songId, packed)
        }
    }

    fun applyStemLevels(packed: Long, persist: Boolean = true) {
        stemGainsPacked = packed
        ctrl.setStemLevels(packed)
        if (persist) persistStemLevels(packed)
    }

    Box(Modifier.fillMaxSize()) {
        DesignBackdrop(seed = s.id)
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
        PlayerHeading(
            songId = s.id,
            title = s.title,
            subtitle = formatTime(s.durationMs) + if (aiOn && separated) " · AI $separatedChipLabel" else " · 원본 오디오",
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = onOpenRoom, enabled = hosting == null, modifier = Modifier.fillMaxWidth()) {
                Text("합주방 열기")
            }
            if (hosting != null) RoomHostStatusText(hosting)
        }

        if (preparingSongId == songId) {
            Text(
                "재생을 준비하고 있어요. 잠시만 기다려 주세요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (prepareFailedSongId == songId) {
            Text(
                "원본 준비에 실패했어요. 재생 버튼을 누르면 다시 시도해요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        TransportCard(
            isPlaying = playing,
            durationMs = if (loadedDurationMs > 0) loadedDurationMs else s.durationMs,
            posMs = posMs,
            dragging = dragging,
            dragPosMs = dragPosMs,
            onDraggingChange = { dragging = it },
            onDrag = { v ->
                dragPosMs = v
                val now = SystemClock.uptimeMillis()
                if (now - lastScrubSeekAt >= SCRUB_SEEK_INTERVAL_MS) {
                    lastScrubSeekAt = now
                    ctrl.seekTo(v.toLong())
                }
            },
            onDragEnd = {
                ctrl.seekTo(dragPosMs.toLong())
                posMs = ctrl.positionMs()
                lastScrubSeekAt = 0L
                dragging = false
            },
            onSeek = ctrl::seekTo,
            onSkip = { delta ->
                dragging = false
                ctrl.skipBy(delta)
                posMs = ctrl.positionMs()
            },
            onPlayPause = ctrl::playPause,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs,
            waveformPeaks = waveformPeaks,
            onSetLoopPoint = { isStart ->
                val mark = if (dragging) dragPosMs.toLong() else posMs
                val duration = if (loadedDurationMs > 0) loadedDurationMs else s.durationMs
                val (start, end) = PlaybackLoop.applyPoint(
                    loopStartMs,
                    loopEndMs,
                    PlaybackSkip.clamp(mark, duration),
                    isStart,
                )
                loopStartMs = start
                loopEndMs = end
                ctrl.setLoop(start, end)
                posMs = ctrl.positionMs()
                scope.launch {
                    Locator.songDao.updateLoop(songId, start, end)
                }
            },
            onClearLoop = {
                loopStartMs = null
                loopEndMs = null
                ctrl.setLoop(null, null)
                scope.launch {
                    Locator.songDao.updateLoop(songId, null, null)
                }
            },
        )

        PlayerTabs(selected = selectedTab, exporting = exporting, onSelect = { selectedTab = it })

        if (selectedTab == 0) {
            ModeCard(
                aiOn = aiOn,
                separated = separated,
                separatedLabel = separatedLabel,
                selectedLabel = selectedTier.label,
                canReseparate = separated && selectedTier.id != s.separatedTier,
                modelChecking = modelChecking,
                running = running,
                otherRunning = otherRunning,
                stage = sepProgress?.stage,
                progress = sepProgress?.progress,
                error = (sepState as? SepState.Error)?.takeIf { it.songId == songId }?.message,
                onToggleAi = { enabled -> scope.launch { Locator.settings.setAiEnabled(enabled) } },
                onStartSeparation = {
                    if (separated) confirmReseparation = true else startSeparation()
                },
                onCancelSeparation = { SeparationService.cancel(Locator.context) },
            )

            StemCard(
                separated = separated && aiOn,
                stems = mixerStems,
                fourStem = fourStemMixer,
                stemGainsPacked = stemGainsPacked,
                onToggle = { stem, checked ->
                    applyStemLevels(
                        Stem.withPercent(stemGainsPacked, stem, if (checked) 0 else Stem.GAIN_FULL),
                    )
                },
                onLevel = { stem, percent ->
                    if (percent != Stem.percentOf(stemGainsPacked, stem)) {
                        applyStemLevels(Stem.withPercent(stemGainsPacked, stem, percent), persist = false)
                    }
                },
                onLevelDone = { persistStemLevels() },
                onResetLevels = { applyStemLevels(Stem.DEFAULT_PACKED) },
                vocalRemovalControls = {
                    VocalRemovalStrength(
                        value = vocalStrength,
                        onChange = {
                            vocalStrength = it
                            ctrl.setVocalStrength(it)
                        },
                        onChangeFinished = { scope.launch { Locator.settings.setVocalStrength(vocalStrength) } },
                    )
                },
            )
        }
        if (selectedTab == 1) {
            PitchCard(
                semitones = semitones,
                onChange = { v ->
                    if (v != semitones) {
                        semitones = v
                        ctrl.setSemitones(v)
                        scope.launch {
                            Locator.songDao.updateSemitones(songId, v)
                        }
                    }
                },
            )

            SpeedCard(
                speed = speed,
                onChange = { v ->
                    val snapped = PlaybackSpeed.snap(v)
                    // 슬라이더 드래그는 이벤트가 잦으므로 스냅 값이 실제로 바뀔 때만 반영/저장
                    if (snapped != speed) {
                        speed = snapped
                        ctrl.setSpeed(snapped)
                        scope.launch {
                            Locator.songDao.updateSpeed(songId, snapped)
                        }
                    }
                },
            )
        }

        // 파일 선택 결과는 탭 전환 중에도 받는다. 저장 작업·결과는 앱 수명에 둔다.
        ExportCard(
            visible = selectedTab == 2,
            song = s,
            aiOn = aiOn,
            separated = separated,
            separating = running,
            stemGainsPacked = stemGainsPacked,
            semitones = semitones,
            vocalStrength = vocalStrength,
            status = exportStatus,
        )
        }
    }

    if (confirmReseparation && separatedLabel != null) {
        ConfirmReseparationDialog(
            currentLabel = separatedLabel,
            selectedLabel = selectedTier.label,
            onDismiss = { confirmReseparation = false },
            onConfirm = {
                confirmReseparation = false
                startSeparation()
            },
        )
    }
}

/** 아직 읽기 전인 null과 Room이 확인한 곡 부재를 구분한다. */
internal sealed interface PlayerSongState {
    data object Loading : PlayerSongState
    data object Missing : PlayerSongState
    data class Ready(val song: com.bandmr.app.data.Song) : PlayerSongState
}

@Composable
internal fun rememberPlayerSongState(songId: Long, songs: Flow<com.bandmr.app.data.Song?>): PlayerSongState = key(songId) {
    val states = remember(songs) {
        songs.map { song -> if (song == null) PlayerSongState.Missing else PlayerSongState.Ready(song) }
    }
    val state by states.collectAsState(initial = PlayerSongState.Loading)
    state
}

/** 선택한 모델의 검증 완료를 관찰해 분리 버튼을 다시 활성화한다. */
@Composable
internal fun isModelChecking(states: StateFlow<Map<Tier, ModelState>>, tier: Tier): Boolean {
    val models by states.collectAsState()
    return models[tier] == ModelState.Checking
}

/** 시크 리셋(DSP/시프터)이 너무 잦지 않게 드래그 중 시크 간격 */
private const val SCRUB_SEEK_INTERVAL_MS = 100L

@Composable
private fun ModeCard(
    aiOn: Boolean,
    separated: Boolean,
    separatedLabel: String?,
    selectedLabel: String,
    canReseparate: Boolean,
    modelChecking: Boolean,
    running: Boolean,
    otherRunning: Boolean,
    stage: String?,
    progress: Float?,
    error: String?,
    onToggleAi: (Boolean) -> Unit,
    onStartSeparation: () -> Unit,
    onCancelSeparation: () -> Unit,
) {
    StudioPanel(highlighted = aiOn) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("AI 악기 분리", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (aiOn) "악기별 소리를 더 정교하게 조절해요" else "켜면 악기별 볼륨을 조절할 수 있어요",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = aiOn, onCheckedChange = onToggleAi, enabled = !running, modifier = Modifier.semantics { contentDescription = "AI 악기 분리" })
        }
        if (aiOn && modelChecking && !running && (!separated || canReseparate)) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text("모델 파일 확인 중…", style = MaterialTheme.typography.bodySmall)
        }
        if (aiOn && running) {
            LinearProgressIndicator(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stage ?: "분리를 준비하고 있어요…", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onCancelSeparation) { Text("취소") }
            }
        } else if (aiOn && !separated) {
            Text("$selectedLabel · 처음 한 번만 분리하면 돼요", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onStartSeparation, enabled = !otherRunning && !modelChecking, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) {
                Text(if (otherRunning) "다른 곡 분리 중…" else "이 곡 분리하기")
            }
        } else if (aiOn && separated) {
            StatusBadge("분리 완료 · ${separatedLabel.orEmpty()}", active = true)
            if (canReseparate) {
                OutlinedButton(
                    onClick = onStartSeparation,
                    enabled = !otherRunning && !modelChecking,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(if (otherRunning) "다른 곡 분리 중…" else "$selectedLabel 모델로 다시 분리")
                }
                Text(
                    "분리가 완료되면 기존 분리 결과가 교체됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (aiOn) error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ConfirmReseparationDialog(
    currentLabel: String,
    selectedLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("다시 분리할까요?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("현재 모델: $currentLabel\n새 모델: $selectedLabel")
                Text(
                    "분리가 완료되면 기존 분리 결과가 새 결과로 교체되며, 이전 결과로 되돌릴 수 없습니다.",
                )
                Text("원본 음원은 유지됩니다.")
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("다시 분리") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
private fun ExportCard(
    visible: Boolean,
    song: com.bandmr.app.data.Song,
    aiOn: Boolean,
    separated: Boolean,
    separating: Boolean,
    stemGainsPacked: Long,
    semitones: Int,
    vocalStrength: Float,
    status: ExportStatus?,
) {
    val exporter = remember { Locator.exporter }
    val tasks = remember { Locator.exportTasks }
    val exporting = status?.running == true

    val mixLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(Exporter.WAV_MIME)
    ) { uri ->
        if (uri != null) {
            val started = tasks.start(song.id) {
                exporter.exportMix(song, stemGainsPacked, semitones, aiOn, uri, vocalStrength)
                "저장 완료"
            }
            if (!started) {
                // 다른 화면에서 같은 곡의 저장이 먼저 시작됐으면 새 빈 목적지를 정리한다.
                Locator.appScope.launch {
                    try {
                        exporter.discardMixDestination(uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("MixExport", "중복 저장 요청의 빈 파일 삭제 실패", failure)
                        Toast.makeText(
                            Locator.context,
                            "추가로 선택한 빈 파일을 삭제하지 못했습니다. 저장 위치를 확인해 주세요.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    val stemsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            tasks.start(song.id) {
                val n = exporter.exportStems(song, uri)
                "스템 ${n}개 저장 완료"
            }
        }
    }

    if (!visible) return

    StudioPanel {
        SectionHeading("연습한 사운드 그대로", "악기 볼륨과 키 조절을 반영한 WAV 파일로 저장해요")
        Button(
            onClick = { mixLauncher.launch("${Exporter.safeName(song.title)}_edited.wav") },
            enabled = !exporting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = MaterialTheme.shapes.small,
        ) {
            Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(20.dp))
            Text("현재 믹스 저장", Modifier.padding(start = 8.dp))
        }
        OutlinedButton(
            onClick = { stemsLauncher.launch(null) },
            enabled = !exporting && separated && !separating,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("악기별 파일 저장") }
        if (!separated) {
            Text("악기별 파일은 AI 분리 후 저장할 수 있어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text("전체 곡을 원래 속도로 저장해요. 구간 반복과 연습용 재생 속도는 저장 파일에 적용되지 않아요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (exporting) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("화면을 나가도 저장을 계속해요.", style = MaterialTheme.typography.bodySmall)
        }
        status?.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
