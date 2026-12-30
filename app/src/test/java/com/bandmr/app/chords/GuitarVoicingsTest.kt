package com.bandmr.app.chords

import com.bandmr.app.ui.chords.computeStartFret
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuitarVoicingsTest {

    // 6현 스탠다드 튜닝 개방현 피치 클래스: E(4), A(9), D(2), G(7), B(11), E(4)
    private val openStringPitches = intArrayOf(4, 9, 2, 7, 11, 4)

    @Test
    fun `12키 14종 168개 코드의 모든 보이싱이 유효하고 구성음만 울린다`() {
        for (id in 0 until ChordSymbol.VALID_CHORD_COUNT) {
            val chord = ChordSymbol.fromBtcId(id)!!
            val allowedPcs = chord.quality.intervals.mapTo(HashSet()) { PitchNames.normalize(chord.root + it) }
            val voicings = GuitarVoicings.forChord(chord)
            assertTrue("${chord.format(false)}에 운지표가 없음", voicings.isNotEmpty())
            for (v in voicings) {
                assertTrue("baseFret >= 1", v.baseFret >= 1)
                assertTrue("최소 3현 이상 울려야 함: ${chord.format(false)}", v.frets.count { it >= 0 } >= 3)
                val soundedPcs = HashSet<Int>()
                for (s in 0 until 6) {
                    val f = v.frets[s]
                    assertTrue("fret range", f in -1..15)
                    assertTrue("finger range", v.fingers[s] in 0..4)
                    if (f >= 0) {
                        val pc = PitchNames.normalize(openStringPitches[s] + f)
                        assertTrue(
                            "${chord.format(false)} frets=${v.frets.contentToString()} string ${6 - s} fret $f -> pc $pc not in $allowedPcs",
                            pc in allowedPcs,
                        )
                        soundedPcs += pc
                    }
                }
                assertTrue(
                    "${chord.format(false)} frets=${v.frets.contentToString()} must sound at least 3 distinct pitch classes (got $soundedPcs)",
                    soundedPcs.size >= 3,
                )
            }
        }
    }

    @Test
    fun `대표 오픈 코드의 첫 보이싱과 구성음이 정확하다`() {
        val cMaj = GuitarVoicings.forChord(ChordSymbol(0, ChordQuality.MAJ))
        assertArrayEquals(intArrayOf(-1, 3, 2, 0, 1, 0), cMaj.first().frets)
        assertTrue("C 코드는 대체 보이싱 포함", cMaj.size >= 2)

        val gMaj = GuitarVoicings.forChord(ChordSymbol(7, ChordQuality.MAJ))
        assertArrayEquals(intArrayOf(3, 2, 0, 0, 0, 3), gMaj.first().frets)

        val aMin = GuitarVoicings.forChord(ChordSymbol(9, ChordQuality.MIN))
        assertArrayEquals(intArrayOf(-1, 0, 2, 2, 1, 0), aMin.first().frets)

        // 대표 코드들의 첫 보이싱 음들이 해당 코드 구성음 안에 속하는지 검증
        val checkChords = listOf(
            ChordSymbol(0, ChordQuality.MAJ),
            ChordSymbol(2, ChordQuality.MAJ),
            ChordSymbol(2, ChordQuality.MIN),
            ChordSymbol(4, ChordQuality.MAJ),
            ChordSymbol(4, ChordQuality.MIN),
            ChordSymbol(5, ChordQuality.MAJ),
            ChordSymbol(7, ChordQuality.MAJ),
            ChordSymbol(9, ChordQuality.MAJ),
            ChordSymbol(9, ChordQuality.MIN),
            ChordSymbol(9, ChordQuality.MIN7),
            ChordSymbol(7, ChordQuality.DOM7),
            ChordSymbol(0, ChordQuality.MAJ7),
        )
        for (chord in checkChords) {
            val allowedPcs = chord.quality.intervals.mapTo(HashSet()) { PitchNames.normalize(chord.root + it) }
            val voicing = GuitarVoicings.forChord(chord).first()
            for (s in 0 until 6) {
                val f = voicing.frets[s]
                if (f >= 0) {
                    val pc = PitchNames.normalize(openStringPitches[s] + f)
                    assertTrue(
                        "${chord.format(false)} string ${6 - s} fret $f -> pc $pc not in $allowedPcs",
                        pc in allowedPcs,
                    )
                }
            }
        }
    }

    @Test
    fun `가로 지판 시작 프렛 계산은 오픈·카포·하이 포지션 모두 7프렛 창 안에 유지한다`() {
        val openC = GuitarVoicings.forChord(ChordSymbol(0, ChordQuality.MAJ)).first()
        assertEquals(0, computeStartFret(openC, capo = 0))
        // 카포 6 + 오픈 C(프렛 7,8,9) -> 시작 프렛 5(표시 6..12프렛, 카포 6과 운지 모두 포함)
        assertEquals(5, computeStartFret(openC, capo = 6))

        // 카포 6 + 하이 바레(8..10 -> 절대 14..16프렛) -> 카포와 7프렛 이상 떨어져 있으므로 운지(14..16)가 잘리지 않게 13 시작
        val highBarre = GuitarVoicing(
            frets = intArrayOf(8, 10, 10, 9, 8, 8),
            fingers = intArrayOf(1, 3, 4, 2, 1, 1),
            barreFret = 8,
            baseFret = 8,
        )
        assertEquals(13, computeStartFret(highBarre, capo = 6))
    }
}
