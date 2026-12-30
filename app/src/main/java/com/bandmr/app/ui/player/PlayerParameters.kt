package com.bandmr.app.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.data.StemMixState
import kotlinx.coroutines.delay

/** 화면에서 편집하는 값. 저장 중이거나 볼륨 드래그 중이면 Room 행보다 앞서 있을 수 있다. */
internal class PlayerParameters(
    song: Song?,
    initialSoloMask: Int = 0,
    initialRememberedLevelsPacked: Long = StemMixState.initialRemembered(song?.stemGainsPacked ?: Stem.DEFAULT_PACKED),
    initialSemitones: Int = song?.semitones ?: 0,
    initialSpeed: Float = PlaybackSpeed.snap(song?.speed ?: PlaybackSpeed.DEFAULT),
    initialLoopStartMs: Long? = song?.loopStartMs,
    initialLoopEndMs: Long? = song?.loopEndMs,
) {
    var stemMix by mutableStateOf(
        StemMixState.restore(
            levelsPacked = song?.stemGainsPacked ?: Stem.DEFAULT_PACKED,
            rememberedLevelsPacked = initialRememberedLevelsPacked,
            soloMask = initialSoloMask,
        ),
    )
    var semitones by mutableIntStateOf(initialSemitones)
    var speed by mutableFloatStateOf(PlaybackSpeed.snap(initialSpeed))
    var loopStartMs by mutableStateOf(initialLoopStartMs)
    var loopEndMs by mutableStateOf(initialLoopEndMs)
}

/**
 * 곡을 처음 열 때만 저장값으로 초기화한다. 같은 곡의 분리 완료·AI 전환·해제 후 재준비는
 * 현재 편집값으로 엔진을 열어, 아직 저장하지 않은 드래그를 이전 Room 값으로 되돌리지 않는다.
 */
@Composable
internal fun rememberPlayerParameters(
    song: Song?,
    aiOn: Boolean,
    releaseEpoch: Int,
    initialSoloMask: Int = 0,
    initialRememberedLevelsPacked: Long = StemMixState.initialRemembered(song?.stemGainsPacked ?: Stem.DEFAULT_PACKED),
    initialSemitones: Int = song?.semitones ?: 0,
    initialSpeed: Float = PlaybackSpeed.snap(song?.speed ?: PlaybackSpeed.DEFAULT),
    initialLoopStartMs: Long? = song?.loopStartMs,
    initialLoopEndMs: Long? = song?.loopEndMs,
    load: (Song, PlayerParameters) -> Unit,
): PlayerParameters {
    val parameters = remember(song?.id) {
        PlayerParameters(
            song = song,
            initialSoloMask = initialSoloMask,
            initialRememberedLevelsPacked = initialRememberedLevelsPacked,
            initialSemitones = initialSemitones,
            initialSpeed = initialSpeed,
            initialLoopStartMs = initialLoopStartMs,
            initialLoopEndMs = initialLoopEndMs,
        )
    }
    LaunchedEffect(song?.id, song?.separatedTier, song?.stemsDir, aiOn, releaseEpoch) {
        song?.let { load(it, parameters) }
    }
    return parameters
}

/**
 * 현재 곡의 표시 위치(ms). 컨트롤러가 아직 이전 곡을 들고 있으면 읽지 않고 0으로 두며,
 * 새 곡 로드·시크·해제·준비 상태 변경 시 한 번, 재생 중에만 200ms 주기로 갱신한다.
 */
@Composable
internal fun rememberPlayerPositionMs(
    songId: Long,
    loadedSongId: Long?,
    loadEpoch: Int,
    playing: Boolean,
    seekEpoch: Int,
    releaseEpoch: Int,
    preparingSongId: Long?,
    readPositionMs: () -> Long,
): MutableLongState {
    val posMs = remember(songId) { mutableLongStateOf(0L) }
    LaunchedEffect(songId, loadedSongId, loadEpoch, playing, seekEpoch, releaseEpoch, preparingSongId) {
        if (loadedSongId != songId) {
            posMs.longValue = 0L
            return@LaunchedEffect
        }
        posMs.longValue = readPositionMs()
        while (playing) {
            delay(200)
            posMs.longValue = readPositionMs()
        }
    }
    return posMs
}

/** 컨트롤러가 이 곡을 로드한 뒤에만 엔진 길이를 쓰고, 그 전에는 DB 메타데이터 길이를 쓴다. */
internal fun displayDurationMs(
    songId: Long,
    loadedSongId: Long?,
    loadedDurationMs: Long,
    fallbackDurationMs: Long,
): Long = if (loadedSongId == songId && loadedDurationMs > 0) loadedDurationMs else fallbackDurationMs
