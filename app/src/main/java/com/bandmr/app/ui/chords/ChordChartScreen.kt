package com.bandmr.app.ui.chords

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.MetronomeSettings
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.chords.ChordAlignment
import com.bandmr.app.chords.ChordMeasure
import com.bandmr.app.chords.KeyEstimator
import com.bandmr.app.chords.MusicalKey
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import com.bandmr.app.playback.PlaybackService
import com.bandmr.app.rhythm.RhythmStatus
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.Tier
import com.bandmr.app.ui.components.DesignBackdrop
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

/**
 * 전용 실시간 코드 악보·기타 운지표 화면 (`chords/{songId}`).
 *
 * - 진입 시 노래 재생을 유지하고 화면 켜짐(`keepScreenOn`)을 유지한다.
 * - 사전 분석해 DB(`song_chords`)에 저장된 코드 진행을 `QueuedBeatClock` 기반
 *   [com.bandmr.app.audio.PlayerController.audibleFrame]으로 60fps 동기화한다.
 * - 코드 분석·BPM 측정은 플레이어 화면에서 시작하고, 이 화면에서는 다시 분석/측정을 시작하지 않는다.
 */
@Composable
fun ChordChartScreen(
    songId: Long,
    onBack: () -> Unit,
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
    val rhythmStatus by remember(songId) {
        Locator.rhythmAnalysis.status.map { it[songId] }.distinctUntilChanged()
    }.collectAsState(initial = Locator.rhythmAnalysis.status.value[songId])
    val tempoRunning by remember(songId) {
        SepBus.state.map { state ->
            (state as? SepState.Running)?.let { it.task == SepTask.TEMPO && it.songId == songId } == true
        }.distinctUntilChanged()
    }.collectAsState(
        initial = (SepBus.state.value as? SepState.Running)?.let {
            it.task == SepTask.TEMPO && it.songId == songId
        } == true,
    )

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

    // BPM 분석 여부 (자동 분석 또는 수동 BPM 설정).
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

    // 측정 성공 시 Analyzing/SepBus가 먼저 끝나고 Room Flow 방출이 늦게 도착할 수 있으므로,
    // 완료 에포크가 증가했는데 아직 BPM 결과가 관찰되지 않으면 측정 중으로 유지해 미분석 배너 깜빡임을 막는다.
    val bpmCommitPending = rhythmCompletedEpoch > 0L && !hasBpmAnalysis
    val measuringBpmThisSong = tempoRunning ||
        rhythmStatus is RhythmStatus.Analyzing ||
        bpmCommitPending
    val bpmNotice = chordBpmNotice(hasBpmAnalysis, rhythmLoaded, measuringBpmThisSong)
    val preparingAudio = preparingSongId == songId
    val prepareAudioFailed = prepareFailedSongId == songId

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
                bpmNotice = bpmNotice,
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
                        EmptyChordsPanel(onBack = onBack)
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

            // 하단: 연주용 미니 컨트롤 (재생/일시정지, 배속, 카포)
            ChordMiniControlBar(
                speed = localSpeed,
                playing = playing,
                capo = localCapo,
                hasChords = hasChords,
                onBack = if (landscapeSplit) onBack else null,
                onPlayPause = {
                    if (ctrl.currentSongId() == songId) ctrl.playPause()
                },
                onStepSpeed = { deltaSteps -> stepSpeed(deltaSteps) },
                onResetSpeed = { resetSpeed() },
                onStepCapo = { delta -> updateCapo(currentCapo() + delta) },
                onResetCapo = { updateCapo(0) },
            )
        }
    }
}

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
