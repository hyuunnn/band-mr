package com.bandmr.app.audio

import com.bandmr.app.data.Song
import com.bandmr.app.separation.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 엔진을 새로 만들 때 넘기는 시작 위치 규약.
 *
 * [PlayerController.ensureLoaded]는 AI ON↔OFF 전환에서 재생 위치를 유지하는데, 같은 코드가
 * **곡 전환**에도 타면서 이전 곡의 위치를 새 곡에 적용했다(실기기 재현: 3분35초 곡 0:59에서
 * 12초 곡을 열면 "0:12 / 0:12"로 열림). 이 테스트가 두 경로의 차이를 고정한다.
 */
class PlayerLoadPositionTest {

    @Test
    fun `곡이 바뀌면 이전 위치를 물려받지 않는다`() {
        assertEquals(0L, PlayerController.startPositionMs(songChanged = true, currentPosMs = 59_000))
        assertEquals(0L, PlayerController.startPositionMs(songChanged = true, currentPosMs = 0))
    }

    @Test
    fun `같은 곡의 모드 전환은 위치를 유지한다`() {
        assertEquals(
            59_000L,
            PlayerController.startPositionMs(songChanged = false, currentPosMs = 59_000),
        )
    }

    /**
     * 물려받으면 왜 나쁜지: 새 곡이 더 짧으면 시크 클램프가 위치를 끝으로 접는다.
     * 곡 끝에서 열리면 진행바가 "끝/끝"으로 보이고, 재생은 곡 끝 판정으로 빠진다
     * ([PlaybackLoop.isAtLimit]가 없으면 재생 버튼이 죽은 것처럼 보였다).
     */
    @Test
    fun `짧은 곡에 이전 위치를 넘기면 곡 끝으로 접힌다`() {
        val prevPosMs = 59_000L // 3분35초 곡에서 재생 중이던 위치
        val newDurationMs = 12_000L // 새로 여는 12초 곡

        val carried = PlaybackSkip.clamp(prevPosMs, newDurationMs)
        assertEquals("물려주면 끝으로 접힌다", newDurationMs, carried)

        val fixed = PlayerController.startPositionMs(songChanged = true, currentPosMs = prevPosMs)
        assertEquals(0L, PlaybackSkip.clamp(fixed, newDurationMs))
        assertNotEquals("수정 전과 결과가 같으면 검증이 무의미", carried, fixed)
    }

    @Test
    fun `같은 곡의 분리 티어가 바뀌면 엔진을 다시 연다`() {
        val before = song(tier = Tier.DEMUCS_6.id)
        val after = song(tier = Tier.DEMUCS_4.id)
        assertTrue(
            PlayerController.shouldReloadEngine(
                currentSongId = before.id,
                currentAiMode = true,
                currentSeparatedTier = before.separatedTier,
                currentStemsDir = before.stemsDir,
                incoming = after,
                newAiMode = true,
            ),
        )
        assertEquals(
            12_000L,
            PlayerController.startPositionMs(songChanged = false, currentPosMs = 12_000),
        )
    }

    @Test
    fun `스템 경로만 바뀌어도 엔진을 다시 연다`() {
        val before = song(stemsDir = "/stems/1")
        val after = song(stemsDir = "/stems/1-new")
        assertTrue(
            PlayerController.shouldReloadEngine(
                currentSongId = before.id,
                currentAiMode = true,
                currentSeparatedTier = before.separatedTier,
                currentStemsDir = before.stemsDir,
                incoming = after,
                newAiMode = true,
            ),
        )
    }

    @Test
    fun `게인만 바뀌면 엔진을 다시 열지 않는다`() {
        val s = song()
        assertFalse(
            PlayerController.shouldReloadEngine(
                currentSongId = s.id,
                currentAiMode = true,
                currentSeparatedTier = s.separatedTier,
                currentStemsDir = s.stemsDir,
                incoming = s.copy(stemGainsPacked = 0L),
                newAiMode = true,
            ),
        )
    }

    @Test
    fun `캐시 준비 중 같은 곡을 시크해도 카운트인 생략 의도를 유지한다`() {
        assertFalse(
            PlayerController.pendingCountInAfterSeek(
                pendingSongId = 7L,
                targetSongId = 7L,
                currentCountIn = false,
            ),
        )
        assertTrue(
            PlayerController.pendingCountInAfterSeek(
                pendingSongId = 7L,
                targetSongId = 7L,
                currentCountIn = true,
            ),
        )
        assertTrue(
            PlayerController.pendingCountInAfterSeek(
                pendingSongId = null,
                targetSongId = 7L,
                currentCountIn = false,
            ),
        )
    }

    @Test
    fun `캐시 준비 중 재생 대기 중인 곡에 재생을 다시 눌러도 카운트인 생략 의도를 유지한다`() {
        assertFalse(
            PlayerController.pendingCountInOnPlay(
                pendingSongId = 7L,
                targetSongId = 7L,
                pendingPlayback = true,
                currentCountIn = false,
            ),
        )
        assertTrue(
            PlayerController.pendingCountInOnPlay(
                pendingSongId = 7L,
                targetSongId = 7L,
                pendingPlayback = true,
                currentCountIn = true,
            ),
        )
        // 정지·일시정지 상태에서 준비 중 재생을 누르면 카운트인을 켠다.
        assertTrue(
            PlayerController.pendingCountInOnPlay(
                pendingSongId = 7L,
                targetSongId = 7L,
                pendingPlayback = false,
                currentCountIn = false,
            ),
        )
        assertTrue(
            PlayerController.pendingCountInOnPlay(
                pendingSongId = 5L,
                targetSongId = 7L,
                pendingPlayback = true,
                currentCountIn = false,
            ),
        )
    }

    @Test
    fun `캐시 준비 중 정지 상태에서 재생을 기다리다 엔진을 바꾸면 카운트인 의도를 유지한다`() {
        assertTrue(
            PlayerController.resumeWithCountIn(
                wasActivePlaying = false,
                waitingToPlay = true,
                songChanged = false,
                pendingCountIn = true,
            ),
        )
        // 이미 재생 중이던 엔진 교체는 카운트인을 생략한다.
        assertFalse(
            PlayerController.resumeWithCountIn(
                wasActivePlaying = true,
                waitingToPlay = true,
                songChanged = false,
                pendingCountIn = true,
            ),
        )
        // 재생 중 AI OFF 전환으로 준비 대기하던 경우에는 카운트인을 생략한다.
        assertFalse(
            PlayerController.resumeWithCountIn(
                wasActivePlaying = false,
                waitingToPlay = true,
                songChanged = false,
                pendingCountIn = false,
            ),
        )
        // 다른 곡으로 바뀐 경우에는 이전 곡의 대기를 이어받지 않는다.
        assertFalse(
            PlayerController.resumeWithCountIn(
                wasActivePlaying = false,
                waitingToPlay = true,
                songChanged = true,
                pendingCountIn = true,
            ),
        )
    }

    private fun song(
        id: Long = 1,
        tier: String? = Tier.DEMUCS_6.id,
        stemsDir: String? = "/stems/1",
    ) = Song(
        id = id,
        title = "t",
        uri = "file://x",
        durationMs = 60_000,
        separatedTier = tier,
        stemsDir = stemsDir,
    )
}
