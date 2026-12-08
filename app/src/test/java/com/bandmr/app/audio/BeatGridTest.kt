package com.bandmr.app.audio

import com.bandmr.app.rhythm.findBeats
import org.junit.Assert.*
import org.junit.Test

class BeatGridTest {
    @Test
    fun `16박 카운트인은 여덟 초 동안 클릭한 뒤 기준 박으로 이어진다`() {
        val target = 44_100L
        val period = 22_050L
        val beats = MetronomeSettings.MAX_COUNT_IN_BEATS
        val plan = BeatGrid.manual(120.0, target).countIn(target, beats)
        assertEquals(16, beats)
        assertEquals(target - 8 * 44_100, plan.firstFrame)
        assertEquals(target, plan.endFrame)
        for (i in 0 until beats) {
            val tick = plan.firstFrame + i * period
            val output = ShortArray(400 * 2)
            assertEquals(i + 1, plan.beatNumber(tick))
            plan.render(output, tick, 400, 60)
            assertTrue(output.any { it != 0.toShort() })
        }
    }

    @Test
    fun `클릭 믹스는 청크 경계와 무관하고 꺼지면 원본 PCM과 같다`() {
        val grid = BeatGrid.manual(120.0, 740)
        val frames = 45000
        val input = ShortArray(frames * 2) { (it % 800 - 400).toShort() }
        val unsegmented = input.copyOf()
        grid.mixClicks(unsegmented, 0, frames, 60)
        val segmented = input.copyOf()
        for (start in 0 until frames step 1024) {
            val end = minOf(start + 1024, frames)
            val chunk = input.copyOfRange(start * 2, end * 2)
            grid.mixClicks(chunk, start.toLong(), end - start, 60)
            chunk.copyInto(segmented, start * 2)
        }
        assertArrayEquals(unsegmented, segmented)
        assertFalse(input.contentEquals(segmented))
        grid.mixClicks(input, 0, frames, 0)
        assertArrayEquals(ShortArray(frames * 2) { (it % 800 - 400).toShort() }, input)
    }

    @Test
    fun `카운트인 표시가 큐의 재생 헤드에 맞고 A B 랩 뒤에는 위치를 다시 매핑한다`() {
        val grid = BeatGrid.manual(120.0, 100)
        val plan = grid.countIn(100, 4)
        val clock = QueuedBeatClock()
        val leadFrames = (plan.endFrame - plan.firstFrame).toInt()
        clock.record(0u, 0, plan.firstFrame, leadFrames, plan)
        clock.record(0u, leadFrames.toLong(), 100, 300, null)
        clock.record(0u, leadFrames + 300L, 100, 300, null)
        val lead = clock.at((leadFrames - 1).toUInt())!!
        assertEquals(4, lead.countIn!!.beatNumber(lead.frame))
        assertEquals(399L, clock.at((leadFrames + 299).toUInt())!!.frame)
        assertEquals(100L, clock.at((leadFrames + 300).toUInt())!!.frame)
        assertNull(clock.at((leadFrames + 300).toUInt())!!.countIn)
        clock.clear()
        assertNull(clock.at(0u))
    }

    @Test
    fun `50 fps 분석 결과를 원곡의 박과 BPM으로 저장한다`() {
        val logits = FloatArray(85) { -1f }
        listOf(6, 31, 56, 81).forEach { logits[it] = 3f }
        logits[32] = 2f
        val beats = findBeats(logits, 100000L)
        assertArrayEquals(longArrayOf(5292L, 27342L, 49392L, 71442L), beats)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        assertEquals(120.0, grid.bpm, 0.0001)
        assertEquals(5292L, grid.anchorFrame)
    }
}
