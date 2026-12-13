package com.bandmr.app.ui.player

import com.bandmr.app.audio.MetronomeSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
