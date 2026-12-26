package com.bandmr.app.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TunerSmootherTest {

    @Test
    fun suppressesSingleFrameOctaveSpike() {
        val smoother = TunerSmoother(signalHoldMs = 500L, tunedHoldMs = 400L)
        var t = 0L
        repeat(5) {
            smoother.update(110.0, nowMs = t)
            t += 20L
        }
        // 1프레임짜리 옥타브 스파이크 (220Hz)
        val spiked = smoother.update(220.0, nowMs = t)
        assertNotNull(spiked.frequencyHz)
        assertTrue(
            "Single-frame spike should be rejected by median, got=${spiked.frequencyHz}",
            abs(spiked.frequencyHz!! - 110.0) < 2.0,
        )
    }

    @Test
    fun jumpsQuicklyWhenNoteChangesForMultipleFrames() {
        val smoother = TunerSmoother()
        var t = 0L
        repeat(5) {
            smoother.update(82.41, nowMs = t)
            t += 20L
        }
        smoother.update(110.0, nowMs = t); t += 20L
        val afterSecond = smoother.update(110.0, nowMs = t)
        assertNotNull(afterSecond.frequencyHz)
        assertTrue(
            "Should jump promptly to new note 110Hz, got=${afterSecond.frequencyHz}",
            abs(afterSecond.frequencyHz!! - 110.0) < 1.0,
        )
    }

    @Test
    fun holdsLastReadingBrieflyThenClearsOnSilence() {
        val smoother = TunerSmoother(signalHoldMs = 500L)
        smoother.update(440.0, nowMs = 1000L)

        val held = smoother.update(null, nowMs = 1300L)
        assertFalse(held.active)
        assertEquals(440.0, held.frequencyHz!!, 0.1)

        val cleared = smoother.update(null, nowMs = 1600L)
        assertFalse(cleared.active)
        assertNull(cleared.frequencyHz)
    }

    @Test
    fun triggersTunedCompletionOnceAfterHoldDuration() {
        val smoother = TunerSmoother(tunedHoldMs = 400L)
        val targetHz = 82.4069

        var triggered = 0
        for (i in 0..30) {
            val out = smoother.update(
                detectedHz = targetHz * 1.0005, // 약 +0.9센트 (정음 범위 이내)
                nowMs = i * 25L,
                targetStringNumber = 6,
                targetHz = targetHz,
            )
            if (out.newlyTunedStringNumber == 6) triggered++
        }
        assertEquals("Should trigger tuned completion exactly once", 1, triggered)
    }
}
