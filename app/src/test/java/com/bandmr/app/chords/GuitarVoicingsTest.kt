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
    fun `12키 14종 168개 코드의 모든 보이싱이 유효하고 구성음·운지 불변식을 지킨다`() {
        for (id in 0 until ChordSymbol.VALID_CHORD_COUNT) {
            val chord = ChordSymbol.fromBtcId(id)!!
            val label = chord.format(false)
            val allowedPcs = chord.quality.intervals.mapTo(HashSet()) { PitchNames.normalize(chord.root + it) }
            // 4화음의 완전5도(7)만 선택 생략 허용, 루트·3음/서스·변화5도(6/8)·6/7음은 모두 필수
            val requiredPcs = chord.quality.intervals
                .filterNot { chord.quality.intervals.size >= 4 && it == 7 }
                .mapTo(HashSet()) { PitchNames.normalize(chord.root + it) }
            val voicings = GuitarVoicings.forChord(chord)
            assertTrue("$label 에 최소 2개 이상의 보이싱이 있어야 함 (got ${voicings.size})", voicings.size >= 2)
            for (v in voicings) {
                assertTrue("최소 3현 이상 울려야 함: $label", v.frets.count { it >= 0 } >= 3)
                val bassString = (0 until 6).first { v.frets[it] >= 0 }
                val bassPc = PitchNames.normalize(openStringPitches[bassString] + v.frets[bassString])
                assertEquals(
                    "$label frets=${v.frets.contentToString()} 최저음이 루트여야 함",
                    chord.root,
                    bassPc,
                )
                val soundedPcs = HashSet<Int>()
                val fingerFrets = HashMap<Int, MutableSet<Int>>()
                val fingerStrings = HashMap<Int, MutableList<Int>>()
                val pressedFrets = ArrayList<Int>()
                for (s in 0 until 6) {
                    val f = v.frets[s]
                    val finger = v.fingers[s]
                    assertTrue("fret range", f in -1..15)
                    assertTrue("finger range", finger in 0..4)
                    if (f <= 0) {
                        assertEquals("$label s=$s fret=$f 는 finger=0 이어야 함", 0, finger)
                    } else {
                        assertTrue("$label s=$s fret=$f 는 finger 1..4 여야 함", finger in 1..4)
                        fingerFrets.getOrPut(finger) { HashSet() }.add(f)
                        fingerStrings.getOrPut(finger) { ArrayList() }.add(s)
                        pressedFrets.add(f)
                    }
                    if (f >= 0) {
                        val pc = PitchNames.normalize(openStringPitches[s] + f)
                        assertTrue(
                            "$label frets=${v.frets.contentToString()} string ${6 - s} fret $f -> pc $pc not in $allowedPcs",
                            pc in allowedPcs,
                        )
                        soundedPcs += pc
                    }
                }
                if (pressedFrets.isNotEmpty()) {
                    val span = pressedFrets.max() - pressedFrets.min()
                    assertTrue("$label frets=${v.frets.contentToString()} span=$span > 4", span <= 4)
                }
                for ((finger, fretSet) in fingerFrets) {
                    assertEquals(
                        "$label frets=${v.frets.contentToString()} finger $finger 이 서로 다른 프렛 $fretSet 에 동시 배치됨",
                        1,
                        fretSet.size,
                    )
                    val strings = fingerStrings[finger]!!
                    if (strings.size > 1) {
                        assertEquals(
                            "$label frets=${v.frets.contentToString()} 다현 동시 운지는 검지(1) 바레만 허용",
                            1,
                            finger,
                        )
                        assertEquals(
                            "$label frets=${v.frets.contentToString()} barreFret 누락/불일치",
                            fretSet.single(),
                            v.barreFret,
                        )
                        assertTrue(
                            "$label frets=${v.frets.contentToString()} 바레 범위가 모든 1번 손가락 현($strings)을 포함해야 함",
                            strings.all { it in v.barreFromString..v.barreToString },
                        )
                    }
                }
                v.barreFret?.let { bf ->
                    assertTrue("$label barre range 0..5", v.barreFromString in 0..5 && v.barreToString in 0..5)
                    assertTrue("$label barreFrom < barreTo", v.barreFromString < v.barreToString)
                    assertEquals(
                        "$label 바레 시작 현은 바레 프렛에 닿아야 함",
                        bf,
                        v.frets[v.barreFromString],
                    )
                    var exactCount = 0
                    for (s in v.barreFromString..v.barreToString) {
                        assertTrue(
                            "$label frets=${v.frets.contentToString()} 바레 범위 내 현 s=$s 에 뮤트/개방현 금지 (bf=$bf)",
                            v.frets[s] >= bf,
                        )
                        if (v.frets[s] == bf) {
                            assertEquals("$label 바레 프렛 현은 1번 손가락이어야 함", 1, v.fingers[s])
                            exactCount++
                        }
                    }
                    assertTrue(
                        "$label frets=${v.frets.contentToString()} 바레 프렛($bf)에 실제로 닿는 현이 2개 이상이어야 함",
                        exactCount >= 2,
                    )
                }
                assertTrue(
                    "$label frets=${v.frets.contentToString()} must sound all required pitch classes $requiredPcs (got $soundedPcs)",
                    soundedPcs.containsAll(requiredPcs),
                )
                assertTrue(
                    "$label frets=${v.frets.contentToString()} must sound at least 3 distinct pitch classes (got $soundedPcs)",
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
        val openEm = GuitarVoicings.forChord(ChordSymbol(4, ChordQuality.MIN)).first()
        val barreBm = GuitarVoicings.forChord(ChordSymbol(11, ChordQuality.MIN)).first()
        assertEquals(0, computeStartFret(openC, capo = 0))
        // 카포 1: 너트 직후 1프렛부터(startFret=0) 표시
        assertEquals(0, computeStartFret(openC, capo = 1))
        // 카포 4: 오픈 코드(Em, C)와 로우 바레(Bm) 모두 1~3프렛을 보이지 않고 4프렛(startFret=3)부터 일정하게 고정
        assertEquals(3, computeStartFret(openEm, capo = 4))
        assertEquals(3, computeStartFret(openC, capo = 4))
        assertEquals(3, computeStartFret(barreBm, capo = 4))
        // 카포 4 + 5~7프렛 바레(절대 9~11프렛) -> 4~10프렛 창을 넘으므로 운지가 잘리지 않게 8(표시 9..15프렛) 시작
        val midBarre = GuitarVoicing(
            frets = intArrayOf(5, 7, 7, 6, 5, 5),
            fingers = intArrayOf(1, 3, 4, 2, 1, 1),
            barreFret = 5,
        )
        assertEquals(8, computeStartFret(midBarre, capo = 4))
        // 카포 6 + 오픈 C(프렛 7,8,9) -> 시작 프렛 5(표시 6..12프렛, 카포 6과 운지 모두 포함)
        assertEquals(5, computeStartFret(openC, capo = 6))

        // dim7 이동식 운지(Cdim7)는 중간 줄 뮤트 없이 4현 연속이어야 하고, Fm7b5·Fm6·Baug·Bbdim7은 로우 포지션을 우선 제공한다
        val cDim7 = GuitarVoicings.forChord(ChordSymbol(0, ChordQuality.DIM7)).first()
        assertArrayEquals(intArrayOf(-1, 3, 4, 2, 4, -1), cDim7.frets)
        val bbDim7 = GuitarVoicings.forChord(ChordSymbol(10, ChordQuality.DIM7)).first()
        assertArrayEquals(intArrayOf(-1, 1, 2, 0, 2, -1), bbDim7.frets)
        val fHdim7 = GuitarVoicings.forChord(ChordSymbol(5, ChordQuality.HDIM7)).first()
        assertArrayEquals(intArrayOf(1, -1, 1, 1, 0, -1), fHdim7.frets)
        val fMin6 = GuitarVoicings.forChord(ChordSymbol(5, ChordQuality.MIN6)).first()
        assertArrayEquals(intArrayOf(1, -1, 0, 1, 1, -1), fMin6.frets)
        val bAug = GuitarVoicings.forChord(ChordSymbol(11, ChordQuality.AUG)).first()
        assertArrayEquals(intArrayOf(-1, 2, 1, 0, 0, -1), bAug.frets)

        // 카포 6 + 하이 바레(8..10 -> 절대 14..16프렛) -> 카포와 7프렛 이상 떨어져 있으므로 운지(14..16)가 잘리지 않게 13 시작
        val highBarre = GuitarVoicing(
            frets = intArrayOf(8, 10, 10, 9, 8, 8),
            fingers = intArrayOf(1, 3, 4, 2, 1, 1),
            barreFret = 8,
        )
        assertEquals(13, computeStartFret(highBarre, capo = 6))
    }
}
