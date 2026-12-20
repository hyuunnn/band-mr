package com.bandmr.app.ui.player

import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.MetronomeSettings
import com.bandmr.app.data.SongRhythm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportToolDeckTest {
    @Test
    fun `유효하지 않거나 곡 길이를 넘은 구간은 활성 반복으로 보지 않는다`() {
        assertFalse(isLoopArmedInTrack(10_000L, null, 60_000L))
        assertFalse(isLoopArmedInTrack(10_000L, 10_100L, 60_000L))
        assertFalse(isLoopArmedInTrack(70_000L, 80_000L, 60_000L))
        assertTrue(isLoopArmedInTrack(10_000L, 20_000L, 60_000L))
        assertTrue(isLoopArmedInTrack(10_000L, 20_000L, 0L))
    }

    @Test
    fun `카운트인 박 수는 허용 범위로 고정하고 0 이하는 끄기로 표시한다`() {
        assertEquals(0, clampCountInBeats(-3))
        assertEquals(4, clampCountInBeats(4))
        assertEquals(MetronomeSettings.MAX_COUNT_IN_BEATS, clampCountInBeats(99))
        assertEquals("끄기", countInLabel(0))
        assertEquals("끄기", countInLabel(-1))
        assertEquals("4박", countInLabel(4))
    }

    @Test
    fun `BPM 증감은 반올림 기준 1단위로 움직이고 허용 범위를 넘지 않는다`() {
        assertEquals(94.0, stepBpm(93.4, +1), 0.0)
        assertEquals(92.0, stepBpm(93.4, -1), 0.0)
        assertEquals(30.0, stepBpm(30.0, -1), 0.0)
        assertEquals(300.0, stepBpm(300.0, +1), 0.0)
    }

    @Test
    fun `서브비트 분할은 허용 범위 밖 값을 정박으로 정규화하고 라벨을 반환한다`() {
        assertEquals(1, BeatGrid.normalizeSubdivision(-1))
        assertEquals(1, BeatGrid.normalizeSubdivision(0))
        assertEquals(1, BeatGrid.normalizeSubdivision(1))
        assertEquals(2, BeatGrid.normalizeSubdivision(2))
        assertEquals(3, BeatGrid.normalizeSubdivision(3))
        assertEquals(4, BeatGrid.normalizeSubdivision(4))
        assertEquals(1, BeatGrid.normalizeSubdivision(5))

        assertEquals("정박", subdivisionLabel(1))
        assertEquals("8분", subdivisionLabel(2))
        assertEquals("셋잇단", subdivisionLabel(3))
        assertEquals("16분", subdivisionLabel(4))
        assertEquals("정박", subdivisionLabel(99))

        assertEquals("4분음표", subdivisionDescription(1))
        assertEquals("8분음표", subdivisionDescription(2))
        assertEquals("셋잇단음표", subdivisionDescription(3))
        assertEquals("16분음표", subdivisionDescription(4))

        val a = SongRhythm(1L, null, null, null, true, 0, 60, subdivision = 1)
        val b = SongRhythm(1L, null, null, null, true, 0, 60, subdivision = 2)
        assertFalse(a == b)
    }

    @Test
    fun `수동 BPM 편집은 저장 완료 후 새 자동 측정이 반영될 때만 해제된다`() {
        assertEquals(118.0, resolveManualBpm(null, completedEpoch = 0L, savedManualBpm = 118.0))
        assertNull(resolveManualBpm(null, completedEpoch = 0L, savedManualBpm = null))

        // 저장 진행 중에는 이전 Room 값이나 자동 측정의 null 방출에 덮이지 않는다.
        val inFlight = ManualTempoEdit(bpm = 125.0, committedEpoch = null)
        assertEquals(125.0, resolveManualBpm(inFlight, completedEpoch = 0L, savedManualBpm = 120.0))
        assertEquals(125.0, resolveManualBpm(inFlight, completedEpoch = 1L, savedManualBpm = null))

        // 같은 에포크나 더 앞선 에포크에 커밋된 수동 편집은 늦게 도착한 이전 null 방출을 이긴다.
        val committedAt1 = ManualTempoEdit(bpm = 125.0, committedEpoch = 1L)
        assertEquals(125.0, resolveManualBpm(committedAt1, completedEpoch = 0L, savedManualBpm = null))
        assertEquals(125.0, resolveManualBpm(committedAt1, completedEpoch = 1L, savedManualBpm = null))
        assertEquals(125.0, resolveManualBpm(committedAt1, completedEpoch = 1L, savedManualBpm = 125.0))

        // 이후 자동 측정이 완료됐더라도 Room이 이전 수동값을 들고 있는 찰나에는 되돌아가지 않고,
        // Room이 null을 방출하면 자동 측정값으로 전환한다.
        val committedAt0 = ManualTempoEdit(bpm = 125.0, committedEpoch = 0L)
        assertEquals(125.0, resolveManualBpm(committedAt0, completedEpoch = 1L, savedManualBpm = 120.0))
        assertNull(resolveManualBpm(committedAt0, completedEpoch = 1L, savedManualBpm = null))

        // 자동 측정값 복원(bpm = null)은 Room 반영 전에도 이전 수동값을 되살리지 않으며 이후 측정 완료 뒤에도 null을 유지한다.
        val restore = ManualTempoEdit(bpm = null, committedEpoch = null)
        assertNull(resolveManualBpm(restore, completedEpoch = 0L, savedManualBpm = 125.0))
        assertNull(resolveManualBpm(ManualTempoEdit(bpm = null, committedEpoch = 0L), completedEpoch = 1L, savedManualBpm = null))
    }
}
