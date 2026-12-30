package com.bandmr.app.ui.chords

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.chords.CapoRecommendation
import com.bandmr.app.chords.ChordAlignment
import com.bandmr.app.chords.ChordMeasure
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.chords.ChordSymbol
import com.bandmr.app.chords.GuitarVoicings
import com.bandmr.app.chords.KeyEstimator
import com.bandmr.app.chords.LiveChordSnapshot
import com.bandmr.app.chords.MusicalKey
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.rhythm.RhythmStatus
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.separation.Tier
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.components.formatTime
import com.bandmr.app.ui.player.PlayerSongState
import com.bandmr.app.ui.player.rememberPlayerSongState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/**
 * 전용 실시간 코드 악보·기타 운지표 화면 (`chords/{songId}`).
 *
 * - 진입 시 노래 재생을 유지하고 화면 켜짐(`keepScreenOn`)을 유지한다.
 * - 사전 분석해 DB(`song_chords`)에 저장된 코드 진행을 `QueuedBeatClock` 기반
 *   [com.bandmr.app.audio.PlayerController.audibleFrame]으로 60fps 동기화한다.
 * - BPM 미분석 곡에서는 `BeatAnalyzer`를 자발적으로 실행하지 않고 안내 배너만 띄운다.
 */
@Composable
fun ChordChartScreen(
    songId: Long,
    topBarHidden: Boolean = false,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val view = LocalView.current
    DisposableEffect(view) {
        val prev = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = prev }
    }

    val songs = remember(songId) { Locator.songDao.observe(songId) }
    val songState = rememberPlayerSongState(songId, songs)
    val song = (songState as? PlayerSongState.Ready)?.song
    val savedRhythm by remember(songId) { Locator.database.songRhythmDao().observe(songId) }.collectAsState(initial = null)
    val savedChords by remember(songId) { Locator.songChordsDao.observe(songId) }.collectAsState(initial = null)
    val chordStatus by remember(songId) {
        Locator.chordAnalysis.status.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.chordAnalysis.status.value[songId])
    val rhythmStatus by remember(songId) {
        Locator.rhythmAnalysis.status.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.rhythmAnalysis.status.value[songId])
    val selectedBeatModel by Locator.settings.beatModel.collectAsState(initial = BeatModel.SMALL)
    val beatModelStates by Locator.beatModels.states.collectAsState()
    val chordModelStates by Locator.chordModels.states.collectAsState()
    val sepState by SepBus.state.collectAsState()

    val ctrl = remember { Locator.playerController }
    val aiOn by Locator.aiEnabledState.collectAsState()
    val playing by ctrl.isPlaying.collectAsState()
    val loadedDurationMs by ctrl.durationMs.collectAsState()
    val loadedSongId by ctrl.loadedSongId.collectAsState()
    val loadEpoch by ctrl.loadEpoch.collectAsState()
    val seekEpoch by ctrl.seekEpoch.collectAsState()
    val releaseEpoch by ctrl.releaseEpoch.collectAsState()

    // 화면 진입 중 곡이 삭제되면 컨트롤러도 해제한다.
    LaunchedEffect(songId, songState == PlayerSongState.Missing) {
        if (songState == PlayerSongState.Missing && ctrl.currentSongId() == songId) {
            ctrl.release()
        }
    }

    // 알림 종료·백그라운드 분리 완료·AI 모드 전환 시 엔진을 현재 곡으로 다시 준비한다.
    var lastEngineConfig by remember(songId) { mutableStateOf<List<Any?>?>(null) }
    LaunchedEffect(song?.id, song?.separatedTier, song?.stemsDir, aiOn, releaseEpoch) {
        val current = song ?: return@LaunchedEffect
        val configKey = listOf(current.id, current.separatedTier, current.stemsDir, aiOn, releaseEpoch)
        val alreadyLoadedSame = ctrl.currentSongId() == current.id && lastEngineConfig == null
        lastEngineConfig = configKey
        if (alreadyLoadedSame) return@LaunchedEffect
        val stems = Tier.findById(current.separatedTier)?.layout?.displayStems ?: Stem.entries
        val savedMix = ctrl.sessionStemMixFor(current.id)
        val stemMix = StemMixState.restore(
            levelsPacked = current.stemGainsPacked,
            rememberedLevelsPacked = savedMix?.rememberedLevelsPacked ?: StemMixState.initialRemembered(current.stemGainsPacked),
            soloMask = savedMix?.soloMask ?: 0,
        ).pruneSolo(stems)
        ctrl.setLoop(current.loopStartMs, current.loopEndMs, apply = false)
        ctrl.ensureLoaded(
            current,
            aiOn,
            stemMix.effectiveLevelsPacked(stems, aiSeparated = aiOn && current.isSeparated),
            current.semitones,
            current.speed,
        )
    }

    val analyzeNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        SeparationService.analyzeChords(Locator.context, songId)
    }
    val bpmNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        SeparationService.measureTempo(Locator.context, songId)
    }

    val s = song
    if (s == null) {
        Box(Modifier.fillMaxSize()) {
            DesignBackdrop()
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (songState == PlayerSongState.Loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("곡 정보를 불러오는 중…")
                } else {
                    Text("곡을 찾을 수 없어요")
                    Button(onClick = onBack) { Text("돌아가기") }
                }
            }
        }
        return
    }

    val modelState = chordModelStates[ChordModel.BTC_LARGE]
    val beatModelState = beatModelStates[selectedBeatModel]
    val runningSep = sepState as? SepState.Running
    val analyzingThisSong = (runningSep?.task == SepTask.CHORDS && runningSep.songId == songId) ||
        chordStatus is ChordStatus.Analyzing
    val measuringBpmThisSong = (runningSep?.task == SepTask.TEMPO && runningSep.songId == songId) ||
        rhythmStatus is RhythmStatus.Analyzing
    val analyzeProgress = when {
        runningSep?.task == SepTask.CHORDS && runningSep.songId == songId -> runningSep.progress
        chordStatus is ChordStatus.Analyzing -> (chordStatus as ChordStatus.Analyzing).progress
        else -> 0f
    }
    val otherTaskRunning = runningSep != null && !analyzingThisSong && !measuringBpmThisSong

    fun startAnalysis() {
        if (analyzingThisSong || measuringBpmThisSong || otherTaskRunning) return
        if (modelState == ModelState.Checking || modelState is ModelState.Downloading) return
        if (!Locator.chordModels.isDownloaded(ChordModel.BTC_LARGE)) {
            Locator.chordAnalysis.reportUnavailable(songId, ChordModel.BTC_LARGE)
            return
        }
        Locator.chordAnalysis.clearError(songId)
        analyzeNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun startBpmMeasure() {
        if (analyzingThisSong || measuringBpmThisSong || otherTaskRunning) return
        if (beatModelState == ModelState.Checking || beatModelState is ModelState.Downloading) return
        if (!Locator.beatModels.isDownloaded(selectedBeatModel)) {
            Locator.rhythmAnalysis.reportUnavailable(songId, selectedBeatModel)
            return
        }
        Locator.rhythmAnalysis.clearError(songId)
        bpmNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // 모델 확인·다운로드 중이거나 설치가 끝나면 이전 미설치 오류 배너를 즉시 정리한다.
    LaunchedEffect(songId, modelState, chordStatus) {
        val resolved = modelState == ModelState.Ready ||
            modelState == ModelState.Checking ||
            modelState is ModelState.Downloading
        if (resolved && chordStatus is ChordStatus.ModelUnavailable) {
            Locator.chordAnalysis.clearError(songId)
        }
    }
    LaunchedEffect(songId, beatModelState, rhythmStatus) {
        val resolved = beatModelState == ModelState.Ready ||
            beatModelState == ModelState.Checking ||
            beatModelState is ModelState.Downloading
        if (resolved && rhythmStatus is RhythmStatus.ModelUnavailable) {
            Locator.rhythmAnalysis.clearError(songId)
        }
    }
    val visibleChordMissing = (chordStatus as? ChordStatus.ModelUnavailable)
        ?.takeUnless {
            modelState == ModelState.Ready ||
                modelState == ModelState.Checking ||
                modelState is ModelState.Downloading
        }

    // BPM 분석 여부 (자동 분석 또는 수동 BPM 설정). 미분석 시 BeatAnalyzer를 자동 실행하지 않는다.
    val rhythmKey = remember(savedRhythm?.beatPositions, savedRhythm?.downbeatPositions) {
        ChordBytesKey(savedRhythm?.beatPositions, savedRhythm?.downbeatPositions)
    }
    val detectedGrid = remember(rhythmKey) {
        rhythmKey.first?.let { BeatGrid.fromPositions(it, rhythmKey.second) }
    }
    val hasBpmAnalysis = detectedGrid != null || savedRhythm?.manualBpm != null
    val beatGrid = remember(detectedGrid, savedRhythm?.manualBpm, savedRhythm?.anchorFrame) {
        val manual = savedRhythm?.manualBpm
        when {
            manual != null -> BeatGrid.manual(manual, savedRhythm?.anchorFrame ?: detectedGrid?.anchorFrame ?: 0L)
            detectedGrid != null -> detectedGrid
            else -> null
        }
    }

    val segmentsKey = remember(savedChords?.segmentsBlob) {
        ChordBytesKey(savedChords?.segmentsBlob, null)
    }
    val segments = remember(segmentsKey) {
        segmentsKey.first?.let { savedChords?.decodedSegments() }.orEmpty()
    }
    val originalKey: MusicalKey? = remember(savedChords?.keyTonic, savedChords?.keyIsMinor) {
        savedChords?.musicalKey()
    }

    val durationMs = if (loadedSongId == songId && loadedDurationMs > 0L) loadedDurationMs else s.durationMs
    val totalFrames = durationMs * PIPELINE_SAMPLE_RATE / 1000L
    val measures = remember(segments, totalFrames, beatGrid) {
        ChordAlignment.buildMeasures(segments, totalFrames, beatGrid)
    }

    // 배속·A-B 반복·카포는 빠른 연타 중 이전 Room 방출이 되돌리지 않도록 진행 중 쓰기 수와 직렬화 락으로 보호한다.
    val speedMutex = remember(songId) { Mutex() }
    var pendingSpeedWrites by remember(songId) { mutableIntStateOf(0) }
    var localSpeed by remember(songId) { mutableStateOf(PlaybackSpeed.snap(s.speed)) }
    LaunchedEffect(s.speed, pendingSpeedWrites) {
        if (pendingSpeedWrites == 0) localSpeed = PlaybackSpeed.snap(s.speed)
    }

    val loopMutex = remember(songId) { Mutex() }
    var pendingLoopWrites by remember(songId) { mutableIntStateOf(0) }
    var localLoopStartMs by remember(songId) { mutableStateOf(s.loopStartMs) }
    var localLoopEndMs by remember(songId) { mutableStateOf(s.loopEndMs) }
    LaunchedEffect(s.loopStartMs, s.loopEndMs, pendingLoopWrites) {
        if (pendingLoopWrites == 0) {
            localLoopStartMs = s.loopStartMs
            localLoopEndMs = s.loopEndMs
        }
    }

    val capoMutex = remember(songId) { Mutex() }
    var pendingCapoWrites by remember(songId) { mutableIntStateOf(0) }
    var localCapo by remember(songId) { mutableIntStateOf(savedChords?.capo ?: 0) }
    LaunchedEffect(savedChords?.capo, pendingCapoWrites) {
        if (pendingCapoWrites == 0) {
            savedChords?.capo?.let { localCapo = it.coerceIn(0, 11) }
        }
    }
    fun updateCapo(next: Int) {
        val clamped = next.coerceIn(0, 11)
        if (clamped == localCapo) return
        localCapo = clamped
        if (savedChords != null) {
            pendingCapoWrites++
            Locator.appScope.launch {
                try {
                    capoMutex.withLock { Locator.chordAnalysis.saveCapo(songId, clamped) }
                } finally {
                    pendingCapoWrites = (pendingCapoWrites - 1).coerceAtLeast(0)
                }
            }
        }
    }

    // 현재 이조 반영 후 카포 자동 추천
    val capoRecommendation = remember(segments, s.semitones) {
        KeyEstimator.recommendCapo(segments, semitones = s.semitones)
    }

    // 표기용 조성: 실음 키(원곡 키 + 반음) 기준, 카포 적용 시 기타 모양 키(실음 키 - 카포)로 ♯/♭ 정리
    val soundingKey = remember(originalKey, s.semitones) {
        originalKey?.transpose(s.semitones)
    }
    val shapeKey = remember(soundingKey, localCapo) {
        soundingKey?.transpose(-localCapo)
    }
    val preferFlatsShape = shapeKey?.preferFlats ?: (soundingKey?.preferFlats ?: false)
    val preferFlatsSounding = soundingKey?.preferFlats ?: false

    // 60fps 실시간 들리는 프레임 동기화 (QueuedBeatClock.displayAt 경유)
    val audibleFrameState = remember(songId) { mutableLongStateOf(ctrl.audibleFrame(songId)) }
    LaunchedEffect(songId, playing, loadEpoch, seekEpoch, releaseEpoch) {
        audibleFrameState.longValue = ctrl.audibleFrame(songId)
        if (!playing) return@LaunchedEffect
        while (isActive) {
            withFrameNanos {
                audibleFrameState.longValue = ctrl.audibleFrame(songId)
            }
        }
    }

    // 박·코드가 실제로 바뀔 때만 갱신되는 이산 상태(60fps 진행률과 분리해 지판·마디 그리드 과다 리컴포지션 방지)
    val liveBeatState by remember(measures) {
        derivedStateOf {
            ChordAlignment.snapshotAt(measures, audibleFrameState.longValue)?.let {
                DiscreteChordState(
                    measureIndex = it.measureIndex,
                    slotIndex = it.slotIndex,
                    currentChordId = it.currentChordId,
                    nextChordId = it.nextChordId,
                    beatsUntilNext = it.beatsUntilNext,
                )
            }
        }
    }
    val readSlotProgress: () -> Float = remember(measures) {
        { ChordAlignment.snapshotAt(measures, audibleFrameState.longValue)?.slotProgress ?: 0f }
    }

    // 코드별 선택 보이싱 인덱스 기억 (탭하여 대체 보이싱 전환)
    val voicingSelections = remember(songId) { mutableStateMapOf<Int, Int>() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val landscapeSplit = maxWidth > maxHeight && maxWidth >= 520.dp
        val compactHeight = maxHeight < 520.dp
        val fretboardHeight = when {
            landscapeSplit -> 148.dp
            compactHeight -> 112.dp
            else -> 144.dp
        }

        DesignBackdrop(seed = s.id)
        Column(Modifier.fillMaxSize()) {
            if (landscapeSplit && savedChords != null && measures.isNotEmpty()) {
                // 가로 회전(와이드) 연주 레이아웃: 제목·다시 분석을 생략해 지판과 마디 그리드 공간을 최대 확보한다.
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(0.48f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!hasBpmAnalysis || measuringBpmThisSong) {
                            BpmRequiredNotice(
                                measuring = measuringBpmThisSong,
                                busy = analyzingThisSong || otherTaskRunning,
                                beatModelState = beatModelState,
                                rhythmStatus = rhythmStatus,
                                selectedBeatModel = selectedBeatModel,
                                onMeasureBpm = ::startBpmMeasure,
                                onCancelMeasure = { SeparationService.cancel(Locator.context) },
                                onOpenSettings = onOpenSettings,
                            )
                        }
                        if (analyzingThisSong) {
                            AnalyzeProgressCard(
                                progress = analyzeProgress,
                                onCancel = { SeparationService.cancel(Locator.context) },
                            )
                        } else if (visibleChordMissing != null) {
                            ModelMissingCard(
                                model = visibleChordMissing.model,
                                onOpenSettings = onOpenSettings,
                            )
                        } else if (chordStatus is ChordStatus.Failed) {
                            ErrorNoticeCard(
                                message = (chordStatus as ChordStatus.Failed).message,
                                onRetry = ::startAnalysis,
                            )
                        }
                        LiveChordHeroSection(
                            measures = measures,
                            beatState = liveBeatState,
                            slotProgress = readSlotProgress,
                            semitones = s.semitones,
                            capo = localCapo,
                            preferFlatsShape = preferFlatsShape,
                            preferFlatsSounding = preferFlatsSounding,
                            capoRecommendation = capoRecommendation,
                            voicingSelections = voicingSelections,
                            onCapoChange = ::updateCapo,
                            fretboardHeight = fretboardHeight,
                            compact = true,
                        )
                    }

                    MeasureGridSection(
                        measures = measures,
                        activeMeasureIndex = liveBeatState?.measureIndex ?: -1,
                        activeSlotIndex = liveBeatState?.slotIndex ?: -1,
                        semitones = s.semitones,
                        capo = localCapo,
                        preferFlats = preferFlatsShape,
                        playing = playing,
                        onSeekToMeasure = { measure ->
                            ctrl.seekToFrame(measure.startFrame)
                            audibleFrameState.longValue = measure.startFrame
                        },
                        contentPadding = PaddingValues(vertical = 2.dp),
                        modifier = Modifier
                            .weight(0.52f)
                            .fillMaxHeight(),
                    )
                }
            } else {
                // 세로 또는 미분석 레이아웃: 상단 헤더/안내 + 지판 + 중앙 마디 그리드
                val topMaxFraction = if (savedChords != null && measures.isNotEmpty()) 0.56f else 1f
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { mod ->
                            if (savedChords == null || measures.isEmpty()) {
                                mod.weight(1f).verticalScroll(rememberScrollState())
                            } else if (compactHeight) {
                                mod.heightIn(max = this@BoxWithConstraints.maxHeight * topMaxFraction)
                                    .verticalScroll(rememberScrollState())
                            } else {
                                mod
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = if (compactHeight) 6.dp else 10.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compactHeight) 6.dp else 10.dp),
                ) {
                    ChordHeaderBar(
                        song = s,
                        originalKey = originalKey,
                        analyzing = analyzingThisSong,
                        hasChords = savedChords != null,
                        otherBusy = otherTaskRunning || measuringBpmThisSong,
                        onReanalyze = ::startAnalysis,
                        onCancelAnalyze = { SeparationService.cancel(Locator.context) },
                    )

                    // BPM 미분석 곡: 자동 실행하지 않고 사용자가 눌렀을 때 이 화면에서 바로 BPM을 측정한다.
                    if (!hasBpmAnalysis || measuringBpmThisSong) {
                        BpmRequiredNotice(
                            measuring = measuringBpmThisSong,
                            busy = analyzingThisSong || otherTaskRunning,
                            beatModelState = beatModelState,
                            rhythmStatus = rhythmStatus,
                            selectedBeatModel = selectedBeatModel,
                            onMeasureBpm = ::startBpmMeasure,
                            onCancelMeasure = { SeparationService.cancel(Locator.context) },
                            onOpenSettings = onOpenSettings,
                        )
                    }

                    if (analyzingThisSong) {
                        AnalyzeProgressCard(
                            progress = analyzeProgress,
                            onCancel = { SeparationService.cancel(Locator.context) },
                        )
                    } else if (visibleChordMissing != null) {
                        ModelMissingCard(
                            model = visibleChordMissing.model,
                            onOpenSettings = onOpenSettings,
                        )
                    } else if (chordStatus is ChordStatus.Failed) {
                        ErrorNoticeCard(
                            message = (chordStatus as ChordStatus.Failed).message,
                            onRetry = ::startAnalysis,
                        )
                    }

                    if (savedChords == null || measures.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        EmptyChordsPanel(
                            modelState = modelState,
                            analyzing = analyzingThisSong,
                            otherBusy = measuringBpmThisSong || otherTaskRunning,
                            busyLabel = when (runningSep?.task) {
                                SepTask.SEPARATION -> "스템 분리 중…"
                                SepTask.TEMPO -> "BPM 측정 중…"
                                else -> if (measuringBpmThisSong) "BPM 측정 중…" else null
                            },
                            onStartAnalysis = ::startAnalysis,
                            onOpenSettings = onOpenSettings,
                        )
                    } else {
                        LiveChordHeroSection(
                            measures = measures,
                            beatState = liveBeatState,
                            slotProgress = readSlotProgress,
                            semitones = s.semitones,
                            capo = localCapo,
                            preferFlatsShape = preferFlatsShape,
                            preferFlatsSounding = preferFlatsSounding,
                            capoRecommendation = capoRecommendation,
                            voicingSelections = voicingSelections,
                            onCapoChange = ::updateCapo,
                            fretboardHeight = fretboardHeight,
                            compact = compactHeight,
                        )
                    }
                }

                if (savedChords != null && measures.isNotEmpty()) {
                    // 중앙: 마디별 코드 악보 그리드 (현재 마디 하이라이트 + 자동 스크롤 + 탭 시크)
                    MeasureGridSection(
                        measures = measures,
                        activeMeasureIndex = liveBeatState?.measureIndex ?: -1,
                        activeSlotIndex = liveBeatState?.slotIndex ?: -1,
                        semitones = s.semitones,
                        capo = localCapo,
                        preferFlats = preferFlatsShape,
                        playing = playing,
                        onSeekToMeasure = { measure ->
                            ctrl.seekToFrame(measure.startFrame)
                            audibleFrameState.longValue = measure.startFrame
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }

            // 하단: 연주용 미니 컨트롤 (재생/일시정지, 배속, A-B 구간 반복, 카포)
            ChordMiniControlBar(
                songId = s.id,
                speed = localSpeed,
                loopStartMs = localLoopStartMs,
                loopEndMs = localLoopEndMs,
                durationMs = durationMs,
                playing = playing,
                capo = localCapo,
                hasChords = savedChords != null,
                onBack = if (topBarHidden) onBack else null,
                onPlayPause = { ctrl.playPause() },
                onStepSpeed = { deltaSteps ->
                    val next = PlaybackSpeed.step(localSpeed, deltaSteps)
                    if (next != localSpeed) {
                        localSpeed = next
                        ctrl.setSpeed(next)
                        pendingSpeedWrites++
                        Locator.appScope.launch {
                            try {
                                speedMutex.withLock { Locator.songDao.updateSpeed(songId, next) }
                            } finally {
                                pendingSpeedWrites = (pendingSpeedWrites - 1).coerceAtLeast(0)
                            }
                        }
                    }
                },
                onResetSpeed = {
                    if (localSpeed != PlaybackSpeed.DEFAULT) {
                        localSpeed = PlaybackSpeed.DEFAULT
                        ctrl.setSpeed(PlaybackSpeed.DEFAULT)
                        pendingSpeedWrites++
                        Locator.appScope.launch {
                            try {
                                speedMutex.withLock { Locator.songDao.updateSpeed(songId, PlaybackSpeed.DEFAULT) }
                            } finally {
                                pendingSpeedWrites = (pendingSpeedWrites - 1).coerceAtLeast(0)
                            }
                        }
                    }
                },
                onSetLoopPoint = { isStart ->
                    val mark = ctrl.positionMs()
                    val clamped = PlaybackSkip.clamp(mark, durationMs)
                    val (start, end) = PlaybackLoop.applyPoint(localLoopStartMs, localLoopEndMs, clamped, isStart)
                    localLoopStartMs = start
                    localLoopEndMs = end
                    ctrl.setLoop(start, end)
                    pendingLoopWrites++
                    Locator.appScope.launch {
                        try {
                            loopMutex.withLock { Locator.songDao.updateLoop(songId, start, end) }
                        } finally {
                            pendingLoopWrites = (pendingLoopWrites - 1).coerceAtLeast(0)
                        }
                    }
                },
                onClearLoop = {
                    localLoopStartMs = null
                    localLoopEndMs = null
                    ctrl.setLoop(null, null)
                    pendingLoopWrites++
                    Locator.appScope.launch {
                        try {
                            loopMutex.withLock { Locator.songDao.updateLoop(songId, null, null) }
                        } finally {
                            pendingLoopWrites = (pendingLoopWrites - 1).coerceAtLeast(0)
                        }
                    }
                },
                onStepCapo = { delta -> updateCapo(localCapo + delta) },
            )
        }
    }
}

@Composable
private fun ChordHeaderBar(
    song: Song,
    originalKey: MusicalKey?,
    analyzing: Boolean,
    hasChords: Boolean,
    otherBusy: Boolean,
    onReanalyze: () -> Unit,
    onCancelAnalyze: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = song.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (originalKey != null) {
                Text(
                    text = "키 ${originalKey.displayWithTranspose(song.semitones)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (hasChords) {
            if (analyzing) {
                TextButton(onClick = onCancelAnalyze) { Text("취소") }
            } else {
                TextButton(onClick = onReanalyze, enabled = !otherBusy) { Text("다시 분석") }
            }
        }
    }
}

@Composable
private fun BpmRequiredNotice(
    measuring: Boolean,
    busy: Boolean,
    beatModelState: ModelState?,
    rhythmStatus: RhythmStatus?,
    selectedBeatModel: BeatModel,
    onMeasureBpm: () -> Unit,
    onCancelMeasure: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val missingModel = beatModelState != ModelState.Ready &&
        beatModelState != ModelState.Checking &&
        beatModelState !is ModelState.Downloading && (
            rhythmStatus is RhythmStatus.ModelUnavailable ||
                beatModelState == ModelState.NotDownloaded ||
                beatModelState is ModelState.Failed
            )
    val failedMessage = (rhythmStatus as? RhythmStatus.Failed)?.message

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (failedMessage != null) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (failedMessage != null) MaterialTheme.colorScheme.onErrorContainer
        else MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when {
                        measuring -> "${selectedBeatModel.label}로 BPM과 박자를 측정하고 있어요…"
                        failedMessage != null -> failedMessage
                        missingModel -> "BPM 모델(${selectedBeatModel.label})을 다운로드하면 여기서 바로 BPM을 측정해 마디에 맞출 수 있어요."
                        beatModelState is ModelState.Downloading ->
                            "BPM 모델 다운로드 중… ${(beatModelState.progress * 100).roundToInt()}%"
                        else -> "BPM 분석이 안 된 곡이에요. BPM을 측정하면 마디·박에 맞춰 정확히 표시돼요."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                when {
                    measuring -> TextButton(onClick = onCancelMeasure) { Text("취소") }
                    missingModel -> TextButton(onClick = onOpenSettings) { Text("설정") }
                    else -> TextButton(
                        onClick = onMeasureBpm,
                        enabled = !busy && beatModelState != ModelState.Checking && beatModelState !is ModelState.Downloading,
                    ) { Text("BPM 측정") }
                }
            }
            if (measuring) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun AnalyzeProgressCard(progress: Float, onCancel: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "코드와 원곡 키를 분석하고 있어요… ${(progress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = onCancel) { Text("취소") }
            }
            if (progress > 0f) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ModelMissingCard(model: ChordModel, onOpenSettings: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "설정에서 '${model.label}'(약 ${model.approxSizeMb} MB) 모델을 다운로드해 주세요.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenSettings) { Text("설정") }
        }
    }
}

@Composable
private fun ErrorNoticeCard(message: String, onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onRetry) { Text("재시도") }
        }
    }
}

@Composable
private fun EmptyChordsPanel(
    modelState: ModelState?,
    analyzing: Boolean,
    otherBusy: Boolean,
    busyLabel: String?,
    onStartAnalysis: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    StudioPanel {
        StatusBadge("1회 분석 · 오프라인 저장", active = true)
        Text("이 곡의 코드를 먼저 분석해 둘까요?", style = MaterialTheme.typography.titleMedium)
        Text(
            "곡 전체 코드 진행과 원곡 키를 한 번 분석해 저장해 두면, 재생할 때마다 박자에 맞춰 실시간으로 코드와 기타 운지표를 보여 드려요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (modelState) {
            ModelState.NotDownloaded, is ModelState.Failed -> {
                Text(
                    "코드 분석 모델(${ChordModel.BTC_LARGE.label}, 약 ${ChordModel.BTC_LARGE.approxSizeMb} MB)이 아직 설치되지 않았어요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("설정에서 모델 다운로드")
                }
            }
            ModelState.Checking -> {
                Text("코드 분석 모델을 확인하고 있어요…", style = MaterialTheme.typography.bodySmall)
            }
            is ModelState.Downloading -> {
                Text(
                    "코드 분석 모델 다운로드 중… ${(modelState.progress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                )
                LinearProgressIndicator(progress = { modelState.progress }, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                Button(
                    onClick = onStartAnalysis,
                    enabled = !analyzing && !otherBusy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        when {
                            analyzing -> "코드 분석 중…"
                            busyLabel != null -> busyLabel
                            else -> "코드 분석 시작"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveChordHeroSection(
    measures: List<ChordMeasure>,
    beatState: DiscreteChordState?,
    slotProgress: () -> Float,
    semitones: Int,
    capo: Int,
    preferFlatsShape: Boolean,
    preferFlatsSounding: Boolean,
    capoRecommendation: CapoRecommendation,
    voicingSelections: MutableMap<Int, Int>,
    onCapoChange: (Int) -> Unit,
    fretboardHeight: Dp = 144.dp,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val soundingCurrent = beatState?.currentChordId
        ?.let { ChordSymbol.fromBtcId(it)?.transpose(semitones) }
    val shapeCurrent = soundingCurrent?.capoShape(capo)
    val soundingNext = beatState?.nextChordId
        ?.let { ChordSymbol.fromBtcId(it)?.transpose(semitones) }
    val shapeNext = soundingNext?.capoShape(capo)

    val voicings = remember(shapeCurrent?.btcId) {
        shapeCurrent?.let { GuitarVoicings.forChord(it) }.orEmpty()
    }
    val selectedIdx = shapeCurrent?.let {
        val raw = voicingSelections[it.btcId] ?: 0
        if (voicings.isNotEmpty()) raw % voicings.size else 0
    } ?: 0
    val activeVoicing = voicings.getOrNull(selectedIdx)

    val displayCurrentName = shapeCurrent?.format(preferFlatsShape) ?: "N.C."
    val displayNextName = shapeNext?.format(preferFlatsShape) ?: if (beatState?.nextChordId != null) "N.C." else null
    val activeMeasure = beatState?.measureIndex?.let { measures.getOrNull(it) }
    val beatsInBar = activeMeasure?.slots?.size ?: 4
    val showCapoRec = capoRecommendation.capo != capo &&
        capoRecommendation.openRatio > capoRecommendation.openRatioAtZero + 0.12f

    HorizontalFretboardCard(
        chordName = displayCurrentName,
        soundingChordName = soundingCurrent?.format(preferFlatsSounding),
        nextChordName = displayNextName,
        beatsUntilNext = beatState?.beatsUntilNext,
        beatInBar = beatState?.slotIndex ?: 0,
        beatsInBar = beatsInBar,
        slotProgress = slotProgress,
        capo = capo,
        voicing = activeVoicing,
        voicingIndex = selectedIdx,
        voicingCount = voicings.size,
        onCycleVoicing = {
            val chord = shapeCurrent ?: return@HorizontalFretboardCard
            if (voicings.size > 1) {
                voicingSelections[chord.btcId] = (selectedIdx + 1) % voicings.size
            }
        },
        recommendedCapoChip = if (showCapoRec) {
            {
                val pct = (capoRecommendation.openRatio * 100).roundToInt()
                Surface(
                    onClick = { onCapoChange(capoRecommendation.capo) },
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = "추천 카포 ${capoRecommendation.capo} (오픈코드 ${pct}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        } else {
            null
        },
        fretboardHeight = fretboardHeight,
        compact = compact,
        modifier = modifier,
    )
}

@Composable
private fun MeasureGridSection(
    measures: List<ChordMeasure>,
    activeMeasureIndex: Int,
    activeSlotIndex: Int,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
    playing: Boolean,
    onSeekToMeasure: (ChordMeasure) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    modifier: Modifier = Modifier,
) {
    val gridState = rememberLazyGridState()

    // 재생 중 현재 마디가 바뀌면 자연스럽게 자동 스크롤 (사용자가 직접 드래그 중일 때는 방해하지 않음)
    LaunchedEffect(activeMeasureIndex, playing) {
        if (activeMeasureIndex < 0 || !playing) return@LaunchedEffect
        if (gridState.isScrollInProgress) return@LaunchedEffect
        val visible = gridState.layoutInfo.visibleItemsInfo
        val isComfortablyVisible = visible.any {
            it.index == activeMeasureIndex && it.offset.y >= 0 &&
                it.offset.y + it.size.height <= gridState.layoutInfo.viewportEndOffset - 24
        }
        if (!isComfortablyVisible) {
            val target = (activeMeasureIndex - 2).coerceAtLeast(0)
            gridState.animateScrollToItem(target)
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        state = gridState,
        modifier = modifier,
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(measures, key = { it.index }) { measure ->
            val isActiveMeasure = measure.index == activeMeasureIndex
            val activeSlotIdx = if (isActiveMeasure) activeSlotIndex else -1
            MeasureCell(
                measure = measure,
                active = isActiveMeasure,
                activeSlotIndex = activeSlotIdx,
                semitones = semitones,
                capo = capo,
                preferFlats = preferFlats,
                onClick = { onSeekToMeasure(measure) },
            )
        }
    }
}

@Composable
private fun MeasureCell(
    measure: ChordMeasure,
    active: Boolean,
    activeSlotIndex: Int,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (active) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val border = if (active) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick),
        shape = MaterialTheme.shapes.small,
        color = bg,
        border = border,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${measure.index + 1}",
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                measure.slots.forEachIndexed { idx, slot ->
                    val isActiveBeat = idx == activeSlotIndex
                    val label = if (slot.continuation) {
                        "·"
                    } else {
                        val symbol = ChordSymbol.fromBtcId(slot.chordId)
                            ?.transpose(semitones)
                            ?.capoShape(capo)
                        symbol?.format(preferFlats) ?: "—"
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(MaterialTheme.shapes.extraSmall)
                            .background(
                                if (isActiveBeat) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surface.copy(alpha = 0.45f)
                                },
                            )
                            .padding(horizontal = 2.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (!slot.continuation) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = when {
                                isActiveBeat -> MaterialTheme.colorScheme.onPrimary
                                slot.continuation -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.onSurface
                            },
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
private fun ChordMiniControlBar(
    songId: Long,
    speed: Float,
    loopStartMs: Long?,
    loopEndMs: Long?,
    durationMs: Long,
    playing: Boolean,
    capo: Int,
    hasChords: Boolean,
    onBack: (() -> Unit)? = null,
    onPlayPause: () -> Unit,
    onStepSpeed: (Int) -> Unit,
    onResetSpeed: () -> Unit,
    onSetLoopPoint: (Boolean) -> Unit,
    onClearLoop: () -> Unit,
    onStepCapo: (Int) -> Unit,
) {
    val loopArmed = PlaybackLoop.isArmed(loopStartMs, loopEndMs) &&
        (durationMs <= 0L || PlaybackLoop.startsInside(loopStartMs ?: 0L, durationMs))
    val hasAnyLoopPoint = loopStartMs != null || loopEndMs != null
    var loopExpanded by remember(songId) { mutableStateOf(hasAnyLoopPoint) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "뒤로",
                        )
                    }
                }
                // 재생 / 일시정지
                FilledIconButton(
                    onClick = onPlayPause,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                        ),
                        contentDescription = if (playing) "일시정지" else "재생",
                    )
                }

                // 배속 조절
                MiniStepperPill(
                    label = PlaybackSpeed.formatMultiplier(speed),
                    enabled = true,
                    onMinus = { onStepSpeed(-1) },
                    onCenterClick = onResetSpeed,
                    onPlus = { onStepSpeed(1) },
                    modifier = Modifier.weight(1f),
                )

                // 카포 조절
                MiniStepperPill(
                    label = "카포 $capo",
                    enabled = hasChords,
                    onMinus = { onStepCapo(-1) },
                    onCenterClick = { onStepCapo(-capo) },
                    onPlus = { onStepCapo(1) },
                    modifier = Modifier.weight(1f),
                )

                // A-B 구간 반복 토글 버튼
                CompactLoopChip(
                    label = if (loopArmed) "A-B ON" else "A-B",
                    active = loopArmed || loopExpanded,
                    onClick = { loopExpanded = !loopExpanded },
                )
            }

            if (loopExpanded) {
                // A-B 구간 반복 컴팩트 바
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CompactLoopChip(
                        label = loopStartMs?.let { "A ${formatTime(it)}" } ?: "A 시작",
                        active = loopStartMs != null,
                        onClick = { onSetLoopPoint(true) },
                    )
                    CompactLoopChip(
                        label = loopEndMs?.let { "B ${formatTime(it)}" } ?: "B 끝",
                        active = loopEndMs != null,
                        onClick = { onSetLoopPoint(false) },
                    )
                    if (loopArmed) {
                        Text(
                            "반복 중",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (hasAnyLoopPoint) {
                        TextButton(
                            onClick = {
                                onClearLoop()
                                loopExpanded = false
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text("반복 해제", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniStepperPill(
    label: String,
    enabled: Boolean,
    onMinus: () -> Unit,
    onCenterClick: () -> Unit,
    onPlus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.height(40.dp),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxSize()
                    .clickable(enabled = enabled, role = Role.Button, onClick = onMinus),
                contentAlignment = Alignment.Center,
            ) {
                Text("−", style = MaterialTheme.typography.titleMedium)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clickable(enabled = enabled, role = Role.Button, onClick = onCenterClick),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxSize()
                    .clickable(enabled = enabled, role = Role.Button, onClick = onPlus),
                contentAlignment = Alignment.Center,
            ) {
                Text("+", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

private data class DiscreteChordState(
    val measureIndex: Int,
    val slotIndex: Int,
    val currentChordId: Int,
    val nextChordId: Int?,
    val beatsUntilNext: Int?,
)

private class ChordBytesKey(val first: ByteArray?, val second: ByteArray?) {
    override fun equals(other: Any?): Boolean = other is ChordBytesKey &&
        first.contentEquals(other.first) && second.contentEquals(other.second)

    override fun hashCode(): Int =
        31 * (first?.contentHashCode() ?: 0) + (second?.contentHashCode() ?: 0)
}

@Composable
private fun CompactLoopChip(label: String, active: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraSmall,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}
