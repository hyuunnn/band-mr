package com.bandmr.app.tuner

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class PitchDetectorTest {

    private fun synthTone(
        freqHz: Double,
        sampleRate: Int,
        length: Int,
        harmonics: DoubleArray = doubleArrayOf(1.0),
        amplitude: Double = 0.4,
        dcOffset: Double = 0.0,
    ): FloatArray {
        val out = FloatArray(length)
        val norm = harmonics.sum().coerceAtLeast(1e-9)
        val twoPi = 2.0 * PI
        for (i in 0 until length) {
            val t = i.toDouble() / sampleRate
            var v = 0.0
            for (h in harmonics.indices) {
                v += harmonics[h] * sin(twoPi * freqHz * (h + 1) * t)
            }
            out[i] = (dcOffset + amplitude * (v / norm)).toFloat()
        }
        return out
    }

    @Test
    fun detectsGuitarSixStringsWithRichHarmonicsWithinOneAndHalfCents() {
        val sampleRates = intArrayOf(48_000, 44_100)
        val guitarFreqs = doubleArrayOf(82.4069, 110.0, 146.8324, 195.9977, 246.9417, 329.6276)
        val harmonics = doubleArrayOf(1.0, 0.72, 0.45, 0.25, 0.12)

        for (sr in sampleRates) {
            val detector = PitchDetector(sampleRate = sr)
            for (expected in guitarFreqs) {
                val pcm = synthTone(expected, sr, detector.windowSize, harmonics = harmonics)
                val result = detector.detect(pcm)
                assertNotNull("Expected pitch for $expected Hz @ $sr", result.frequencyHz)
                val centsErr = abs(TunerTheory.centsBetween(result.frequencyHz!!, expected))
                assertTrue(
                    "Error too large for $expected Hz @ $sr: detected=${result.frequencyHz}, err=$centsErr cents",
                    centsErr < 1.5f,
                )
            }
        }
    }

    @Test
    fun detectsBassLowStringsEvenWhenFundamentalIsWeakerThanOvertones() {
        val detector = PitchDetector(sampleRate = 48_000)
        // 스마트폰 마이크는 30~50Hz 기음이 감쇠되어 2·3배음이 더 크게 들어오는 경우가 흔하다.
        val phoneMicBassHarmonics = doubleArrayOf(0.25, 1.0, 0.85, 0.50, 0.25)
        val bassFreqs = doubleArrayOf(
            30.8677, // 5현 베이스 B0
            41.2034, // 4현 베이스 E1
            55.0000, // A1
            73.4162, // D2
            97.9989, // G2
        )

        for (expected in bassFreqs) {
            val pcm = synthTone(expected, 48_000, detector.windowSize, harmonics = phoneMicBassHarmonics)
            val result = detector.detect(pcm)
            assertNotNull("Expected bass pitch for $expected Hz", result.frequencyHz)
            val centsErr = abs(TunerTheory.centsBetween(result.frequencyHz!!, expected))
            assertTrue(
                "Bass pitch error for $expected Hz: detected=${result.frequencyHz}, err=$centsErr cents",
                centsErr < 2.0f,
            )
        }
    }

    @Test
    fun detectsHighNotesAndDetunedOffsetsAccurately() {
        val detector = PitchDetector(sampleRate = 48_000)
        val cases = doubleArrayOf(
            440.0,
            442.0,
            440.0 * Math.pow(2.0, -17.0 / 1200.0), // -17 cents from A4
            440.0 * Math.pow(2.0, 23.0 / 1200.0),  // +23 cents from A4
            1318.5102, // E6 (기타 24프렛 1번줄)
        )
        for (expected in cases) {
            val pcm = synthTone(expected, 48_000, detector.windowSize, harmonics = doubleArrayOf(1.0, 0.4, 0.15), dcOffset = 0.08)
            val result = detector.detect(pcm)
            assertNotNull("Expected pitch for $expected Hz", result.frequencyHz)
            val centsErr = abs(TunerTheory.centsBetween(result.frequencyHz!!, expected))
            assertTrue("Error for $expected Hz: detected=${result.frequencyHz}, err=$centsErr cents", centsErr < 1.5f)
        }
    }

    @Test
    fun rejectsSilenceDcOnlyAndWhiteNoise() {
        val detector = PitchDetector(sampleRate = 48_000)

        val silence = FloatArray(detector.windowSize)
        assertNull(detector.detect(silence).frequencyHz)

        val dcOnly = FloatArray(detector.windowSize) { 0.35f }
        assertNull(detector.detect(dcOnly).frequencyHz)

        val rng = Random(42)
        val noise = FloatArray(detector.windowSize) { (rng.nextFloat() * 2f - 1f) * 0.25f }
        assertNull("White noise should not produce a pitch", detector.detect(noise).frequencyHz)
    }
}
