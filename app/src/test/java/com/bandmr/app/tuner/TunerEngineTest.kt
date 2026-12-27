package com.bandmr.app.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunerEngineTest {

    @Test
    fun inTuneRemainsTrueDuringSignalHoldInChromaticAndPresetModes() {
        val engine = TunerEngine()
        engine.publishDetection(440.0, nowMs = 1000L)
        assertTrue(engine.state.value.active)
        assertTrue(engine.state.value.inTune)

        // 무음 전환 후 700ms 홀드 구간에서도 정음 표시를 유지한다
        engine.publishDetection(null, nowMs = 1200L)
        val heldChromatic = engine.state.value
        assertFalse(heldChromatic.active)
        assertEquals(440.0, heldChromatic.detectedHz!!, 0.1)
        assertTrue("Held 0-cent reading should remain inTune", heldChromatic.inTune)

        // 홀드 중 표기·A4 설정을 바꿔도 정음 판정이 일관되게 갱신된다
        engine.updateConfig(TunerConfig(a4Hz = 440, preferFlats = true))
        assertTrue(engine.state.value.inTune)
        engine.updateConfig(TunerConfig(a4Hz = 442, preferFlats = true))
        assertFalse(engine.state.value.inTune)

        // 프리셋 모드에서도 동일하게 홀드 중 정음 표시를 유지한다
        val guitar = TuningPresets.byId("guitar6_standard")
        engine.updateConfig(TunerConfig(preset = guitar, soundEnabled = false))
        engine.publishDetection(110.0, nowMs = 2000L)
        assertTrue(engine.state.value.inTune)
        engine.publishDetection(null, nowMs = 2200L)
        val heldPreset = engine.state.value
        assertFalse(heldPreset.active)
        assertEquals(5, heldPreset.activeStringNumber)
        assertTrue("Held preset reading should remain inTune", heldPreset.inTune)
    }

    @Test
    fun stopClearsStaleReadingInChromaticAndRestoresManualTargetInPreset() {
        val engine = TunerEngine()
        engine.publishDetection(196.0, nowMs = 1000L)
        assertEquals("G", engine.state.value.noteName)

        engine.stop()
        val afterChromaticStop = engine.state.value
        assertNull(afterChromaticStop.detectedHz)
        assertNull(afterChromaticStop.noteName)
        assertNull(afterChromaticStop.octave)
        assertNull(afterChromaticStop.targetHz)
        assertNull(afterChromaticStop.activeStringNumber)
        assertFalse(afterChromaticStop.inTune)

        val guitar = TuningPresets.byId("guitar6_standard")
        engine.updateConfig(TunerConfig(preset = guitar, manualStringNumber = 6, soundEnabled = false))
        engine.publishDetection(82.4069, nowMs = 2000L)
        assertTrue(engine.state.value.inTune)

        engine.stop()
        val afterManualStop = engine.state.value
        assertNull(afterManualStop.detectedHz)
        assertEquals("E", afterManualStop.noteName)
        assertEquals(2, afterManualStop.octave)
        assertEquals(6, afterManualStop.activeStringNumber)
        assertFalse(afterManualStop.inTune)
    }

    @Test
    fun staleDetectionEpochDoesNotOverwriteConfigUpdate() {
        val engine = TunerEngine()
        val guitar = TuningPresets.byId("guitar6_standard")
        engine.updateConfig(TunerConfig(preset = guitar, soundEnabled = false))
        val staleEpoch = engine.currentEpochForTest()

        // 크로매틱으로 프리셋을 바꾼 뒤, 이전 에포크로 도착한 검출 결과는 무시된다
        engine.updateConfig(TunerConfig(preset = TuningPresets.CHROMATIC, soundEnabled = false))
        engine.publishDetection(110.0, nowMs = 1000L, expectedEpoch = staleEpoch)

        val state = engine.state.value
        assertNull(state.detectedHz)
        assertNull(state.activeStringNumber)
        assertTrue(state.tunedStrings.isEmpty())
    }
}
