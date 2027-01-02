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
                val sortedFingers = fingerFrets.entries.sortedBy { it.key }
                for (i in 1 until sortedFingers.size) {
                    val prev = sortedFingers[i - 1]
                    val cur = sortedFingers[i]
                    assertTrue(
                        "$label frets=${v.frets.contentToString()} fingers=${v.fingers.contentToString()} 프렛 역전 금지 (${prev.key}@f${prev.value.single()} > ${cur.key}@f${cur.value.single()})",
                        prev.value.single() <= cur.value.single(),
                    )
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

    @Test
    fun `대표 슬래시 코드 운지표가 최저음 베이스·구성음·프렛 폭·바레 불변식을 지킨다`() {
        val slashChords = listOf(
            ChordSymbol(0, ChordQuality.MAJ, 7), // C/G
            ChordSymbol(0, ChordQuality.MAJ, 4), // C/E
            ChordSymbol(0, ChordQuality.MAJ, 11), // C/B
            ChordSymbol(0, ChordQuality.MAJ7, 7), // Cmaj7/G
            ChordSymbol(0, ChordQuality.MAJ7, 4), // Cmaj7/E
            ChordSymbol(0, ChordQuality.MAJ7, 11), // Cmaj7/B
            ChordSymbol(0, ChordQuality.DOM7, 4), // C7/E
            ChordSymbol(0, ChordQuality.DOM7, 7), // C7/G
            ChordSymbol(2, ChordQuality.MAJ, 6), // D/F#
            ChordSymbol(2, ChordQuality.MAJ, 9), // D/A
            ChordSymbol(2, ChordQuality.MAJ, 0), // D/C
            ChordSymbol(2, ChordQuality.MIN, 5), // Dm/F
            ChordSymbol(2, ChordQuality.MIN, 9), // Dm/A
            ChordSymbol(2, ChordQuality.MIN, 0), // Dm/C
            ChordSymbol(2, ChordQuality.MIN7, 0), // Dm7/C
            ChordSymbol(2, ChordQuality.DOM7, 6), // D7/F#
            ChordSymbol(4, ChordQuality.MAJ, 8), // E/G#
            ChordSymbol(4, ChordQuality.MAJ, 11), // E/B
            ChordSymbol(4, ChordQuality.DOM7, 8), // E7/G#
            ChordSymbol(4, ChordQuality.MIN, 7), // Em/G
            ChordSymbol(4, ChordQuality.MIN, 11), // Em/B
            ChordSymbol(4, ChordQuality.MIN, 2), // Em/D
            ChordSymbol(4, ChordQuality.MIN, 6), // Em/F#
            ChordSymbol(4, ChordQuality.MIN7, 2), // Em7/D
            ChordSymbol(4, ChordQuality.MIN7, 7), // Em7/G
            ChordSymbol(5, ChordQuality.MAJ, 9), // F/A
            ChordSymbol(5, ChordQuality.MAJ, 0), // F/C
            ChordSymbol(5, ChordQuality.MAJ, 7), // F/G
            ChordSymbol(5, ChordQuality.MAJ, 4), // F/E
            ChordSymbol(5, ChordQuality.MAJ7, 9), // Fmaj7/A
            ChordSymbol(5, ChordQuality.MAJ7, 0), // Fmaj7/C
            ChordSymbol(5, ChordQuality.MAJ7, 7), // Fmaj7/G
            ChordSymbol(7, ChordQuality.MAJ, 11), // G/B
            ChordSymbol(7, ChordQuality.MAJ, 2), // G/D
            ChordSymbol(7, ChordQuality.MAJ, 6), // G/F#
            ChordSymbol(7, ChordQuality.MAJ, 5), // G/F
            ChordSymbol(7, ChordQuality.MAJ, 9), // G/A
            ChordSymbol(7, ChordQuality.DOM7, 11), // G7/B
            ChordSymbol(7, ChordQuality.DOM7, 5), // G7/F
            ChordSymbol(9, ChordQuality.MAJ, 1), // A/C#
            ChordSymbol(9, ChordQuality.MAJ, 4), // A/E
            ChordSymbol(9, ChordQuality.MAJ, 7), // A/G
            ChordSymbol(9, ChordQuality.DOM7, 1), // A7/C#
            ChordSymbol(9, ChordQuality.DOM7, 7), // A7/G
            ChordSymbol(9, ChordQuality.MIN, 4), // Am/E
            ChordSymbol(9, ChordQuality.MIN, 7), // Am/G
            ChordSymbol(9, ChordQuality.MIN, 6), // Am/F#
            ChordSymbol(9, ChordQuality.MIN, 0), // Am/C
            ChordSymbol(9, ChordQuality.MIN7, 7), // Am7/G
            ChordSymbol(11, ChordQuality.MIN, 9), // Bm/A
            ChordSymbol(11, ChordQuality.MIN, 6), // Bm/F#
            ChordSymbol(11, ChordQuality.MIN7, 9), // Bm7/A
        )

        val fullBarreSlashes = setOf(
            ChordSymbol(11, ChordQuality.MIN, 6), // Bm/F# (풀 6현 바레)
        )
        for (chord in slashChords) {
            val label = chord.format(false)
            val bass = chord.bass!!
            if (chord in fullBarreSlashes) {
                assertTrue("$label 풀 바레는 오픈 슬래시 가중치에서 제외되어야 함", !GuitarVoicings.hasOpenSlashVoicing(chord))
            } else {
                assertTrue("$label 오픈 슬래시 사전에 있어야 함", GuitarVoicings.hasOpenSlashVoicing(chord))
            }
            val voicings = GuitarVoicings.forChord(chord)
            assertTrue("$label 보이싱 존재", voicings.isNotEmpty())
            val allowedPcs = chord.quality.intervals.mapTo(HashSet()) { PitchNames.normalize(chord.root + it) } + bass
            // 4화음의 완전5도(7)만 선택 생략 허용, 루트·3음/서스·6/7음·베이스는 모두 필수
            val requiredPcs = (
                chord.quality.intervals
                    .filterNot { chord.quality.intervals.size >= 4 && it == 7 }
                    .map { PitchNames.normalize(chord.root + it) } + bass
                ).toHashSet()
            // 슬래시 사전에 등록된 모든 보이싱(첫 번째 이후 대체 슬래시 포함)을 검증한다.
            val slashOnlyVoicings = voicings.takeWhile { v ->
                val s0 = (0 until 6).first { v.frets[it] >= 0 }
                PitchNames.normalize(openStringPitches[s0] + v.frets[s0]) == bass
            }
            assertTrue("$label 최저음이 베이스인 보이싱이 최소 1개 이상 있어야 함", slashOnlyVoicings.isNotEmpty())
            for (v in slashOnlyVoicings) {
                val soundedPcs = HashSet<Int>()
                val pressedFrets = ArrayList<Int>()
                val fingerFrets = HashMap<Int, MutableSet<Int>>()
                val fingerStrings = HashMap<Int, MutableList<Int>>()
                for (s in 0 until 6) {
                    val f = v.frets[s]
                    val finger = v.fingers[s]
                    assertTrue("$label fret range", f in -1..15)
                    if (f <= 0) {
                        assertEquals("$label s=$s fret=$f finger=0", 0, finger)
                    } else {
                        assertTrue("$label s=$s fret=$f finger 1..4", finger in 1..4)
                        pressedFrets.add(f)
                        fingerFrets.getOrPut(finger) { HashSet() }.add(f)
                        fingerStrings.getOrPut(finger) { ArrayList() }.add(s)
                    }
                    if (f >= 0) {
                        val pc = PitchNames.normalize(openStringPitches[s] + f)
                        assertTrue("$label s=${6 - s} f=$f pc=$pc not in $allowedPcs", pc in allowedPcs)
                        soundedPcs += pc
                    }
                }
                assertTrue(
                    "$label frets=${v.frets.contentToString()} must sound all required pcs $requiredPcs (got $soundedPcs)",
                    soundedPcs.containsAll(requiredPcs),
                )
                if (pressedFrets.isNotEmpty()) {
                    assertTrue("$label span <= 4", pressedFrets.max() - pressedFrets.min() <= 4)
                }
                for ((finger, fretSet) in fingerFrets) {
                    assertEquals("$label finger $finger single fret", 1, fretSet.size)
                    val strings = fingerStrings[finger]!!
                    if (strings.size > 1) {
                        assertEquals("$label multi-string must be barre finger 1", 1, finger)
                        assertEquals("$label barreFret match", fretSet.single(), v.barreFret)
                        assertTrue(
                            "$label barre range must cover all finger-1 strings $strings",
                            strings.all { it in v.barreFromString..v.barreToString },
                        )
                    }
                }
                val sortedFingers = fingerFrets.entries.sortedBy { it.key }
                for (i in 1 until sortedFingers.size) {
                    val prev = sortedFingers[i - 1]
                    val cur = sortedFingers[i]
                    assertTrue(
                        "$label frets=${v.frets.contentToString()} fingers=${v.fingers.contentToString()} 프렛 역전 금지",
                        prev.value.single() <= cur.value.single(),
                    )
                }
                v.barreFret?.let { bf ->
                    assertTrue("$label barre range 0..5", v.barreFromString in 0..5 && v.barreToString in 0..5)
                    assertTrue("$label barreFrom < barreTo", v.barreFromString < v.barreToString)
                    assertEquals("$label barreFrom fret == bf", bf, v.frets[v.barreFromString])
                    var exactCount = 0
                    for (s in v.barreFromString..v.barreToString) {
                        assertTrue("$label barre string s=$s fret >= bf", v.frets[s] >= bf)
                        if (v.frets[s] == bf) {
                            assertEquals("$label barre string finger == 1", 1, v.fingers[s])
                            exactCount++
                        }
                    }
                    assertTrue("$label barre exactCount >= 2", exactCount >= 2)
                }
            }
        }

        // 오픈 사전에 없는 슬래시 코드(예: F#/A#)는 기본 코드 폴백(baseFallback = true)을 반환하고,
        // 슬래시 운지가 있는 코드(예: G/B)는 슬래시 운지(baseFallback = false)를 먼저, 기본 폴백을 뒤에 둔다.
        val exotic = ChordSymbol(6, ChordQuality.MAJ, bass = 10)
        val exoticVoicings = GuitarVoicings.forChord(exotic)
        assertTrue(exoticVoicings.isNotEmpty())
        assertTrue(exoticVoicings.all { it.baseFallback })

        val gOverB = GuitarVoicings.forChord(ChordSymbol(7, ChordQuality.MAJ, bass = 11))
        assertTrue(gOverB.first().baseFallback.not())
        assertTrue(gOverB.any { it.baseFallback })

        // 교정된 대표 오픈/이동식/슬래시 운지 회귀 확인
        assertArrayEquals(
            intArrayOf(3, 2, 0, 0, 0, 1),
            GuitarVoicings.forChord(ChordSymbol(7, ChordQuality.MAJ7)).first().fingers,
        )
        assertArrayEquals(
            intArrayOf(0, 4, 2, 3, 1, 0),
            GuitarVoicings.forChord(ChordSymbol(0, ChordQuality.MAJ6)).first().fingers,
        )
        assertArrayEquals(
            intArrayOf(0, 0, 4, 2, 3, 1),
            GuitarVoicings.forChord(ChordSymbol(9, ChordQuality.AUG)).first().fingers,
        )
        assertArrayEquals(
            intArrayOf(0, 1, 4, 2, 3, 1),
            GuitarVoicings.forChord(ChordSymbol(10, ChordQuality.MINMAJ7)).first().fingers, // BbmMaj7 A-form (x13221)
        )
        assertArrayEquals(
            intArrayOf(0, 0, 4, 2, 3, 1),
            GuitarVoicings.forChord(ChordSymbol(5, ChordQuality.AUG)).first().fingers, // Faug (xx3221)
        )
        assertArrayEquals(
            intArrayOf(4, 0, 2, 3, 1, 0),
            GuitarVoicings.forChord(ChordSymbol(9, ChordQuality.MIN, bass = 7)).first().fingers, // Am/G
        )
        assertArrayEquals(
            intArrayOf(0, 4, 2, 3, 1, 0),
            GuitarVoicings.forChord(ChordSymbol(9, ChordQuality.MIN, bass = 0)).first().fingers, // Am/C
        )
        assertArrayEquals(
            intArrayOf(0, 1, 2, 0, 3, 4),
            GuitarVoicings.forChord(ChordSymbol(9, ChordQuality.DOM7, bass = 1)).first().fingers, // A7/C#
        )

        // 168코드 × 11베이스 전수 검사: 자동 생성(adaptBassVoicings) 슬래시 보이싱은
        // 하이 포지션·인접 개방 뮤트 갭·새끼손가락 저음현 역교차·역순 프렛 배치를 만들지 않는다.
        val librarySet = slashChords.toHashSet()
        for (id in 0 until ChordSymbol.VALID_CHORD_COUNT) {
            val base = ChordSymbol.fromBtcId(id)!!
            val baseVoicingFrets = GuitarVoicings.forChord(base).map { it.frets.toList() }.toHashSet()
            for (bass in 0 until 12) {
                if (bass == base.root) continue
                val chord = ChordSymbol(base.root, base.quality, bass)
                if (chord in librarySet) continue
                val label = chord.format(false)
                val voicings = GuitarVoicings.forChord(chord)
                assertTrue("$label 보이싱 존재", voicings.isNotEmpty())
                for (v in voicings) {
                    if (v.frets.toList() in baseVoicingFrets) continue
                    val bassString = (0 until 6).first { v.frets[it] >= 0 }
                    val lowestPc = PitchNames.normalize(openStringPitches[bassString] + v.frets[bassString])
                    assertEquals("$label 자동 생성 슬래시 최저음은 베이스여야 함", bass, lowestPc)
                    val pressed = (0 until 6).filter { v.frets[it] > 0 }
                    val maxFret = pressed.maxOfOrNull { v.frets[it] } ?: 0
                    assertTrue("$label 하이 포지션($maxFret)에 자동 베이스 부착 금지", maxFret <= 4)
                    if (v.frets[bassString] == 0) {
                        assertTrue(
                            "$label 개방 베이스 옆 뮤트 갭 금지: ${v.frets.contentToString()}",
                            v.frets[bassString + 1] >= 0,
                        )
                    } else {
                        assertTrue(
                            "$label 자동 베이스 새끼손가락(4) 저음현 역교차 금지: ${v.fingers.contentToString()}",
                            v.fingers[bassString] != 4,
                        )
                        val fingerToFret = pressed.map { v.fingers[it] to v.frets[it] }
                        for ((fA, fretA) in fingerToFret) {
                            for ((fB, fretB) in fingerToFret) {
                                if (fA < fB) {
                                    assertTrue(
                                        "$label 역순 운지: frets=${v.frets.contentToString()} fingers=${v.fingers.contentToString()}",
                                        fretA <= fretB,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
