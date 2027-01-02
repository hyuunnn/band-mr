package com.bandmr.app.ui.player

import android.Manifest
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.audio.MixCache
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.audio.PlayerController
import com.bandmr.app.audio.WaveformPeaks
import com.bandmr.app.chords.ChordCommit
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.data.AppDesign
import com.bandmr.app.data.SongChords
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import com.bandmr.app.export.Exporter
import com.bandmr.app.export.ExportStatus
import com.bandmr.app.playback.PlaybackService
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.StemLayout
import com.bandmr.app.separation.Tier
import com.bandmr.app.separation.missingSeparationModelMessage
import com.bandmr.app.ui.chords.shouldClearChordError
import com.bandmr.app.ui.chords.visibleChordFailureMessage
import com.bandmr.app.ui.chords.visibleChordModelError
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.PlayerHeading
import com.bandmr.app.ui.components.SectionHeading
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.theme.LocalAppDesign
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun PlayerScreen(
    songId: Long,
    onLibrary: () -> Unit,
    onOpenChords: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val songs = remember(songId) { Locator.songDao.observe(songId) }
    val savedChordsState by remember(songId) {
        Locator.songChordsDao.observe(songId).map { SavedChordsEntry(it) }
    }.collectAsState(initial = null)
    val savedChords = savedChordsState?.value
    val chordsLoaded = savedChordsState != null
    val songState = rememberPlayerSongState(songId, songs)
    val song = (songState as? PlayerSongState.Ready)?.song
    val ctrl = remember { Locator.playerController }
    LaunchedEffect(songId, songState == PlayerSongState.Missing) {
        if (songState == PlayerSongState.Missing && ctrl.currentSongId() == songId) {
            // 임포트 롤백 등으로 열린 곡이 삭제되면, 삭제 직전 재준비 요청도 무효화한다.
            ctrl.release()
        }
    }

    val aiOn by Locator.aiEnabledState.collectAsState()
    val selectedTierId by Locator.settings.modelTier.collectAsState(initial = Tier.DEMUCS_6.id)
    // 진행률 갱신으로 화면 전체가 재구성되지 않도록 작업과 곡, 오류 여부만 관찰한다.
    val runningSepInfo by remember {
        SepBus.state.map { state ->
            (state as? SepState.Running)?.let { it.songId to it.task }
        }.distinctUntilChanged()
    }.collectAsState(
        initial = (SepBus.state.value as? SepState.Running)?.let { it.songId to it.task },
    )
    val sepError by remember {
        SepBus.state.map { it as? SepState.Error }.distinctUntilChanged()
    }.collectAsState(initial = SepBus.state.value as? SepState.Error)

    // 알림 '종료'로 해제된 엔진도 현재 편집값으로 다시 준비한다.
    val releaseEpoch by ctrl.releaseEpoch.collectAsState()
    val savedSessionMix = remember(song?.id) { song?.let { ctrl.sessionStemMixFor(it.id) } }
    val liveParams = remember(song?.id) { song?.let { ctrl.liveParamsFor(it.id) } }
    val parameters = rememberPlayerParameters(
        song = song,
        aiOn = aiOn,
        releaseEpoch = releaseEpoch,
        initialSoloMask = savedSessionMix?.soloMask ?: 0,
        initialRememberedLevelsPacked = savedSessionMix?.rememberedLevelsPacked
            ?: StemMixState.initialRemembered(song?.stemGainsPacked ?: Stem.DEFAULT_PACKED),
        initialSemitones = liveParams?.semitones ?: (song?.semitones ?: 0),
        initialSpeed = liveParams?.speed ?: PlaybackSpeed.snap(song?.speed ?: PlaybackSpeed.DEFAULT),
        initialLoopStartMs = if (liveParams != null) liveParams.loopStartMs else song?.loopStartMs,
        initialLoopEndMs = if (liveParams != null) liveParams.loopEndMs else song?.loopEndMs,
    ) { s, current ->
        val stems = Tier.findById(s.separatedTier)?.layout?.displayStems ?: Stem.entries
        val prunedMix = current.stemMix.pruneSolo(stems)
        if (prunedMix != current.stemMix) current.stemMix = prunedMix
        ctrl.updateSessionStemMix(s.id, prunedMix.soloMask, prunedMix.rememberedLevelsPacked)
        ctrl.setLoop(current.loopStartMs, current.loopEndMs, apply = false)
        ctrl.ensureLoaded(
            s,
            aiOn,
            prunedMix.effectiveLevelsPacked(stems, aiSeparated = aiOn && s.isSeparated),
            current.semitones,
            current.speed,
        )
    }
    var stemMix by parameters::stemMix
    var semitones by parameters::semitones
    var speed by parameters::speed
    var vocalStrength by remember { mutableFloatStateOf(1f) }
    var dragging by remember(songId) { mutableStateOf(false) }
    var dragPosMs by remember(songId) { mutableFloatStateOf(0f) }
    var lastScrubSeekAt by remember(songId) { mutableLongStateOf(0L) }
    var waveformPeaks by remember(songId) { mutableStateOf<FloatArray?>(null) }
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
        vocalStrength = ctrl.liveVocalStrength() ?: Locator.settings.vocalStrength.first().also {
            ctrl.setVocalStrength(it)
        }
    }

    LaunchedEffect(songId, song?.uri, prepareFailedSongId) {
        val sourceUri = song?.uri ?: return@LaunchedEffect
        val file = MixCache.cacheFile(Locator.context, songId)
        if (!file.exists() && prepareFailedSongId == songId) return@LaunchedEffect
        try {
            waveformPeaks = withContext(Dispatchers.IO) {
                val waveformContext = currentCoroutineContext()
                prepareWaveformPeaks(
                    file, MixCache.peaksFile(Locator.context, songId),
                    prepare = {
                        MixCache.prepare(
                            Locator.context, songId, sourceUri.toUri(),
                            checkCancelled = { waveformContext.ensureActive() },
                        )
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("Waveform", "파형 준비 실패", failure)
        }
    }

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
    val loadedSongId by ctrl.loadedSongId.collectAsState()
    val loadEpoch by ctrl.loadEpoch.collectAsState()
    val seekEpoch by ctrl.seekEpoch.collectAsState()
    var posMs by rememberPlayerPositionMs(
        songId = songId,
        loadedSongId = loadedSongId,
        loadEpoch = loadEpoch,
        playing = playing,
        seekEpoch = seekEpoch,
        releaseEpoch = releaseEpoch,
        preparingSongId = preparingSongId,
        readPositionMs = ctrl::positionMs,
    )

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
    val selectedModelState = if (aiOn) observeSelectedModelState(Locator.modelManager.states, selectedTier) else null
    val modelChecking = selectedModelState == ModelState.Checking
    val modelDownloadProgress = (selectedModelState as? ModelState.Downloading)?.progress
    val modelBusy = modelChecking || modelDownloadProgress != null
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
    val effectiveStemGainsPacked = stemMix.effectiveLevelsPacked(mixerStems, aiSeparated = separated && aiOn)
    LaunchedEffect(songId, mixerStems) {
        val pruned = stemMix.pruneSolo(mixerStems)
        if (pruned != stemMix) {
            stemMix = pruned
            ctrl.updateSessionStemMix(songId, pruned.soloMask, pruned.rememberedLevelsPacked)
            if (ctrl.currentSongId() == songId) {
                ctrl.setStemLevels(pruned.effectiveLevelsPacked(mixerStems, aiSeparated = separated && aiOn))
            }
        }
    }
    val runningSongId = runningSepInfo?.first
    val runningTask = runningSepInfo?.second
    val running = runningSongId == songId && runningTask == SepTask.SEPARATION
    val otherRunning = runningSepInfo != null && !running
    val busyLabel = when {
        runningSepInfo == null || running -> null
        runningTask == SepTask.TEMPO -> "BPM 측정 중…"
        runningTask == SepTask.CHORDS -> "코드 분석 중…"
        else -> "다른 곡 분리 중…"
    }
    val loadedDurationMs by ctrl.durationMs.collectAsState()
    var confirmReseparation by remember(songId, selectedTier, s.separatedTier, aiOn, running, otherRunning) {
        mutableStateOf(false)
    }

    fun startSeparation() {
        if (running || otherRunning || modelBusy) return
        // 확인 중·다운로드 중은 미다운로드가 아니다.
        val currentModelState = Locator.modelManager.states.value[selectedTier]
        if (currentModelState == ModelState.Checking || currentModelState is ModelState.Downloading) return
        // 파일이 없으면 서비스가 곧바로 실패한다.
        if (!Locator.modelManager.isDownloaded(selectedTier)) {
            SepBus.state.value = SepState.Error(
                songId,
                missingSeparationModelMessage(selectedTier),
                missingModelTier = selectedTier,
            )
            return
        }
        // 재생은 그대로 둔다. 열린 스템 리더는 교체 뒤에도 유효하고, 완료 시 ensureLoaded가 위치를 유지하며 다시 연다.
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun persistStemLevels(packed: Long = stemMix.levelsPacked) {
        Locator.appScope.launch {
            Locator.songDao.updateStemLevels(songId, packed)
        }
    }

    fun applyStemMix(next: StemMixState, persist: Boolean = true) {
        val levelsChanged = next.levelsPacked != stemMix.levelsPacked
        stemMix = next
        ctrl.updateSessionStemMix(songId, next.soloMask, next.rememberedLevelsPacked)
        ctrl.setStemLevels(next.effectiveLevelsPacked(mixerStems, aiSeparated = separated && aiOn))
        if (persist && levelsChanged) persistStemLevels(next.levelsPacked)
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

        // TransportToolDeck이 200ms posMs 갱신에서 스킵될 수 있도록 콜백 참조를 안정화한다.
        val currentSongDurationMs by rememberUpdatedState(s.durationMs)
        val onSetLoopPoint: (Boolean) -> Unit = remember(songId, parameters, ctrl) {
            { isStart ->
                val mark = if (dragging) dragPosMs.toLong() else ctrl.positionMs()
                val loaded = if (ctrl.currentSongId() == songId) ctrl.durationMs.value else 0L
                val duration = if (loaded > 0) loaded else currentSongDurationMs
                val (start, end) = PlaybackLoop.applyPoint(
                    parameters.loopStartMs,
                    parameters.loopEndMs,
                    PlaybackSkip.clamp(mark, duration),
                    isStart,
                )
                parameters.loopStartMs = start
                parameters.loopEndMs = end
                ctrl.setLoop(start, end)
                posMs = ctrl.positionMs()
                Locator.appScope.launch {
                    Locator.songDao.updateLoop(songId, start, end)
                }
            }
        }
        val onClearLoop: () -> Unit = remember(songId, parameters, ctrl) {
            {
                parameters.loopStartMs = null
                parameters.loopEndMs = null
                ctrl.setLoop(null, null)
                Locator.appScope.launch {
                    Locator.songDao.updateLoop(songId, null, null)
                }
            }
        }

        TransportCard(
            songId = songId,
            ctrl = ctrl,
            durationMs = displayDurationMs(songId, loadedSongId, loadedDurationMs, s.durationMs),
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
            onSeek = { target ->
                dragging = false
                ctrl.seekTo(target)
                posMs = ctrl.positionMs()
            },
            onSkip = { delta ->
                dragging = false
                ctrl.skipBy(delta)
                posMs = ctrl.positionMs()
            },
            loopStartMs = parameters.loopStartMs,
            loopEndMs = parameters.loopEndMs,
            waveformPeaks = waveformPeaks,
            onSetLoopPoint = onSetLoopPoint,
            onClearLoop = onClearLoop,
        )

        PlayerTabs(selected = selectedTab, exporting = exporting, onSelect = { selectedTab = it })

        if (selectedTab == 0) {
            ModeCard(
                songId = songId,
                aiOn = aiOn,
                separated = separated,
                separatedLabel = separatedLabel,
                selectedLabel = selectedTier.label,
                canReseparate = separated && selectedTier.id != s.separatedTier,
                modelChecking = modelChecking,
                modelDownloadProgress = modelDownloadProgress,
                running = running,
                otherRunning = otherRunning,
                busyLabel = busyLabel,
                error = visibleSeparationError(sepError ?: SepState.Idle, songId, selectedTier, selectedModelState),
                onToggleAi = { enabled -> Locator.appScope.launch { Locator.settings.setAiEnabled(enabled) } },
                onStartSeparation = {
                    if (separated) confirmReseparation = true else startSeparation()
                },
                onCancelSeparation = { SeparationService.cancel(Locator.context) },
            )

            StemCard(
                separated = separated && aiOn,
                stems = mixerStems,
                fourStem = fourStemMixer,
                stemMix = stemMix,
                vocalStrength = vocalStrength,
                onVocalStrengthChange = { v ->
                    vocalStrength = v
                    ctrl.setVocalStrength(v) // 재생 중 즉시 반영
                },
                onVocalStrengthDone = {
                    Locator.appScope.launch { Locator.settings.setVocalStrength(vocalStrength) }
                },
                onToggle = { stem, checked ->
                    applyStemMix(stemMix.setRemoved(stem, checked))
                },
                onLevel = { stem, percent ->
                    if (percent != Stem.percentOf(stemMix.levelsPacked, stem)) {
                        applyStemMix(stemMix.setLevel(stem, percent, remember = false), persist = false)
                    }
                },
                onLevelDone = {
                    val committed = stemMix.commitRemembered()
                    if (committed != stemMix) {
                        stemMix = committed
                        ctrl.updateSessionStemMix(songId, committed.soloMask, committed.rememberedLevelsPacked)
                    }
                    persistStemLevels(committed.levelsPacked)
                },
                onMuteToggle = { stem ->
                    applyStemMix(stemMix.toggleMute(stem, mixerStems))
                },
                onSoloToggle = { stem ->
                    applyStemMix(stemMix.toggleSolo(stem, mixerStems))
                },
                onClearSolo = {
                    applyStemMix(stemMix.clearSolo(), persist = false)
                },
                onResetLevels = {
                    applyStemMix(StemMixState.reset())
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
                        Locator.appScope.launch {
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
                        Locator.appScope.launch {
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
            soloActive = separated && aiOn && stemMix.activeSoloMask(mixerStems) != 0,
            stemGainsPacked = effectiveStemGainsPacked,
            semitones = semitones,
            vocalStrength = vocalStrength,
            status = exportStatus,
        )

        ChordChartSection(
            songId = songId,
            keyLabel = savedChords?.musicalKey()?.displayWithTranspose(semitones),
            savedChords = savedChords,
            chordsLoaded = chordsLoaded,
            runningSongId = runningSongId,
            runningTask = runningTask,
            onOpenChords = onOpenChords,
            onOpenSettings = onOpenSettings,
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

/** AI ON도 캐시를 비운 뒤에는 파형 입력을 먼저 만든다. IO 디스패처에서 호출한다. */
internal suspend fun prepareWaveformPeaks(
    file: File,
    peaksFile: File,
    prepare: suspend () -> Unit,
): FloatArray {
    if (!file.exists()) prepare()
    return WaveformPeaks.fromWavCached(file, peaksFile)
}

/**
 * 막대바(Slider)를 드래그하는 도중 파형이 도착해도 손을 떼기 전에는 교체하지 않는다.
 * 드래그 중 Slider가 컴포지션에서 제거되면 onValueChangeFinished가 불리지 않아 dragging이 고착된다.
 */
@Composable
internal fun rememberShowWaveform(
    songId: Long,
    hasPeaks: Boolean,
    dragging: Boolean,
): Boolean {
    val shown = remember(songId) { booleanArrayOf(false) }
    val showWaveform = hasPeaks && (shown[0] || !dragging)
    SideEffect { shown[0] = showWaveform }
    return showWaveform
}

/** 선택한 모델의 상태만 관찰해 다른 모델의 다운로드 진행률로 화면 전체가 재구성되지 않게 한다. */
@Composable
internal fun observeSelectedModelState(
    states: StateFlow<Map<Tier, ModelState>>,
    tier: Tier,
): ModelState? = key(states, tier) {
    val flow = remember { states.map { it[tier] }.distinctUntilChanged() }
    val state by flow.collectAsState(initial = states.value[tier])
    state
}

/**
 * 화면에 표시할 분리 오류. 모델 미다운로드 안내([SepState.Error.missingModelTier])는
 * 해당 모델이 다운로드·확인 중이거나 준비 완료되거나 다른 모델로 바뀌면 숨기고,
 * 실제 실행 중 발생한 오류(`missingModelTier == null`)는 그대로 유지한다.
 */
internal fun visibleSeparationError(
    sepState: SepState,
    songId: Long,
    selectedTier: Tier,
    modelState: ModelState?,
): String? {
    val error = (sepState as? SepState.Error)?.takeIf { it.songId == songId } ?: return null
    val missing = error.missingModelTier
    if (missing != null && (
            missing != selectedTier ||
                modelState == ModelState.Ready ||
                modelState == ModelState.Checking ||
                modelState is ModelState.Downloading
            )
    ) {
        return null
    }
    return error.message
}

@Composable
private fun TransportCard(
    songId: Long,
    ctrl: PlayerController,
    durationMs: Long,
    posMs: Long,
    dragging: Boolean,
    dragPosMs: Float,
    onDraggingChange: (Boolean) -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkip: (Long) -> Unit,
    loopStartMs: Long?,
    loopEndMs: Long?,
    waveformPeaks: FloatArray?,
    onSetLoopPoint: (isStart: Boolean) -> Unit,
    onClearLoop: () -> Unit,
) {
    val isPlaying by ctrl.isPlaying.collectAsState()
    val design = LocalAppDesign.current
    val peaks = waveformPeaks
    val showWaveform = rememberShowWaveform(songId, peaks != null && peaks.isNotEmpty(), dragging)
    StudioPanel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("플레이어", style = MaterialTheme.typography.labelLarge)
            StatusBadge(if (isPlaying) "재생 중" else "일시정지", active = isPlaying)
        }
        if (showWaveform && peaks != null) {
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
            val rawDisplayPosMs = if (dragging) dragPosMs.toLong() else posMs
            val displayPosMs = if (durationMs > 0) rawDisplayPosMs.coerceIn(0L, durationMs) else rawDisplayPosMs.coerceAtLeast(0L)
            Text(
                formatTime(displayPosMs),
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
                    onClick = { ctrl.playPause() },
                    modifier = Modifier.size(72.dp),
                    shape = when (design) {
                        AppDesign.AMP -> MaterialTheme.shapes.small
                        AppDesign.AURORA -> MaterialTheme.shapes.large
                        else -> CircleShape
                    },
                ) {
                    Icon(
                        painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = if (isPlaying) "일시정지" else "재생",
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
        TransportToolDeck(
            songId = songId,
            ctrl = ctrl,
            isPlaying = isPlaying,
            durationMs = durationMs,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs,
            onSetLoopPoint = onSetLoopPoint,
            onClearLoop = onClearLoop,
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
private fun PlayerTabs(selected: Int, exporting: Boolean, onSelect: (Int) -> Unit) {
    val design = LocalAppDesign.current
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
            .background(if (design == AppDesign.MONO) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(if (design == AppDesign.MONO) 0.dp else 4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf("믹서", "연습 도구", if (exporting) "저장 중…" else "저장").forEachIndexed { index, label ->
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

/** 시크 리셋(DSP/시프터)이 너무 잦지 않게 드래그 중 시크 간격 */
private const val SCRUB_SEEK_INTERVAL_MS = 100L

@Composable
private fun ModeCard(
    songId: Long,
    aiOn: Boolean,
    separated: Boolean,
    separatedLabel: String?,
    selectedLabel: String,
    canReseparate: Boolean,
    modelChecking: Boolean,
    modelDownloadProgress: Float?,
    running: Boolean,
    otherRunning: Boolean,
    busyLabel: String?,
    error: String?,
    onToggleAi: (Boolean) -> Unit,
    onStartSeparation: () -> Unit,
    onCancelSeparation: () -> Unit,
) {
    val modelBusy = modelChecking || modelDownloadProgress != null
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
        if (aiOn && !running && (!separated || canReseparate)) {
            if (modelChecking) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("모델 파일 확인 중…", style = MaterialTheme.typography.bodySmall)
            } else if (modelDownloadProgress != null) {
                LinearProgressIndicator(progress = { modelDownloadProgress }, modifier = Modifier.fillMaxWidth())
                Text(
                    "선택한 모델 다운로드 중… ${(modelDownloadProgress * 100).toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (aiOn && running) {
            SeparationProgressSection(songId = songId, onCancel = onCancelSeparation)
        } else if (aiOn && !separated) {
            Text("$selectedLabel · 처음 한 번만 분리하면 돼요", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onStartSeparation, enabled = !otherRunning && !modelBusy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) {
                Text(busyLabel ?: "이 곡 분리하기")
            }
        } else if (aiOn && separated) {
            StatusBadge("분리 완료 · ${separatedLabel.orEmpty()}", active = true)
            if (canReseparate) {
                OutlinedButton(
                    onClick = onStartSeparation,
                    enabled = !otherRunning && !modelBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(busyLabel ?: "$selectedLabel 모델로 다시 분리")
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
private fun SeparationProgressSection(songId: Long, onCancel: () -> Unit) {
    val progress by remember(songId) {
        SepBus.state.map { state ->
            (state as? SepState.Running)
                ?.takeIf { it.songId == songId && it.task == SepTask.SEPARATION }
                ?.let { it.stage to it.progress }
        }.distinctUntilChanged()
    }.collectAsState(
        initial = (SepBus.state.value as? SepState.Running)
            ?.takeIf { it.songId == songId && it.task == SepTask.SEPARATION }
            ?.let { it.stage to it.progress },
    )
    LinearProgressIndicator(progress = { progress?.second ?: 0f }, modifier = Modifier.fillMaxWidth())
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(progress?.first ?: "분리를 준비하고 있어요…", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onCancel) { Text("취소") }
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
private fun StemCard(
    separated: Boolean,
    stems: List<Stem>,
    fourStem: Boolean,
    stemMix: StemMixState,
    vocalStrength: Float,
    onVocalStrengthChange: (Float) -> Unit,
    onVocalStrengthDone: () -> Unit,
    onToggle: (Stem, Boolean) -> Unit,
    onLevel: (Stem, Int) -> Unit,
    onLevelDone: () -> Unit,
    onMuteToggle: (Stem) -> Unit,
    onSoloToggle: (Stem) -> Unit,
    onClearSolo: () -> Unit,
    onResetLevels: () -> Unit,
) {
    val activeSoloMask = if (separated) stemMix.activeSoloMask(stems) else 0
    val anySolo = activeSoloMask != 0
    val effectivePacked = stemMix.effectiveLevelsPacked(stems, aiSeparated = separated)
    StudioPanel {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (separated) "나만의 믹스" else "제거할 소리",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (separated && anySolo) {
                    TextButton(
                        onClick = onClearSolo,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("솔로 해제", maxLines = 1) }
                }
                if (separated) {
                    TextButton(
                        onClick = onResetLevels,
                        enabled = stems.any { Stem.percentOf(stemMix.levelsPacked, it) != Stem.GAIN_FULL } || anySolo,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("초기화", maxLines = 1) }
                }
            }
            Text(
                if (separated) "Mute로 빠르게 끄고, Solo로 원하는 악기만 들어요" else "선택한 소리를 실시간으로 줄여요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (separated) {
            stems.forEachIndexed { index, stem ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                val label = Stem.labelFor(stem, fourStem)
                val percent = Stem.percentOf(stemMix.levelsPacked, stem)
                val muted = percent == 0
                val soloed = activeSoloMask and stem.bit != 0
                val silencedByOtherSolo = anySolo && !soloed
                val audible = Stem.percentOf(effectivePacked, stem) > 0
                val statusText = when {
                    soloed && muted -> "솔로 · 음소거"
                    soloed -> "솔로 · $percent%"
                    silencedByOtherSolo && muted -> "음소거"
                    silencedByOtherSolo -> "$percent% · 솔로로 꺼짐"
                    muted -> "음소거"
                    else -> "$percent%"
                }
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StemIcon(stem, active = audible)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                label,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (audible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                statusText,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = 0.sp,
                                color = if (audible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StemToggleButton(
                                label = "Mute",
                                active = muted,
                                description = "$label 음소거",
                                activeContainer = MaterialTheme.colorScheme.errorContainer,
                                activeContent = MaterialTheme.colorScheme.onErrorContainer,
                                activeBorder = MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                                onToggle = { onMuteToggle(stem) },
                            )
                            StemToggleButton(
                                label = "Solo",
                                active = soloed,
                                description = "$label 솔로",
                                activeContainer = MaterialTheme.colorScheme.primary,
                                activeContent = MaterialTheme.colorScheme.onPrimary,
                                activeBorder = null,
                                onToggle = { onSoloToggle(stem) },
                            )
                        }
                    }
                    Slider(
                        value = percent.toFloat(),
                        onValueChange = { onLevel(stem, it.toInt()) },
                        onValueChangeFinished = onLevelDone,
                        valueRange = 0f..Stem.GAIN_FULL.toFloat(),
                        colors = if (silencedByOtherSolo) {
                            val dimmed = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                            SliderDefaults.colors(
                                thumbColor = dimmed,
                                activeTrackColor = dimmed,
                            )
                        } else {
                            SliderDefaults.colors()
                        },
                        modifier = Modifier.semantics { contentDescription = "$label 볼륨" },
                    )
                }
            }
        } else {
            val muteMask = Stem.muteMaskFromPacked(stemMix.levelsPacked)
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
                if (stem == Stem.VOCAL && checked) {
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("보컬 제거 강도", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                                Text("${(vocalStrength * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                            Slider(
                                value = vocalStrength,
                                onValueChange = onVocalStrengthChange,
                                onValueChangeFinished = onVocalStrengthDone,
                                valueRange = 0f..1f,
                                modifier = Modifier.semantics { contentDescription = "보컬 제거 강도" },
                            )
                            Text("낮게 설정할수록 반주 손상이 적어요", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Text("빠른 제거는 다른 악기 소리에도 영향을 줄 수 있어요. 정교한 조절이 필요하면 AI 분리를 사용해 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun StemToggleButton(
    label: String,
    active: Boolean,
    description: String,
    activeContainer: Color,
    activeContent: Color,
    activeBorder: Color?,
    onToggle: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 40.dp)
            .clip(MaterialTheme.shapes.small)
            .toggleable(value = active, role = Role.Checkbox, onValueChange = { onToggle() })
            .semantics { contentDescription = description },
        shape = MaterialTheme.shapes.small,
        color = if (active) activeContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (active) activeContent else MaterialTheme.colorScheme.onSurfaceVariant,
        border = when {
            !active -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            activeBorder != null -> BorderStroke(1.dp, activeBorder)
            else -> null
        },
    ) {
        Box(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun PitchCard(semitones: Int, onChange: (Int) -> Unit) {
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
                onValueChange = { onChange(it.roundToInt()) },
                valueRange = -12f..12f,
                steps = 23,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "키 조절" },
                colors = SliderDefaults.colors(inactiveTickColor = MaterialTheme.colorScheme.outlineVariant),
            )
            AdjustButton("+", "키 한 반음 높이기", semitones < 12) { onChange((semitones + 1).coerceIn(-12, 12)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("−12 반음", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("+12 반음", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SpeedCard(speed: Float, onChange: (Float) -> Unit) {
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
                onValueChange = onChange,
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
        Text("음정은 유지돼요. 저장할 때는 원래 속도로 내보내요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun AdjustButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.semantics { contentDescription = description }) {
            Text(label, style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
private fun ExportCard(
    visible: Boolean,
    song: com.bandmr.app.data.Song,
    aiOn: Boolean,
    separated: Boolean,
    separating: Boolean,
    soloActive: Boolean,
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
        if (soloActive) {
            Text(
                "솔로가 켜져 있어 솔로로 선택한 악기만 저장돼요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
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

private data class SavedChordsEntry(val value: SongChords?)

internal enum class ChordEntryAction { None, Cancel, Completing, Settings, Retry, Analyze, Reanalyze }

/**
 * 분석 저장은 끝났지만 Room의 새 `song_chords` 방출이 아직 도착하지 않은 짧은 구간.
 * 첫 분석과 재분석 모두에서 카드가 중복 분석을 시작하지 않도록 완료 대기로 취급한다.
 */
internal fun isChordCommitPending(
    commit: ChordCommit?,
    chordsLoaded: Boolean,
    saved: SongChords?,
): Boolean = chordsLoaded && commit != null && !commit.matches(saved)

internal fun chordEntryAction(
    chordsLoaded: Boolean,
    analyzing: Boolean,
    checkingModel: Boolean,
    downloadingModel: Boolean,
    missingModel: Boolean,
    hasError: Boolean,
    analyzed: Boolean,
    committing: Boolean = false,
): ChordEntryAction = when {
    analyzing -> ChordEntryAction.Cancel
    committing -> ChordEntryAction.Completing
    !chordsLoaded || checkingModel -> ChordEntryAction.None
    downloadingModel || missingModel -> ChordEntryAction.Settings
    hasError -> ChordEntryAction.Retry
    analyzed -> ChordEntryAction.Reanalyze
    else -> ChordEntryAction.Analyze
}

@Composable
private fun ChordChartSection(
    songId: Long,
    keyLabel: String?,
    savedChords: SongChords?,
    chordsLoaded: Boolean,
    runningSongId: Long?,
    runningTask: SepTask?,
    onOpenChords: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val chordAnalyzeNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        SeparationService.analyzeChords(Locator.context, songId)
    }

    val chordStatus = remember(songId) {
        Locator.chordAnalysis.status.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.chordAnalysis.status.value[songId]).value
    val chordCommit = remember(songId) {
        Locator.chordAnalysis.lastCommit.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.chordAnalysis.lastCommit.value[songId]).value
    val selectedChordModel by Locator.settings.chordModel.collectAsState(initial = null)
    val chordModelState = selectedChordModel?.let { model ->
        key(model) {
            val flow = remember { Locator.chordModels.states.map { it[model] }.distinctUntilChanged() }
            flow.collectAsState(initial = Locator.chordModels.states.value[model]).value
        }
    }

    val analyzed = chordsLoaded && savedChords != null
    val chordCommitPending = isChordCommitPending(
        commit = chordCommit,
        chordsLoaded = chordsLoaded,
        saved = savedChords,
    )
    val chordRunning = runningTask == SepTask.CHORDS && runningSongId == songId
    val chordAnalyzing = chordRunning || chordStatus is ChordStatus.Analyzing
    val chordInProgress = chordAnalyzing || chordCommitPending
    val chordAnalyzeProgress = when {
        chordStatus is ChordStatus.Analyzing -> chordStatus.progress
        chordCommitPending -> 1f
        else -> 0f
    }
    val chordOtherTaskLabel = when {
        runningTask == null || chordInProgress -> null
        runningTask == SepTask.SEPARATION ->
            if (runningSongId == songId) "스템 분리 중…" else "다른 곡 분리 중…"
        runningTask == SepTask.TEMPO -> "BPM 측정 중…"
        else -> "다른 곡 코드 분석 중…"
    }
    val chordModelUnavailable = selectedChordModel?.let {
        visibleChordModelError(chordStatus, it, chordModelState)
    }
    val clearChordError = selectedChordModel?.let {
        shouldClearChordError(chordStatus, it, chordModelState)
    } == true
    // 선택 모델 설치가 완료(Ready)되거나 다른 모델로 바뀌었을 때만 이전 모델 오류를 지운다.
    // 확인·다운로드 중에는 미설치 오류를 보존하고 안내만 숨겨, 다운로드가 취소·실패하면 미설치 안내가 다시 나타나게 한다.
    LaunchedEffect(songId, clearChordError) {
        if (clearChordError) Locator.chordAnalysis.clearError(songId)
    }

    fun startChordAnalysis() {
        val activeModel = selectedChordModel ?: return
        if (chordInProgress || runningTask != null) return
        val currentModelState = Locator.chordModels.states.value[activeModel]
        if (currentModelState == ModelState.Checking ||
            currentModelState is ModelState.Downloading
        ) return
        if (!Locator.chordModels.reconcileDownloadState(activeModel)) {
            Locator.chordAnalysis.reportUnavailable(songId, activeModel)
            return
        }
        Locator.chordAnalysis.clearError(songId)
        chordAnalyzeNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    ChordChartEntryButton(
        keyLabel = keyLabel,
        analyzed = analyzed,
        analyzedModelId = savedChords?.analyzedModel,
        selectedModel = selectedChordModel,
        chordsLoaded = chordsLoaded,
        analyzing = chordAnalyzing,
        committing = chordCommitPending,
        analyzeProgress = chordAnalyzeProgress,
        modelState = chordModelState,
        modelUnavailable = chordModelUnavailable != null,
        errorMessage = visibleChordFailureMessage(chordStatus, selectedChordModel),
        otherTaskLabel = chordOtherTaskLabel,
        onOpenChords = onOpenChords,
        onStartAnalysis = ::startChordAnalysis,
        onCancelAnalysis = { SeparationService.cancel(Locator.context) },
        onOpenSettings = onOpenSettings,
    )
}

@Composable
private fun ChordChartEntryButton(
    keyLabel: String?,
    analyzed: Boolean,
    analyzedModelId: String?,
    selectedModel: ChordModel?,
    chordsLoaded: Boolean,
    analyzing: Boolean,
    committing: Boolean,
    analyzeProgress: Float,
    modelState: ModelState?,
    modelUnavailable: Boolean,
    errorMessage: String?,
    otherTaskLabel: String?,
    onOpenChords: () -> Unit,
    onStartAnalysis: () -> Unit,
    onCancelAnalysis: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val downloading = modelState as? ModelState.Downloading
    val checkingModel = selectedModel == null || modelState == ModelState.Checking
    val missingModel = !checkingModel && (
        modelUnavailable ||
            modelState == ModelState.NotDownloaded ||
            modelState is ModelState.Failed
        )
    val action = chordEntryAction(
        chordsLoaded = chordsLoaded,
        analyzing = analyzing,
        committing = committing,
        checkingModel = checkingModel,
        downloadingModel = downloading != null,
        missingModel = missingModel,
        hasError = errorMessage != null,
        analyzed = analyzed,
    )
    val actionEnabled = !checkingModel && modelState == ModelState.Ready && !missingModel &&
        !analyzing && !committing && otherTaskLabel == null
    val analyzedModel = ChordModel.findById(analyzedModelId)
    val modelChanged = analyzed && selectedModel != null && analyzedModel != null && analyzedModel != selectedModel
    val modelLabel = selectedModel?.shortLabel ?: "코드 분석"
    val subtitle = when {
        analyzing -> "코드를 분석하고 있어요… ${(analyzeProgress * 100).roundToInt()}%"
        committing -> "분석 결과를 저장하고 있어요…"
        !chordsLoaded -> "코드 악보 정보를 불러오는 중…"
        checkingModel -> "코드 분석 모델을 확인하고 있어요…"
        downloading != null -> "$modelLabel 모델 다운로드 중… ${(downloading.progress * 100).roundToInt()}%"
        missingModel -> if (analyzed) {
            "$modelLabel 모델 미설치 · 이전 악보는 볼 수 있어요"
        } else {
            "$modelLabel 모델을 먼저 다운로드해 주세요"
        }
        otherTaskLabel != null -> otherTaskLabel
        errorMessage != null -> if (analyzed) {
            "$errorMessage · 이전 악보는 유지됩니다"
        } else {
            errorMessage
        }
        modelChanged && selectedModel == ChordModel.ENSEMBLE -> if (keyLabel != null) {
            "키 $keyLabel · 앙상블로 다시 분석해 슬래시 코드 보기"
        } else {
            "앙상블로 다시 분석해 슬래시 코드 보기"
        }
        modelChanged -> if (keyLabel != null) {
            "키 $keyLabel · $modelLabel 모델로 다시 분석 가능"
        } else {
            "$modelLabel 모델로 다시 분석할 수 있어요"
        }
        analyzed && keyLabel != null -> "키 $keyLabel · 재생에 맞춰 실시간 코드·운지표 보기"
        analyzed -> "재생에 맞춰 실시간 코드·기타 운지표 보기"
        else -> "곡의 코드를 1회 분석해 두고 박자에 맞춰 따라 치기"
    }
    val highlighted = analyzed || analyzing || committing
    val actionPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        shape = MaterialTheme.shapes.small,
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "코드 악보",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (action) {
                        ChordEntryAction.Cancel -> TextButton(
                            onClick = onCancelAnalysis,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("취소") }
                        ChordEntryAction.Completing -> Unit
                        ChordEntryAction.Settings -> TextButton(
                            onClick = onOpenSettings,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("설정") }
                        ChordEntryAction.Retry -> TextButton(
                            onClick = onStartAnalysis,
                            enabled = actionEnabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("재시도") }
                        ChordEntryAction.Analyze -> TextButton(
                            onClick = onStartAnalysis,
                            enabled = actionEnabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("분석") }
                        ChordEntryAction.Reanalyze -> TextButton(
                            onClick = onStartAnalysis,
                            enabled = actionEnabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("다시 분석") }
                        ChordEntryAction.None -> Unit
                    }
                    if (analyzed) {
                        TextButton(
                            onClick = onOpenChords,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = actionPadding,
                        ) { Text("열기") }
                    }
                }
            }
            if (analyzing || committing) {
                if (analyzeProgress > 0f) {
                    LinearProgressIndicator(progress = { analyzeProgress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            } else if (downloading != null) {
                LinearProgressIndicator(progress = { downloading.progress }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
