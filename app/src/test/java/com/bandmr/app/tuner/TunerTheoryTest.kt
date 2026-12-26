package com.bandmr.app.tuner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TunerTheoryTest {

    @Test
    fun midiAndFrequencyConversionsRespectA4Calibration() {
        assertEquals(440.0, TunerTheory.midiToHz(69, 440.0), 1e-6)
        assertEquals(442.0, TunerTheory.midiToHz(69, 442.0), 1e-6)
        assertEquals(82.4069, TunerTheory.midiToHz(40, 440.0), 1e-3) // E2
        assertEquals(41.2034, TunerTheory.midiToHz(28, 440.0), 1e-3) // E1
        assertEquals(30.8677, TunerTheory.midiToHz(23, 440.0), 1e-3) // B0
        assertEquals(69.0, TunerTheory.hzToMidiFloat(440.0, 440.0), 1e-6)
    }

    @Test
    fun chromaticNoteNamingRespectsSharpAndFlatPreference() {
        val sharpNote = TunerTheory.toChromaticPitch(311.127, preferFlats = false) // D#4 / Eb4
        assertEquals("D♯", sharpNote.noteName)
        assertEquals(4, sharpNote.octave)
        assertTrue(abs(sharpNote.cents) < 0.2f)

        val flatNote = TunerTheory.toChromaticPitch(311.127, preferFlats = true)
        assertEquals("E♭", flatNote.noteName)
        assertEquals(4, flatNote.octave)
    }

    @Test
    fun presetNearestStringMatchesExpectedGuitarAndBassStrings() {
        val guitar = TuningPresets.byId("guitar6_standard")
        assertEquals(6, TunerTheory.nearestString(80.0, guitar)?.stringNumber) // slightly flat E2
        assertEquals(1, TunerTheory.nearestString(335.0, guitar)?.stringNumber) // slightly sharp E4

        val bass5 = TuningPresets.byId("bass5_standard")
        assertEquals(5, TunerTheory.nearestString(31.2, bass5)?.stringNumber) // B0
        assertEquals(4, TunerTheory.nearestString(41.0, bass5)?.stringNumber) // E1
    }

    @Test
    fun allPresetsHaveUniqueIdsAndValidStrings() {
        val ids = TuningPresets.ALL.map { it.id }
        assertEquals("Duplicate preset IDs found", ids.size, ids.toSet().size)

        for (preset in TuningPresets.ALL) {
            if (preset.isChromatic) {
                assertTrue(preset.strings.isEmpty())
            } else {
                assertTrue("Preset ${preset.id} must have strings", preset.strings.isNotEmpty())
                for (s in preset.strings) {
                    val hz = s.frequencyHz()
                    assertNotNull(s.label(false))
                    assertTrue("String freq out of detector range: $hz in ${preset.id}", hz in 26.0..2000.0)
                }
            }
        }
    }
}
