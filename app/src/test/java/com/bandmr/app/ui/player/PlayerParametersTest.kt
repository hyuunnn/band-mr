package com.bandmr.app.ui.player

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.Tier
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerParametersTest {
    @Test
    fun `첫 Room 응답 전에는 로딩이고 보이던 곡이 사라지면 곡 부재다`() = runTest {
        withPlayer { player ->
            assertEquals(PlayerSongState.Loading, player.songState)
            val current = song().copy(semitones = 5, speed = 0.75f)
            player.incoming(1).emit(current)
            player.recompose()
            assertEquals(PlayerSongState.Ready(current), player.songState)

            player.incoming(1).emit(null)
            player.recompose()
            assertEquals(PlayerSongState.Missing, player.songState)
        }
    }

    @Test
    fun `첫 Room 응답이 null이면 로딩으로 남지 않고 곡 부재가 된다`() = runTest {
        withPlayer { player ->
            player.incoming(1).emit(null)
            player.recompose()
            assertEquals(PlayerSongState.Missing, player.songState)
        }
    }

    @Test
    fun `다른 곡으로 바뀌면 이전 곡 대신 새 Room 응답을 기다린다`() = runTest {
        withPlayer { player ->
            player.incoming(1).emit(song())
            player.recompose()
            assertTrue(player.songState is PlayerSongState.Ready)

            player.observedSongId.longValue = 2L
            player.recompose()
            assertEquals(PlayerSongState.Loading, player.songState)

            val next = song(2)
            player.incoming(2).emit(next)
            player.recompose()
            assertEquals(PlayerSongState.Ready(next), player.songState)
        }
    }

    @Test
    fun `선택 모델의 확인·다운로드 상태 변화를 반영하고 다른 모델 진행률에는 재구성하지 않는다`() = runTest {
        withPlayer { player ->
            val first = Tier.DEMUCS_6
            val second = Tier.DEMUCS_4
            player.modelStates.value = mapOf(first to ModelState.Checking, second to ModelState.Checking)
            player.selectedTier.value = first
            player.recompose()
            assertEquals(ModelState.Checking, player.selectedModelState)

            player.modelStates.value = mapOf(first to ModelState.Downloading(0.25f), second to ModelState.Checking)
            player.recompose()
            assertEquals(ModelState.Downloading(0.25f), player.selectedModelState)

            player.modelStates.value = mapOf(first to ModelState.Ready, second to ModelState.Checking)
            player.recompose()
            assertEquals(ModelState.Ready, player.selectedModelState)

            // 다른 모델 다운로드 진행률 변경은 선택 모델 관찰자를 다시 구성하지 않는다.
            val recompositionsBefore = player.modelStateRecompositions
            player.modelStates.value = mapOf(first to ModelState.Ready, second to ModelState.Downloading(0.5f))
            player.recompose()
            assertEquals(ModelState.Ready, player.selectedModelState)
            assertEquals(recompositionsBefore, player.modelStateRecompositions)

            player.selectedTier.value = second
            player.recompose()
            assertEquals(ModelState.Downloading(0.5f), player.selectedModelState)

            player.modelStates.value = mapOf(first to ModelState.Ready, second to ModelState.NotDownloaded)
            player.recompose()
            assertEquals(ModelState.NotDownloaded, player.selectedModelState)
        }
    }

    @Test
    fun `재분리 완료 시 아직 저장하지 않은 드래그 볼륨으로 엔진을 다시 연다`() = runTest {
        withPlayer { player ->
            val edited = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.VOCAL, 37)
            player.parameters.stemMix = StemMixState(levelsPacked = edited)
            player.song.value = player.song.value!!.copy(separatedTier = Tier.DEMUCS_4.id)
            player.recompose()

            assertEquals(edited, player.parameters.stemMix.levelsPacked)
            assertEquals(edited, player.loads.last().packed)
            assertEquals(Stem.DEFAULT_PACKED, player.song.value!!.stemGainsPacked)
        }
    }

    @Test
    fun `같은 곡의 AI 전환과 해제 후 재준비는 현재 편집값을 유지한다`() = runTest {
        withPlayer { player ->
            val edited = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.DRUMS, 22)
            player.parameters.stemMix = StemMixState(levelsPacked = edited)
            player.parameters.semitones = 5
            player.parameters.speed = 0.75f
            player.parameters.loopStartMs = 1000L
            player.parameters.loopEndMs = 5000L
            player.aiOn.value = false
            player.recompose()
            player.releaseEpoch.intValue++
            player.recompose()

            assertEquals(3, player.loads.size)
            for (load in player.loads.drop(1)) {
                assertEquals(edited, load.packed)
                assertEquals(5, load.semitones)
                assertEquals(0.75f, load.speed)
                assertEquals(1000L, load.loopStartMs)
                assertEquals(5000L, load.loopEndMs)
            }
        }
    }

    @Test
    fun `새 곡은 이전 편집값을 물려받지 않고 자기 저장값으로 연다`() = runTest {
        withPlayer { player ->
            player.parameters.stemMix = StemMixState(levelsPacked = 0L)
            player.parameters.semitones = 7
            player.parameters.speed = 1.5f
            player.parameters.loopStartMs = 2000L
            player.parameters.loopEndMs = 9000L
            val packed = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.BASS, 63)
            player.song.value = song(id = 2).copy(stemGainsPacked = packed, semitones = -3, speed = 0.8f)
            player.recompose()

            assertEquals(2, player.loads.size)
            val load = player.loads.last()
            assertEquals(2L, load.songId)
            assertEquals(packed, load.packed)
            assertEquals(-3, load.semitones)
            assertEquals(0.8f, load.speed)
            assertNull(load.loopStartMs)
            assertNull(load.loopEndMs)
        }
    }

    @Test
    fun `첫 Room 행이 도착하면 저장값으로 초기화하고 경로만 바뀌어도 현재값으로 다시 연다`() = runTest {
        withPlayer(initial = null) { player ->
            assertTrue(player.loads.isEmpty())
            val packed = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.GUITAR, 45)
            player.song.value = song().copy(stemGainsPacked = packed)
            player.recompose()
            assertEquals(packed, player.loads.single().packed)

            player.parameters.stemMix = StemMixState(levelsPacked = 0L)
            player.song.value = player.song.value!!.copy(stemsDir = "/stems/replaced")
            player.recompose()
            assertEquals(2, player.loads.size)
            assertEquals(0L, player.loads.last().packed)
        }
    }

    @Test
    fun `일시정지된 다른 곡에서 새 곡으로 진입하면 이전 곡 위치를 읽지 않고 로드 뒤 새 위치를 반영한다`() = runTest {
        withPlayer(initial = null) { player ->
            player.observedSongId.longValue = 3L
            player.loadedSongId.value = 5L
            player.enginePositionMs = 232_000L // 곡 #5의 3:52
            player.recompose()
            assertEquals(0L, player.posMs)

            // 곡 #3이 Room에서 도착해 ensureLoaded가 0:00으로 전환한다.
            player.enginePositionMs = 0L
            player.loadedSongId.value = 3L
            player.loadEpoch.intValue++
            player.recompose()
            assertEquals(0L, player.posMs)

            // A-B 구간이 걸린 곡 로드처럼 엔진이 시작 위치를 이동시킨 경우도 반영한다.
            player.enginePositionMs = 30_000L
            player.loadEpoch.intValue++
            player.recompose()
            assertEquals(30_000L, player.posMs)
        }
    }

    @Test
    fun `같은 곡에 다시 진입하면 일시정지된 현재 위치를 유지한다`() = runTest {
        withPlayer(initial = null) { player ->
            player.observedSongId.longValue = 5L
            player.loadedSongId.value = 5L
            player.enginePositionMs = 232_000L
            player.recompose()
            assertEquals(232_000L, player.posMs)
        }
    }

    @Test
    fun `해제 후에는 위치를 비우고 재로드되면 새 위치를 반영한다`() = runTest {
        withPlayer(initial = null) { player ->
            player.observedSongId.longValue = 5L
            player.loadedSongId.value = 5L
            player.enginePositionMs = 45_000L
            player.recompose()
            assertEquals(45_000L, player.posMs)

            player.loadedSongId.value = null
            player.releaseEpoch.intValue++
            player.recompose()
            assertEquals(0L, player.posMs)

            player.enginePositionMs = 12_000L
            player.loadedSongId.value = 5L
            player.loadEpoch.intValue++
            player.recompose()
            assertEquals(12_000L, player.posMs)
        }
    }

    @Test
    fun `다른 곡이 로드된 상태에서는 엔진 길이 대신 현재 곡 길이를 표시한다`() {
        assertEquals(195_000L, displayDurationMs(songId = 3L, loadedSongId = 5L, loadedDurationMs = 251_000L, fallbackDurationMs = 195_000L))
        assertEquals(194_800L, displayDurationMs(songId = 3L, loadedSongId = 3L, loadedDurationMs = 194_800L, fallbackDurationMs = 195_000L))
        assertEquals(195_000L, displayDurationMs(songId = 3L, loadedSongId = 3L, loadedDurationMs = 0L, fallbackDurationMs = 195_000L))
    }

    @Test
    fun `미다운로드 오류는 모델 다운로드 시작·완료·변경 시 숨기고 실행 오류는 유지한다`() {
        val missingErr = SepState.Error(
            songId = 3L,
            message = "먼저 설정에서 모델을 다운로드하세요",
            missingModelTier = Tier.DEMUCS_6,
        )
        assertEquals(
            missingErr.message,
            visibleSeparationError(missingErr, songId = 3L, selectedTier = Tier.DEMUCS_6, modelState = ModelState.NotDownloaded),
        )
        assertNull(
            visibleSeparationError(missingErr, songId = 3L, selectedTier = Tier.DEMUCS_6, modelState = ModelState.Downloading(0.4f)),
        )
        assertNull(
            visibleSeparationError(missingErr, songId = 3L, selectedTier = Tier.DEMUCS_6, modelState = ModelState.Ready),
        )
        assertNull(
            visibleSeparationError(missingErr, songId = 3L, selectedTier = Tier.DEMUCS_4, modelState = ModelState.NotDownloaded),
        )

        val runtimeErr = SepState.Error(songId = 3L, message = "GPU로 분리하지 못했습니다")
        assertEquals(
            runtimeErr.message,
            visibleSeparationError(runtimeErr, songId = 3L, selectedTier = Tier.DEMUCS_6, modelState = ModelState.Ready),
        )
        assertNull(
            visibleSeparationError(runtimeErr, songId = 4L, selectedTier = Tier.DEMUCS_6, modelState = ModelState.Ready),
        )
    }

    @Test
    fun `막대바 드래그 중 도착한 파형은 드래그가 끝난 뒤 전환하고 이미 뜬 파형은 드래그 중에도 유지한다`() = runTest {
        withPlayer { player ->
            assertFalse(player.showWaveform)

            // Slider를 드래그하는 도중 파형이 도착해도 드래그가 끝날 때까지 막대바를 유지한다.
            player.dragging.value = true
            player.recompose()
            player.hasPeaks.value = true
            player.recompose()
            assertFalse(player.showWaveform)

            // 드래그가 끝나면 즉시 파형으로 전환한다.
            player.dragging.value = false
            player.recompose()
            assertTrue(player.showWaveform)

            // 이미 파형이 표시된 뒤에는 파형을 드래그해도 막대바로 돌아가지 않는다.
            player.dragging.value = true
            player.recompose()
            assertTrue(player.showWaveform)

            // 다른 곡으로 바뀌면 파형 표시 이력을 초기화한다.
            player.observedSongId.longValue = 2L
            player.recompose()
            assertFalse(player.showWaveform)

            player.dragging.value = false
            player.recompose()
            assertTrue(player.showWaveform)
        }
    }

    @Test
    fun `세션 솔로와 기억 볼륨은 로딩에서 곡 준비 전환 시 복원되고 해제·AI 전환에도 유지된다`() = runTest {
        withPlayer(initial = null) { player ->
            val saved = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.GUITAR, 0)
            player.initialSoloMask.intValue = Stem.DRUMS.bit
            player.initialRemembered.longValue = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.GUITAR, 73)
            player.song.value = song().copy(stemGainsPacked = saved)
            player.recompose()

            assertEquals(Stem.DRUMS.bit, player.parameters.stemMix.soloMask)
            assertEquals(73, Stem.percentOf(player.parameters.stemMix.rememberedLevelsPacked, Stem.GUITAR))

            // 같은 곡의 AI 전환과 알림 해제 후 재준비에서도 현재 솔로·기억 볼륨이 유지된다.
            player.aiOn.value = false
            player.recompose()
            player.releaseEpoch.intValue += 1
            player.recompose()
            assertEquals(Stem.DRUMS.bit, player.parameters.stemMix.soloMask)
            assertEquals(73, Stem.percentOf(player.parameters.stemMix.rememberedLevelsPacked, Stem.GUITAR))
        }
    }

    private suspend fun TestScope.withPlayer(initial: Song? = song(), test: suspend (Player) -> Unit) {
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(System.nanoTime())
        }
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) = Unit
            override fun insertBottomUp(index: Int, instance: Unit) = Unit
            override fun remove(index: Int, count: Int) = Unit
            override fun move(from: Int, to: Int, count: Int) = Unit
            override fun onClear() = Unit
        }, recomposer)
        val player = Player(this, initial)
        try {
            composition.setContent {
                player.songState = rememberPlayerSongState(player.observedSongId.longValue, player.incoming(player.observedSongId.longValue))
                player.modelStateRecompositions++
                player.selectedModelState = observeSelectedModelState(player.modelStates, player.selectedTier.value)
                player.parameters = rememberPlayerParameters(
                    song = player.song.value,
                    aiOn = player.aiOn.value,
                    releaseEpoch = player.releaseEpoch.intValue,
                    initialSoloMask = player.initialSoloMask.intValue,
                    initialRememberedLevelsPacked = player.initialRemembered.longValue,
                ) { song, current ->
                    player.loads += Load(
                        song.id, current.stemMix.levelsPacked, current.semitones,
                        current.speed, current.loopStartMs, current.loopEndMs,
                    )
                }
                player.posMsState = rememberPlayerPositionMs(
                    songId = player.observedSongId.longValue,
                    loadedSongId = player.loadedSongId.value,
                    loadEpoch = player.loadEpoch.intValue,
                    playing = player.playing.value,
                    seekEpoch = player.seekEpoch.intValue,
                    releaseEpoch = player.releaseEpoch.intValue,
                    preparingSongId = player.preparingSongId.value,
                    readPositionMs = { player.enginePositionMs },
                )
                player.showWaveform = rememberShowWaveform(
                    songId = player.observedSongId.longValue,
                    hasPeaks = player.hasPeaks.value,
                    dragging = player.dragging.value,
                )
            }
            player.recompose()
            test(player)
        } finally {
            composition.dispose()
            recomposer.close()
            runner.join()
        }
    }

    private class Player(val scope: TestScope, initial: Song?) {
        val song = mutableStateOf(initial)
        val aiOn = mutableStateOf(true)
        val releaseEpoch = mutableIntStateOf(0)
        val initialSoloMask = mutableIntStateOf(0)
        val initialRemembered = mutableLongStateOf(Stem.DEFAULT_PACKED)
        val observedSongId = mutableLongStateOf(1)
        val loadedSongId = mutableStateOf<Long?>(null)
        val loadEpoch = mutableIntStateOf(0)
        val playing = mutableStateOf(false)
        val seekEpoch = mutableIntStateOf(0)
        val preparingSongId = mutableStateOf<Long?>(null)
        val hasPeaks = mutableStateOf(false)
        val dragging = mutableStateOf(false)
        var showWaveform = false
        var enginePositionMs = 0L
        lateinit var posMsState: androidx.compose.runtime.MutableLongState
        val posMs: Long get() = posMsState.longValue
        private val incomingSongs = mutableMapOf<Long, MutableSharedFlow<Song?>>()
        var songState: PlayerSongState = PlayerSongState.Loading
        fun incoming(id: Long) = incomingSongs.getOrPut(id) { MutableSharedFlow(replay = 1) }
        val modelStates = MutableStateFlow<Map<Tier, ModelState>>(emptyMap())
        val selectedTier = mutableStateOf(Tier.DEMUCS_6)
        var selectedModelState: ModelState? = null
        var modelStateRecompositions = 0
        lateinit var parameters: PlayerParameters
        val loads = mutableListOf<Load>()

        fun recompose() {
            // collectAsState의 코루틴이 쓴 Snapshot도 다음 프레임에 반영한다.
            scope.runCurrent()
            Snapshot.sendApplyNotifications()
            scope.runCurrent()
        }
    }

    private data class Load(
        val songId: Long,
        val packed: Long,
        val semitones: Int,
        val speed: Float,
        val loopStartMs: Long?,
        val loopEndMs: Long?,
    )

    @Test
    fun `라이브 컨트롤러 초기 파라미터가 커밋 전 구 Room 배속·반복값을 우선한다`() = runTest {
        val staleDb = song().copy(semitones = 0, speed = 1.0f, loopStartMs = 1_000L, loopEndMs = 5_000L)
        val params = PlayerParameters(
            song = staleDb,
            initialSemitones = 2,
            initialSpeed = 0.75f,
            initialLoopStartMs = null,
            initialLoopEndMs = null,
        )
        assertEquals(2, params.semitones)
        assertEquals(0.75f, params.speed, 0.0001f)
        assertNull(params.loopStartMs)
        assertNull(params.loopEndMs)
    }

    private fun song(id: Long = 1) = Song(
        id = id, title = "test", uri = "file:///song.wav", durationMs = 60_000,
        separatedTier = Tier.DEMUCS_6.id, stemsDir = "/stems/$id",
    )
}
