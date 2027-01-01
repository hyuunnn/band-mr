package com.bandmr.app.ui.chords

import android.Manifest
import android.content.res.Configuration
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
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.MetronomeSettings
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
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
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import com.bandmr.app.playback.PlaybackService
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.rhythm.RhythmStatus
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.Tier
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.player.PlayerSongState
import com.bandmr.app.ui.player.displayDurationMs
import com.bandmr.app.ui.player.rememberPlayerSongState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

internal fun isChordLandscapeSplit(config: Configuration): Boolean =
    config.screenWidthDp > config.screenHeightDp && config.screenWidthDp >= 520

/** 그리드 가용 폭과 시스템 글꼴 배율에 맞춰 4코드 마디가 겹치지 않도록 1열/2열을 결정한다. */
internal fun chordGridColumns(gridWidthDp: Float, fontScale: Float): Int {
    val minTwoColWidth = 280f * fontScale.coerceAtLeast(1f)
    return if (gridWidthDp >= minTwoColWidth) 2 else 1
}

internal fun effectiveScrollBottomMarginPx(
    viewportEndPx: Int,
    rowHeightPx: Int,
    desiredMarginPx: Int,
): Int {
    if (viewportEndPx <= 0 || rowHeightPx <= 0) return desiredMarginPx
    return minOf(desiredMarginPx, (viewportEndPx - rowHeightPx).coerceAtLeast(0))
}

internal fun isMeasureComfortablyVisible(
    itemTopPx: Int,
    itemHeightPx: Int,
    viewportEndPx: Int,
    bottomMarginPx: Int,
): Boolean {
    if (itemTopPx < 0) return false
    if (viewportEndPx <= itemHeightPx) return itemTopPx == 0
    val effectiveMargin = effectiveScrollBottomMarginPx(viewportEndPx, itemHeightPx, bottomMarginPx)
    return itemTopPx + itemHeightPx <= viewportEndPx - effectiveMargin
}

/**
 * 뷰포트에 2행 + 여백이 여유 있게 들어가면 1행 위(문맥 행)부터 보여 주고,
 * 분할화면·작은 창·큰 글꼴 등으로 2행이 안 들어가면 현재 마디 행을 최상단에 맞춰 잘림·반복 스크롤을 막는다.
 */
internal fun chordAutoScrollTarget(
    activeMeasureIndex: Int,
    columns: Int,
    viewportEndPx: Int,
    rowHeightPx: Int,
    rowSpacingPx: Int,
    bottomMarginPx: Int,
): Int {
    if (activeMeasureIndex <= 0) return 0
    val cols = columns.coerceAtLeast(1)
    val activeRowStart = (activeMeasureIndex / cols) * cols
    val prevRowStart = (activeRowStart - cols).coerceAtLeast(0)
    if (viewportEndPx <= 0 || rowHeightPx <= 0) return prevRowStart
    val twoRowsNeed = rowHeightPx * 2 + rowSpacingPx + bottomMarginPx
    return if (viewportEndPx >= twoRowsNeed) prevRowStart else activeRowStart
}

/** 미설치 오류는 모델 설치가 실제로 끝난 뒤에만 지운다. 확인·다운로드 중에는 취소·실패 시 복원할 수 있게 보존한다. */
internal fun shouldClearModelUnavailableError(modelState: ModelState?): Boolean =
    modelState == ModelState.Ready

/** 확인·다운로드·설치 중에는 숨기고, 미설치·실패 상태에서는 남아 있는 미설치 오류 배너를 보여 준다. */
internal fun visibleChordModelError(
    status: ChordStatus?,
    modelState: ModelState?,
): ChordStatus.ModelUnavailable? =
    (status as? ChordStatus.ModelUnavailable)?.takeUnless {
        modelState == ModelState.Ready ||
            modelState == ModelState.Checking ||
            modelState is ModelState.Downloading
    }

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
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val landscapeSplit = isChordLandscapeSplit(LocalConfiguration.current)
    val songs = remember(songId) { Locator.songDao.observe(songId) }
    val songState = rememberPlayerSongState(songId, songs)
    val song = (songState as? PlayerSongState.Ready)?.song
    val rhythmLoadState by remember(songId) {
        Locator.database.songRhythmDao().observe(songId).map { OptionalLoadState.Loaded(it) }
    }.collectAsState(initial = OptionalLoadState.Loading)
    val chordsLoadState by remember(songId) {
        Locator.songChordsDao.observe(songId).map { OptionalLoadState.Loaded(it) }
    }.collectAsState(initial = OptionalLoadState.Loading)
    val savedRhythm = (rhythmLoadState as? OptionalLoadState.Loaded)?.value
    val savedChords = (chordsLoadState as? OptionalLoadState.Loaded)?.value
    val rhythmLoaded = rhythmLoadState is OptionalLoadState.Loaded
    val chordsLoaded = chordsLoadState is OptionalLoadState.Loaded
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
    val preparingSongId by ctrl.preparingSongId.collectAsState()
    val prepareFailedSongId by ctrl.prepareFailedSongId.collectAsState()
    val loadEpoch by ctrl.loadEpoch.collectAsState()
    val seekEpoch by ctrl.seekEpoch.collectAsState()
    val releaseEpoch by ctrl.releaseEpoch.collectAsState()

    // 화면 진입 중 곡이 삭제되면 컨트롤러도 해제한다.
    LaunchedEffect(songId, songState == PlayerSongState.Missing) {
        if (songState == PlayerSongState.Missing && ctrl.currentSongId() == songId) {
            ctrl.release()
        }
    }

    // 진입 시 컨트롤러가 이미 이 곡을 들고 있으면 비동기 DB 커밋 전 구 Room 값으로 되돌리지 않는다.
    val initialLive = remember(songId) { ctrl.liveParamsFor(songId) }
    val initialSessionMix = remember(songId) { ctrl.sessionStemMixFor(songId) }
    val speedMutex = remember(songId) { Mutex() }
    var editedSpeed by remember(songId) { mutableStateOf(initialLive?.speed) }

    // 프로세스 복원 등으로 코드 악보 화면에 바로 진입해도 AI OFF 보컬 제거 강도를 동기화한다.
    // 이미 라이브 값이 적용된 경우(플레이어에서 변경 직후 진입) 늦게 커밋된 저장값으로 덮지 않는다.
    LaunchedEffect(Unit) {
        if (ctrl.liveVocalStrength() == null) {
            ctrl.setVocalStrength(Locator.settings.vocalStrength.first())
        }
    }

    // 알림 종료·백그라운드 분리 완료·AI 모드 전환·이탈 복귀 시 현재 편집값을 유지하며 엔진을 동기화한다.
    // 이미 같은 곡·모드·스템으로 활성/준비 중이면 라이브 엔진의 파라미터를 구 DB 값으로 덮어쓰지 않는다.
    LaunchedEffect(song?.id, song?.separatedTier, song?.stemsDir, aiOn, releaseEpoch) {
        val current = song ?: return@LaunchedEffect
        if (ctrl.isLoadedOrPreparingFor(current, aiOn)) return@LaunchedEffect
        val layout = Tier.findById(current.separatedTier)?.layout
            ?: if (current.isSeparated) {
                current.stemsDir?.let { dir -> withContext(Dispatchers.IO) { StemFiles.detectLayout(File(dir)) } }
            } else {
                null
            }
        val stems = layout?.displayStems ?: Stem.entries
        val savedMix = ctrl.sessionStemMixFor(current.id) ?: initialSessionMix
        val stemMix = StemMixState.restore(
            levelsPacked = current.stemGainsPacked,
            rememberedLevelsPacked = savedMix?.rememberedLevelsPacked ?: StemMixState.initialRemembered(current.stemGainsPacked),
            soloMask = savedMix?.soloMask ?: 0,
        ).pruneSolo(stems)
        val activeLoopStart = if (initialLive != null) initialLive.loopStartMs else current.loopStartMs
        val activeLoopEnd = if (initialLive != null) initialLive.loopEndMs else current.loopEndMs
        val activeSpeed = editedSpeed ?: PlaybackSpeed.snap(current.speed)
        val activeSemitones = initialLive?.semitones ?: current.semitones
        ctrl.updateSessionStemMix(current.id, stemMix.soloMask, stemMix.rememberedLevelsPacked)
        ctrl.setLoop(activeLoopStart, activeLoopEnd, apply = false)
        ctrl.ensureLoaded(
            current,
            aiOn,
            stemMix.effectiveLevelsPacked(stems, aiSeparated = aiOn && current.isSeparated),
            activeSemitones,
            activeSpeed,
        )
    }

    val rhythmCompletedEpoch by remember(songId) {
        Locator.rhythmAnalysis.completedEpoch.map { it[songId] ?: 0L }.distinctUntilChanged()
    }.collectAsState(initial = Locator.rhythmAnalysis.completedEpoch.value[songId] ?: 0L)

    val playbackNotifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && ctrl.isPlaying.value) PlaybackService.start(Locator.context)
    }
    var wasPlaying by remember(songId) { mutableStateOf(playing) }
    LaunchedEffect(playing) {
        val startedPlaying = playing && !wasPlaying
        wasPlaying = playing
        if (!startedPlaying) return@LaunchedEffect
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            Locator.context, Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            playbackNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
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
    if (s == null || !chordsLoaded || !rhythmLoaded) {
        Box(Modifier.fillMaxSize()) {
            DesignBackdrop()
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (songState == PlayerSongState.Missing) {
                    Text("곡을 찾을 수 없어요")
                    Button(onClick = onBack) { Text("돌아가기") }
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("곡 정보를 불러오는 중…")
                }
            }
            // 가로 모드에서는 상단바를 숨기므로 로딩 중에도 돌아갈 방법을 둔다.
            if (landscapeSplit && songState != PlayerSongState.Missing) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "뒤로",
                    )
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

    // 모델 설치는 완료(Ready)됐을 때만 이전 미설치 오류를 지운다. 확인·다운로드 중에는 오류를 보존하고
    // 배너만 숨겨, 다운로드가 취소·실패하면 미설치 안내가 다시 나타나게 한다.
    LaunchedEffect(songId, modelState, chordStatus) {
        if (shouldClearModelUnavailableError(modelState) && chordStatus is ChordStatus.ModelUnavailable) {
            Locator.chordAnalysis.clearError(songId)
        }
    }
    LaunchedEffect(songId, beatModelState, rhythmStatus) {
        if (shouldClearModelUnavailableError(beatModelState) && rhythmStatus is RhythmStatus.ModelUnavailable) {
            Locator.rhythmAnalysis.clearError(songId)
        }
    }
    val visibleChordMissing = visibleChordModelError(chordStatus, modelState)

    // BPM 분석 여부 (자동 분석 또는 수동 BPM 설정). 미분석 시 BeatAnalyzer를 자동 실행하지 않는다.
    val rhythmKey = ChordBytesKey(savedRhythm?.beatPositions, savedRhythm?.downbeatPositions)
    val detectedGrid = remember(rhythmKey) {
        rhythmKey.first?.let { BeatGrid.fromPositions(it, rhythmKey.second) }
    }
    val hasBpmAnalysis = detectedGrid != null || savedRhythm?.manualBpm != null
    val beatGrid = remember(detectedGrid, savedRhythm?.manualBpm, savedRhythm?.anchorFrame) {
        val manual = savedRhythm?.manualBpm
        when {
            manual != null -> BeatGrid.manual(manual, savedRhythm.anchorFrame ?: detectedGrid?.anchorFrame ?: 0L)
            detectedGrid != null -> detectedGrid
            else -> null
        }
    }

    // 엔진에 아직 이 곡의 메트로놈이 없거나(프로세스 복원 등) 반영된 이후 BPM 측정이 새로 완료됐을 때만 동기화한다.
    // 진입 직후 무조건 호출하면 PlayerScreen에서 방금 바꾼 메트로놈·카운트인(비동기 DB 커밋 전)을 구값으로 덮어쓸 수 있다.
    LaunchedEffect(songId, savedRhythm, beatGrid, rhythmCompletedEpoch) {
        val existing = ctrl.metronomeFor(songId)
        val syncedEpoch = ctrl.metronomeEpochFor(songId)
        val analysisUpdated = rhythmCompletedEpoch > 0L && rhythmCompletedEpoch > syncedEpoch
        if (existing != null && !analysisUpdated) return@LaunchedEffect

        val (rhythm, grid) = if (analysisUpdated) {
            // completedEpoch 증가는 Room Flow 방출보다 먼저 도착하므로 커밋된 행을 직접 읽어 최신 격자를 확보한다.
            val committed = withContext(Dispatchers.IO) {
                Locator.database.songRhythmDao().get(songId)
            } ?: return@LaunchedEffect
            val freshDetected = committed.beatPositions?.let {
                BeatGrid.fromPositions(it, committed.downbeatPositions)
            }
            val freshGrid = committed.manualBpm?.let {
                BeatGrid.manual(it, committed.anchorFrame ?: freshDetected?.anchorFrame ?: 0L)
            } ?: freshDetected ?: return@LaunchedEffect
            committed to freshGrid
        } else {
            val saved = savedRhythm ?: return@LaunchedEffect
            val fallbackGrid = beatGrid ?: if (saved.clickEnabled || saved.countInBeats > 0) {
                BeatGrid.manual(BeatGrid.DEFAULT_BPM, saved.anchorFrame ?: 0L)
            } else {
                return@LaunchedEffect
            }
            saved to fallbackGrid
        }

        val live = ctrl.metronomeFor(songId)
        val settings = if (live != null && analysisUpdated) {
            live.copy(grid = grid)
        } else {
            MetronomeSettings(
                grid = grid,
                clickEnabled = rhythm.clickEnabled,
                countInBeats = rhythm.countInBeats.coerceIn(0, MetronomeSettings.MAX_COUNT_IN_BEATS),
                volume = rhythm.clickVolume,
                subdivision = BeatGrid.normalizeSubdivision(rhythm.subdivision),
            )
        }
        ctrl.setMetronome(songId, settings, completedEpoch = rhythmCompletedEpoch)
    }

    val segmentsKey = ChordBytesKey(savedChords?.segmentsBlob, null)
    val segments = remember(segmentsKey) {
        segmentsKey.first?.let { savedChords?.decodedSegments() }.orEmpty()
    }
    val originalKey: MusicalKey? = remember(savedChords?.keyTonic, savedChords?.keyIsMinor) {
        savedChords?.musicalKey()
    }

    val durationMs = displayDurationMs(songId, loadedSongId, loadedDurationMs, s.durationMs)
    val totalFrames = durationMs * PIPELINE_SAMPLE_RATE / 1000L
    val measures = remember(segments, totalFrames, beatGrid) {
        ChordAlignment.buildMeasures(segments, totalFrames, beatGrid)
    }

    // 연타 콜백이 리컴포지션 전 값으로 계산되지 않도록 최신 상태를 직접 읽는다.
    fun currentSpeed(): Float = editedSpeed ?: PlaybackSpeed.snap(s.speed)
    val localSpeed = currentSpeed()

    var editedCapo by remember(songId) { mutableStateOf<Int?>(null) }
    fun currentCapo(): Int = editedCapo ?: (savedChords?.capo ?: 0).coerceIn(0, 11)
    val localCapo = currentCapo()
    val hasChords = savedChords != null && measures.isNotEmpty()
    fun updateCapo(next: Int) {
        val clamped = next.coerceIn(0, 11)
        if (clamped == currentCapo()) return
        editedCapo = clamped
        if (hasChords) {
            Locator.appScope.launch {
                Locator.chordAnalysis.saveCapo(songId, clamped)
            }
        }
    }
    fun stepSpeed(deltaSteps: Int) {
        val current = currentSpeed()
        val next = PlaybackSpeed.step(current, deltaSteps)
        if (next != current) {
            editedSpeed = next
            if (ctrl.currentSongId() == songId) ctrl.setSpeed(next)
            Locator.appScope.launch {
                speedMutex.withLock { Locator.songDao.updateSpeed(songId, next) }
            }
        }
    }
    fun resetSpeed() {
        val current = currentSpeed()
        if (current != PlaybackSpeed.DEFAULT) {
            editedSpeed = PlaybackSpeed.DEFAULT
            if (ctrl.currentSongId() == songId) ctrl.setSpeed(PlaybackSpeed.DEFAULT)
            Locator.appScope.launch {
                speedMutex.withLock { Locator.songDao.updateSpeed(songId, PlaybackSpeed.DEFAULT) }
            }
        }
    }

    val activeSemitones = initialLive?.semitones ?: s.semitones

    // 현재 이조 반영 후 카포 자동 추천
    val capoRecommendation = remember(segments, activeSemitones) {
        KeyEstimator.recommendCapo(segments, semitones = activeSemitones)
    }

    // 표기용 조성: 실음 키(원곡 키 + 반음) 기준, 카포 적용 시 기타 모양 키(실음 키 - 카포)로 ♯/♭ 정리
    val soundingKey = remember(originalKey, activeSemitones) {
        originalKey?.transpose(activeSemitones)
    }
    val shapeKey = remember(soundingKey, localCapo) {
        soundingKey?.transpose(-localCapo)
    }
    val preferFlatsShape = shapeKey?.preferFlats ?: (soundingKey?.preferFlats ?: false)
    val preferFlatsSounding = soundingKey?.preferFlats ?: false

    // 60fps 실시간 들리는 프레임 동기화 (악보가 있을 때만 엔진 락을 잡고 폴링한다)
    val hasMeasures = measures.isNotEmpty()
    val audibleFrameState = remember(songId) { mutableLongStateOf(ctrl.audibleFrame(songId)) }
    LaunchedEffect(songId, playing, hasMeasures, loadEpoch, seekEpoch, releaseEpoch) {
        if (!hasMeasures) return@LaunchedEffect
        audibleFrameState.longValue = ctrl.audibleFrame(songId)
        if (!playing) return@LaunchedEffect
        while (isActive) {
            withFrameNanos {
                audibleFrameState.longValue = ctrl.audibleFrame(songId)
            }
        }
    }

    // 60fps에서는 힙 할당 없는 슬롯 인덱스만 추적하고, 다음 코드 예고(lookahead)는 박이 바뀔 때만 계산한다.
    val activeSlotPacked by remember(measures) {
        derivedStateOf {
            ChordAlignment.locateSlotPacked(measures, audibleFrameState.longValue)
        }
    }
    val liveBeatState = remember(measures, activeSlotPacked) {
        if (activeSlotPacked < 0L) {
            null
        } else {
            ChordAlignment.snapshotForSlot(
                measures = measures,
                measureIndex = (activeSlotPacked ushr 32).toInt(),
                slotIndex = activeSlotPacked.toInt(),
            )
        }
    }
    val readSlotProgress: () -> Float = remember(measures, activeSlotPacked) {
        val slot = if (activeSlotPacked < 0L) {
            null
        } else {
            measures.getOrNull((activeSlotPacked ushr 32).toInt())
                ?.slots
                ?.getOrNull(activeSlotPacked.toInt())
        }
        if (slot == null) {
            { 0f }
        } else {
            val start = slot.startFrame
            val span = (slot.endFrame - start).coerceAtLeast(1L).toDouble()
            val reader: () -> Float = {
                ((audibleFrameState.longValue - start) / span).toFloat().coerceIn(0f, 1f)
            }
            reader
        }
    }

    // 코드별 선택 보이싱 인덱스 기억 (탭하여 대체 보이싱 전환)
    val voicingSelections = remember(songId) { mutableStateMapOf<Int, Int>() }
    // 세로↔가로 회전 및 설정 왕복·복원 시에도 마디 그리드 스크롤 위치를 유지한다.
    val gridState = rememberLazyGridState()
    var lastAlignedMeasure by rememberSaveable(songId) { mutableIntStateOf(-1) }
    var wasPlayingForScroll by remember(songId) { mutableStateOf(playing) }
    val activeMeasureIndex = liveBeatState?.measureIndex ?: -1
    val density = LocalDensity.current
    val bottomMarginPx = with(density) { 16.dp.roundToPx() }

    val showBpmNotice = (rhythmLoaded && !hasBpmAnalysis) || measuringBpmThisSong
    val preparingAudio = preparingSongId == songId
    val prepareAudioFailed = prepareFailedSongId == songId
    val chordActionAvailable = !analyzingThisSong &&
        !measuringBpmThisSong &&
        !otherTaskRunning &&
        modelState != ModelState.Checking &&
        modelState !is ModelState.Downloading

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compactHeight = maxHeight < 600.dp
        val gridWidthDp = if (landscapeSplit && hasChords) {
            ((maxWidth.value - 36f) * 0.52f).coerceAtLeast(0f)
        } else {
            (maxWidth.value - 32f).coerceAtLeast(0f)
        }
        val gridColumns = chordGridColumns(gridWidthDp, density.fontScale)
        // 글꼴 배율·열 수·높이가 바뀌면(회전·설정 왕복·Activity 재생성 포함) 저장된 스크롤을 다시 검증한다.
        val layoutKey = "${landscapeSplit}|$gridColumns|${maxHeight.value}|${density.fontScale}"
        var lastLayoutKey by rememberSaveable(songId) { mutableStateOf("") }

        LaunchedEffect(hasChords, activeMeasureIndex, playing, layoutKey, bottomMarginPx) {
            if (!hasChords || activeMeasureIndex < 0) {
                wasPlayingForScroll = playing
                return@LaunchedEffect
            }
            val layoutChanged = lastLayoutKey.isNotEmpty() && lastLayoutKey != layoutKey
            lastLayoutKey = layoutKey

            fun resolveTarget(): Int {
                val info = gridState.layoutInfo
                val sampleHeight = info.visibleItemsInfo.firstOrNull()?.size?.height ?: 0
                return chordAutoScrollTarget(
                    activeMeasureIndex = activeMeasureIndex,
                    columns = gridColumns,
                    viewportEndPx = info.viewportEndOffset,
                    rowHeightPx = sampleHeight,
                    rowSpacingPx = info.mainAxisItemSpacing,
                    bottomMarginPx = bottomMarginPx,
                )
            }

            fun isActiveVisible(): Boolean {
                val info = gridState.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.index == activeMeasureIndex } ?: return false
                return isMeasureComfortablyVisible(
                    itemTopPx = item.offset.y,
                    itemHeightPx = item.size.height,
                    viewportEndPx = info.viewportEndOffset,
                    bottomMarginPx = bottomMarginPx,
                )
            }

            // 최초 진입(일시정지 포함) 또는 회전·창 크기·열 수 변경 시 새 레이아웃에 맞춰 즉시 정렬한다.
            if (lastAlignedMeasure < 0 || layoutChanged) {
                lastAlignedMeasure = activeMeasureIndex
                wasPlayingForScroll = playing
                if (!layoutChanged && !isActiveVisible()) {
                    gridState.scrollToItem(resolveTarget())
                }
                withFrameNanos { }
                if (!isActiveVisible()) {
                    gridState.scrollToItem(resolveTarget())
                }
                return@LaunchedEffect
            }
            val measureChanged = activeMeasureIndex != lastAlignedMeasure
            val resumedPlayback = playing && !wasPlayingForScroll
            lastAlignedMeasure = activeMeasureIndex
            wasPlayingForScroll = playing
            if (!measureChanged && !resumedPlayback) return@LaunchedEffect
            if (gridState.isScrollInProgress) return@LaunchedEffect
            if (!isActiveVisible()) {
                gridState.animateScrollToItem(resolveTarget())
            }
        }
        val fretboardHeight = when {
            landscapeSplit -> 152.dp
            maxHeight < 520.dp -> 112.dp
            compactHeight -> 128.dp
            else -> 160.dp
        }
        val seekToMeasure: (ChordMeasure) -> Unit = { measure ->
            if (ctrl.currentSongId() == songId) {
                ctrl.seekToFrame(measure.startFrame)
                audibleFrameState.longValue = ctrl.audibleFrame(songId)
            }
        }
        val statusBanners: @Composable () -> Unit = {
            ChordStatusBanners(
                preparingAudio = preparingAudio,
                prepareAudioFailed = prepareAudioFailed,
                showBpmNotice = showBpmNotice,
                measuringBpm = measuringBpmThisSong,
                bpmBusy = analyzingThisSong || otherTaskRunning,
                beatModelState = beatModelState,
                rhythmStatus = rhythmStatus,
                selectedBeatModel = selectedBeatModel,
                analyzingChords = analyzingThisSong,
                analyzeProgress = analyzeProgress,
                visibleChordMissing = visibleChordMissing,
                chordStatus = chordStatus,
                retryEnabled = chordActionAvailable,
                onMeasureBpm = ::startBpmMeasure,
                onCancelTask = { SeparationService.cancel(Locator.context) },
                onRetryChords = ::startAnalysis,
                onOpenSettings = onOpenSettings,
            )
        }
        val keyLabel = originalKey?.displayWithTranspose(activeSemitones)
        val heroSection: @Composable (Boolean) -> Unit = { compact ->
            LiveChordHeroSection(
                measures = measures,
                beatState = liveBeatState,
                slotProgress = readSlotProgress,
                keyLabel = keyLabel,
                semitones = activeSemitones,
                capo = localCapo,
                preferFlatsShape = preferFlatsShape,
                preferFlatsSounding = preferFlatsSounding,
                capoRecommendation = capoRecommendation,
                voicingSelections = voicingSelections,
                onCapoChange = ::updateCapo,
                fretboardHeight = fretboardHeight,
                compact = compact,
            )
        }
        val measureGrid: @Composable (PaddingValues, Modifier) -> Unit = { contentPadding, gridModifier ->
            MeasureGridSection(
                measures = measures,
                gridState = gridState,
                columns = gridColumns,
                activeMeasureIndex = activeMeasureIndex,
                activeSlotIndex = liveBeatState?.slotIndex ?: -1,
                semitones = activeSemitones,
                capo = localCapo,
                preferFlats = preferFlatsShape,
                onSeekToMeasure = seekToMeasure,
                contentPadding = contentPadding,
                modifier = gridModifier,
            )
        }

        DesignBackdrop(seed = s.id)
        Column(Modifier.fillMaxSize()) {
            if (landscapeSplit && hasChords) {
                // 가로 회전(와이드) 연주 레이아웃: 좌(가로 6현 지판)·우(마디 그리드) 2단 분할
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
                        statusBanners()
                        heroSection(true)
                    }

                    measureGrid(
                        PaddingValues(vertical = 2.dp),
                        Modifier
                            .weight(0.52f)
                            .fillMaxHeight(),
                    )
                }
            } else {
                // 세로 또는 미분석 레이아웃: 배너가 열려도 하단 마디 그리드 최소 높이를 확보한다.
                val portraitTopMaxHeight = (this@BoxWithConstraints.maxHeight - 200.dp)
                    .coerceAtLeast(this@BoxWithConstraints.maxHeight * 0.52f)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { mod ->
                            if (!hasChords) {
                                mod.weight(1f).verticalScroll(rememberScrollState())
                            } else {
                                mod.heightIn(max = portraitTopMaxHeight)
                                    .verticalScroll(rememberScrollState())
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = if (compactHeight) 6.dp else 10.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compactHeight) 6.dp else 10.dp),
                ) {
                    statusBanners()

                    if (!hasChords) {
                        Spacer(Modifier.height(8.dp))
                        EmptyChordsPanel(
                            modelState = modelState,
                            analyzing = analyzingThisSong,
                            otherBusy = measuringBpmThisSong || otherTaskRunning,
                            busyLabel = when (runningSep?.task) {
                                SepTask.SEPARATION -> "스템 분리 중…"
                                SepTask.TEMPO -> "BPM 측정 중…"
                                SepTask.CHORDS -> "다른 곡 코드 분석 중…"
                                else -> if (measuringBpmThisSong) "BPM 측정 중…" else null
                            },
                            onStartAnalysis = ::startAnalysis,
                            onOpenSettings = onOpenSettings,
                        )
                    } else {
                        heroSection(compactHeight)
                    }
                }

                if (hasChords) {
                    // 중앙: 마디별 코드 악보 그리드 (현재 마디 하이라이트 + 자동 스크롤 + 탭 시크)
                    measureGrid(
                        PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }

            // 하단: 연주용 미니 컨트롤 (재생/일시정지, 배속, 카포, 다시 분석)
            ChordMiniControlBar(
                speed = localSpeed,
                playing = playing,
                capo = localCapo,
                hasChords = hasChords,
                analyzing = analyzingThisSong,
                reanalyzeEnabled = hasChords && chordActionAvailable,
                onBack = if (landscapeSplit) onBack else null,
                onPlayPause = {
                    if (ctrl.currentSongId() == songId) ctrl.playPause()
                },
                onStepSpeed = { deltaSteps -> stepSpeed(deltaSteps) },
                onResetSpeed = { resetSpeed() },
                onStepCapo = { delta -> updateCapo(currentCapo() + delta) },
                onResetCapo = { updateCapo(0) },
                onReanalyze = ::startAnalysis,
                onCancelAnalyze = { SeparationService.cancel(Locator.context) },
            )
        }
    }
}

@Composable
private fun ChordStatusBanners(
    preparingAudio: Boolean,
    prepareAudioFailed: Boolean,
    showBpmNotice: Boolean,
    measuringBpm: Boolean,
    bpmBusy: Boolean,
    beatModelState: ModelState?,
    rhythmStatus: RhythmStatus?,
    selectedBeatModel: BeatModel,
    analyzingChords: Boolean,
    analyzeProgress: Float,
    visibleChordMissing: ChordStatus.ModelUnavailable?,
    chordStatus: ChordStatus?,
    retryEnabled: Boolean,
    onMeasureBpm: () -> Unit,
    onCancelTask: () -> Unit,
    onRetryChords: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (preparingAudio || prepareAudioFailed) {
        AudioPrepareBanner(failed = prepareAudioFailed && !preparingAudio)
    }
    // BPM 미분석 곡: 자동 실행하지 않고 사용자가 눌렀을 때 이 화면에서 바로 BPM을 측정한다.
    if (showBpmNotice) {
        BpmRequiredNotice(
            measuring = measuringBpm,
            busy = bpmBusy,
            beatModelState = beatModelState,
            rhythmStatus = rhythmStatus,
            selectedBeatModel = selectedBeatModel,
            onMeasureBpm = onMeasureBpm,
            onCancelMeasure = onCancelTask,
            onOpenSettings = onOpenSettings,
        )
    }
    if (analyzingChords) {
        AnalyzeProgressCard(
            progress = analyzeProgress,
            onCancel = onCancelTask,
        )
    } else if (visibleChordMissing != null) {
        ModelMissingCard(
            model = visibleChordMissing.model,
            onOpenSettings = onOpenSettings,
        )
    } else if (chordStatus is ChordStatus.Failed) {
        ErrorNoticeCard(
            message = chordStatus.message,
            onRetry = onRetryChords,
            enabled = retryEnabled,
        )
    }
}

@Composable
private fun AudioPrepareBanner(failed: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (failed) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer
        else MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (failed) {
                    "오디오 캐시 준비에 실패했어요. 재생 버튼을 눌러 다시 시도해 주세요."
                } else {
                    "재생할 오디오 캐시를 준비하고 있어요…"
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (!failed) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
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
    val downloadingModel = beatModelState is ModelState.Downloading
    val checkingModel = beatModelState == ModelState.Checking
    val missingModel = beatModelState != ModelState.Ready &&
        !checkingModel &&
        !downloadingModel && (
            rhythmStatus is RhythmStatus.ModelUnavailable ||
                beatModelState == ModelState.NotDownloaded ||
                beatModelState is ModelState.Failed
            )
    val failedMessage = (rhythmStatus as? RhythmStatus.Failed)?.message
    val showFailure = !measuring && !missingModel && !downloadingModel && !checkingModel && failedMessage != null

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (showFailure) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (showFailure) MaterialTheme.colorScheme.onErrorContainer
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
                        missingModel -> "BPM 모델(${selectedBeatModel.label})을 다운로드하면 여기서 바로 BPM을 측정해 마디에 맞출 수 있어요."
                        beatModelState is ModelState.Downloading ->
                            "BPM 모델 다운로드 중… ${(beatModelState.progress * 100).roundToInt()}%"
                        checkingModel -> "BPM 모델을 확인하고 있어요…"
                        showFailure -> failedMessage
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
                        enabled = !busy && !checkingModel && !downloadingModel,
                    ) { Text("BPM 측정") }
                }
            }
            if (measuring) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (beatModelState is ModelState.Downloading) {
                LinearProgressIndicator(
                    progress = { beatModelState.progress },
                    modifier = Modifier.fillMaxWidth(),
                )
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
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "코드와 원곡 키를 분석하고 있어요… ${(progress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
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
private fun ErrorNoticeCard(message: String, onRetry: () -> Unit, enabled: Boolean = true) {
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
            TextButton(onClick = onRetry, enabled = enabled) { Text("재시도") }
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
    beatState: LiveChordSnapshot?,
    slotProgress: () -> Float,
    keyLabel: String?,
    semitones: Int,
    capo: Int,
    preferFlatsShape: Boolean,
    preferFlatsSounding: Boolean,
    capoRecommendation: CapoRecommendation,
    voicingSelections: MutableMap<Int, Int>,
    onCapoChange: (Int) -> Unit,
    fretboardHeight: Dp = 160.dp,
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
        keyLabel = keyLabel,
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
                Surface(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(role = Role.Button) { onCapoChange(capoRecommendation.capo) },
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = "추천 카포 ${capoRecommendation.capo}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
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
    gridState: LazyGridState,
    columns: Int,
    activeMeasureIndex: Int,
    activeSlotIndex: Int,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
    onSeekToMeasure: (ChordMeasure) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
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

    val runs = remember(measure, semitones, capo, preferFlats) {
        buildList {
            var idx = 0
            while (idx < measure.slots.size) {
                val startIdx = idx
                val slot = measure.slots[startIdx]
                idx++
                while (idx < measure.slots.size && measure.slots[idx].continuation) {
                    idx++
                }
                val symbol = ChordSymbol.fromBtcId(slot.chordId)
                    ?.transpose(semitones)
                    ?.capoShape(capo)
                add(MeasureChordRun(startIdx, idx - startIdx, symbol?.format(preferFlats)))
            }
        }
    }
    val measureSummary = remember(runs) {
        runs.joinToString(", ") { it.label ?: "코드 없음" }
    }

    val denseMeasure = runs.size >= 3
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "${measure.index + 1}마디, $measureSummary, 탭하여 이동"
                if (active) stateDescription = "현재 마디"
            }
            .clickable(role = Role.Button, onClick = onClick),
        shape = MaterialTheme.shapes.small,
        color = bg,
        border = border,
    ) {
        Column(
            modifier = Modifier
                .clearAndSetSemantics {}
                .padding(horizontal = if (denseMeasure) 6.dp else 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${measure.index + 1}",
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (denseMeasure) 2.dp else 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (run in runs) {
                    val startIdx = run.startIdx
                    val span = run.span
                    val label = run.label ?: "—"

                    if (span == 1) {
                        val isActiveBeat = startIdx == activeSlotIndex
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 30.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(
                                    if (isActiveBeat) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.45f)
                                    },
                                )
                                .padding(horizontal = if (denseMeasure) 1.dp else 2.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                autoSize = TextAutoSize.StepBased(
                                    minFontSize = if (runs.size >= 4) 7.sp else 8.sp,
                                    maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    stepSize = 0.5.sp,
                                ),
                                color = if (isActiveBeat) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        val isRunActive = activeSlotIndex in startIdx until (startIdx + span)
                        Column(
                            modifier = Modifier
                                .weight(span.toFloat())
                                .heightIn(min = 30.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(
                                    if (isRunActive) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                    } else {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.45f)
                                    },
                                )
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                autoSize = TextAutoSize.StepBased(
                                    minFontSize = 8.sp,
                                    maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    stepSize = 0.5.sp,
                                ),
                                color = if (isRunActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                for (offset in 0 until span) {
                                    val isBeatActive = startIdx + offset == activeSlotIndex
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(3.dp)
                                            .clip(MaterialTheme.shapes.extraSmall)
                                            .background(
                                                if (isBeatActive) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                                },
                                            ),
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

@Composable
private fun ChordMiniControlBar(
    speed: Float,
    playing: Boolean,
    capo: Int,
    hasChords: Boolean,
    analyzing: Boolean,
    reanalyzeEnabled: Boolean,
    onBack: (() -> Unit)? = null,
    onPlayPause: () -> Unit,
    onStepSpeed: (Int) -> Unit,
    onResetSpeed: () -> Unit,
    onStepCapo: (Int) -> Unit,
    onResetCapo: () -> Unit,
    onReanalyze: () -> Unit,
    onCancelAnalyze: () -> Unit,
) {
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
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(44.dp),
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
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                        ),
                        contentDescription = if (playing) "일시정지" else "재생",
                    )
                }

                // 배속 조절
                val speedLabel = PlaybackSpeed.formatMultiplier(speed)
                MiniStepperPill(
                    label = speedLabel,
                    enabled = true,
                    minusEnabled = PlaybackSpeed.step(speed, -1) != speed,
                    plusEnabled = PlaybackSpeed.step(speed, 1) != speed,
                    centerEnabled = !PlaybackSpeed.isDefault(speed),
                    minusDescription = "배속 느리게",
                    centerDescription = if (PlaybackSpeed.isDefault(speed)) {
                        "배속 $speedLabel"
                    } else {
                        "배속 $speedLabel, 원곡 속도로 초기화"
                    },
                    plusDescription = "배속 빠르게",
                    onMinus = { onStepSpeed(-1) },
                    onCenterClick = onResetSpeed,
                    onPlus = { onStepSpeed(1) },
                    modifier = Modifier.weight(1f),
                )

                // 카포 조절
                MiniStepperPill(
                    label = "카포 $capo",
                    enabled = hasChords,
                    minusEnabled = hasChords && capo > 0,
                    plusEnabled = hasChords && capo < 11,
                    centerEnabled = hasChords && capo > 0,
                    minusDescription = "카포 한 프렛 내리기",
                    centerDescription = if (capo > 0) "카포 $capo, 0으로 초기화" else "카포 $capo",
                    plusDescription = "카포 한 프렛 올리기",
                    onMinus = { onStepCapo(-1) },
                    onCenterClick = onResetCapo,
                    onPlus = { onStepCapo(1) },
                    modifier = Modifier.weight(1f),
                )

                // 다시 분석 / 취소 버튼
                val actionEnabled = analyzing || reanalyzeEnabled
                Surface(
                    onClick = if (analyzing) onCancelAnalyze else onReanalyze,
                    enabled = actionEnabled,
                    modifier = Modifier.height(44.dp),
                    shape = MaterialTheme.shapes.small,
                    color = if (analyzing) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (analyzing) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = if (actionEnabled) 1f else 0.38f)
                    },
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (analyzing) "취소" else "다시 분석",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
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
    minusEnabled: Boolean = enabled,
    plusEnabled: Boolean = enabled,
    centerEnabled: Boolean = enabled,
    minusDescription: String,
    centerDescription: String,
    plusDescription: String,
    onMinus: () -> Unit,
    onCenterClick: () -> Unit,
    onPlus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeColor = MaterialTheme.colorScheme.onSurface
    val disabledColor = activeColor.copy(alpha = 0.38f)
    Surface(
        modifier = modifier.height(48.dp),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) activeColor else disabledColor,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val stepWidth = (maxWidth * 0.30f).coerceIn(28.dp, 44.dp)
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(stepWidth)
                        .fillMaxHeight()
                        .semantics { contentDescription = minusDescription }
                        .clickable(enabled = minusEnabled, role = Role.Button, onClick = onMinus),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "−",
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.titleMedium,
                        color = if (minusEnabled) activeColor else disabledColor,
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .semantics { contentDescription = centerDescription }
                        .clickable(enabled = centerEnabled, role = Role.Button, onClick = onCenterClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.labelMedium,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 9.sp,
                            maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                            stepSize = 0.5.sp,
                        ),
                        color = if (enabled) activeColor else disabledColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(stepWidth)
                        .fillMaxHeight()
                        .semantics { contentDescription = plusDescription }
                        .clickable(enabled = plusEnabled, role = Role.Button, onClick = onPlus),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "+",
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.titleMedium,
                        color = if (plusEnabled) activeColor else disabledColor,
                    )
                }
            }
        }
    }
}

private data class MeasureChordRun(val startIdx: Int, val span: Int, val label: String?)

private sealed interface OptionalLoadState<out T> {
    data object Loading : OptionalLoadState<Nothing>
    data class Loaded<T>(val value: T?) : OptionalLoadState<T>
}

private class ChordBytesKey(val first: ByteArray?, val second: ByteArray?) {
    override fun equals(other: Any?): Boolean = other is ChordBytesKey &&
        first.contentEquals(other.first) && second.contentEquals(other.second)

    override fun hashCode(): Int =
        31 * (first?.contentHashCode() ?: 0) + (second?.contentHashCode() ?: 0)
}
