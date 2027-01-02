package com.bandmr.app.chords

import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChordTheoryAndKeyTest {

    @Test
    fun `170종 BTC 클래스 ID 왕복 변환 및 특수 코드 처리`() {
        for (id in 0 until ChordSymbol.VALID_CHORD_COUNT) {
            val chord = ChordSymbol.fromBtcId(id)
            assertNotNull("id=$id should parse", chord)
            assertEquals(id, chord!!.btcId)
        }
        assertNull(ChordSymbol.fromBtcId(ChordSymbol.UNKNOWN_CHORD_ID))
        assertNull(ChordSymbol.fromBtcId(ChordSymbol.NO_CHORD_ID))
        assertNull(ChordSymbol.fromBtcId(-1))
        assertNull(ChordSymbol.fromBtcId(170))
    }

    @Test
    fun `이조와 카포 모양 변환 및 조성별 이명동음 표기`() {
        // Eb (root=3, MAJ) + Capo 1 -> D 모양
        val eb = ChordSymbol(3, ChordQuality.MAJ)
        val dShape = eb.capoShape(1)
        assertEquals(ChordSymbol(2, ChordQuality.MAJ), dShape)
        assertEquals("D", dShape.format(preferFlats = false))

        // F Major에서는 A#이 Bb으로 표기되어야 한다
        val fMajor = MusicalKey(5, isMinor = false)
        assertTrue(fMajor.preferFlats)
        val bb = ChordSymbol(10, ChordQuality.MAJ)
        assertEquals("B♭", bb.format(fMajor.preferFlats))

        // G Major -> -2 반음 -> F Major (-2)
        val gMajor = MusicalKey(7, isMinor = false)
        assertEquals("G Major", gMajor.displayWithTranspose(0))
        assertEquals("G Major → F Major (-2)", gMajor.displayWithTranspose(-2))
        assertEquals("G Major → A Major (+2)", gMajor.displayWithTranspose(2))
    }

    @Test
    fun `대표 진행으로 원곡 키를 정확히 추정한다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(i: Int, root: Int, q: ChordQuality) =
            ChordSegment(i * bar, (i + 1) * bar, ChordSymbol(root, q).btcId)

        // G - Em - C - D - G (G Major)
        val gMajorProg = listOf(
            seg(0, 7, ChordQuality.MAJ),
            seg(1, 4, ChordQuality.MIN),
            seg(2, 0, ChordQuality.MAJ),
            seg(3, 2, ChordQuality.MAJ),
            seg(4, 7, ChordQuality.MAJ),
        )
        assertEquals(MusicalKey(7, isMinor = false), KeyEstimator.estimateKey(gMajorProg))

        // Am - Dm - E7 - Am (A minor)
        val aMinorProg = listOf(
            seg(0, 9, ChordQuality.MIN),
            seg(1, 2, ChordQuality.MIN),
            seg(2, 4, ChordQuality.DOM7),
            seg(3, 9, ChordQuality.MIN),
        )
        assertEquals(MusicalKey(9, isMinor = true), KeyEstimator.estimateKey(aMinorProg))

        // 코드가 없으면 null
        assertNull(KeyEstimator.estimateKey(listOf(ChordSegment(0, bar, ChordSymbol.NO_CHORD_ID))))
    }

    @Test
    fun `바레 위주 키에는 오픈코드 비중이 높은 카포를 추천하고 오픈 키는 카포 0을 유지한다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(i: Int, root: Int, q: ChordQuality) =
            ChordSegment(i * bar, (i + 1) * bar, ChordSymbol(root, q).btcId)

        // Eb - Cm - Ab - Bb (카포 1 -> D - Bm - G - A, 카포 3 -> C - Am - F - G)
        val ebProg = listOf(
            seg(0, 3, ChordQuality.MAJ),
            seg(1, 0, ChordQuality.MIN),
            seg(2, 8, ChordQuality.MAJ),
            seg(3, 10, ChordQuality.MAJ),
        )
        val ebRec = KeyEstimator.recommendCapo(ebProg)
        assertTrue("Eb 진행은 카포 1 또는 3을 추천해야 함: $ebRec", ebRec.capo in setOf(1, 3))
        assertTrue(ebRec.openRatio > ebRec.openRatioAtZero)

        // G - Em - C - D (이미 100% 오픈코드 -> 카포 0 유지)
        val gProg = listOf(
            seg(0, 7, ChordQuality.MAJ),
            seg(1, 4, ChordQuality.MIN),
            seg(2, 0, ChordQuality.MAJ),
            seg(3, 2, ChordQuality.MAJ),
        )
        val gRec = KeyEstimator.recommendCapo(gProg)
        assertEquals(0, gRec.capo)
        assertEquals(1.0f, gRec.openRatio, 0.001f)
    }

    @Test
    fun `감화음·반감화음·증화음은 토닉 종지 보너스를 받지 않는다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(i: Int, root: Int, q: ChordQuality) =
            ChordSegment(i * bar, (i + 1) * bar, ChordSymbol(root, q).btcId)

        // Bm7b5 - E7 - Am - Bm7b5 (A minor의 ii° - V7 - i 진행이 B minor로 오판되지 않아야 함)
        val aMinorHalfDim = listOf(
            seg(0, 11, ChordQuality.HDIM7),
            seg(1, 4, ChordQuality.DOM7),
            seg(2, 9, ChordQuality.MIN),
            seg(3, 11, ChordQuality.HDIM7),
        )
        assertEquals(MusicalKey(9, isMinor = true), KeyEstimator.estimateKey(aMinorHalfDim))

        // 화성단음계 이끔음 감7화음(Am - Dm - G#dim7 - Am)도 A minor로 정확히 판정한다
        val aMinorLeadingDim7 = listOf(
            seg(0, 9, ChordQuality.MIN),
            seg(1, 2, ChordQuality.MIN),
            seg(2, 8, ChordQuality.DIM7),
            seg(3, 9, ChordQuality.MIN),
        )
        assertEquals(MusicalKey(9, isMinor = true), KeyEstimator.estimateKey(aMinorLeadingDim7))

        // 장조 이끔음 감7화음(C - F - Bdim7 - C)도 C Major로 정확히 판정한다
        val cMajorLeadingDim7 = listOf(
            seg(0, 0, ChordQuality.MAJ),
            seg(1, 5, ChordQuality.MAJ),
            seg(2, 11, ChordQuality.DIM7),
            seg(3, 0, ChordQuality.MAJ),
        )
        assertEquals(MusicalKey(0, isMinor = false), KeyEstimator.estimateKey(cMajorLeadingDim7))

        // D6 - Dm6 - Csus2 는 모두 오픈 코드로 인식되어 카포 0이 100% 오픈 비중을 유지한다
        val openExtras = listOf(
            seg(0, 2, ChordQuality.MAJ6),
            seg(1, 2, ChordQuality.MIN6),
            seg(2, 0, ChordQuality.SUS2),
        )
        val rec = KeyEstimator.recommendCapo(openExtras)
        assertEquals(0, rec.capo)
        assertEquals(1.0f, rec.openRatio, 0.001f)
    }

    @Test
    fun `이조된 진행에서도 오픈 코드 모양에 맞춘 카포를 추천한다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(i: Int, root: Int, q: ChordQuality) =
            ChordSegment(i * bar, (i + 1) * bar, ChordSymbol(root, q).btcId)

        // G - Em - C - D 를 2반음 올리면 A - F#m - D - E → 카포 2에서 G - Em - C - D 오픈 모양
        val gProg = listOf(
            seg(0, 7, ChordQuality.MAJ),
            seg(1, 4, ChordQuality.MIN),
            seg(2, 0, ChordQuality.MAJ),
            seg(3, 2, ChordQuality.MAJ),
        )
        val gTransposed = KeyEstimator.recommendCapo(gProg, semitones = 2)
        assertEquals(2, gTransposed.capo)
        assertEquals(1.0f, gTransposed.openRatio, 0.001f)

        // Eb - Cm - Ab - Bb 를 2반음 올리면 F - Dm - Bb - C → 카포 3에서 D - Bm - G - A
        val ebProg = listOf(
            seg(0, 3, ChordQuality.MAJ),
            seg(1, 0, ChordQuality.MIN),
            seg(2, 8, ChordQuality.MAJ),
            seg(3, 10, ChordQuality.MAJ),
        )
        val ebTransposed = KeyEstimator.recommendCapo(ebProg, semitones = 2)
        assertEquals(3, ebTransposed.capo)
        assertEquals(0.75f, ebTransposed.openRatio, 0.001f)
    }

    @Test
    fun `단조 진행의 sus2·sus4와 양 끝 0_3초 잔향 잡음이 원곡 키를 뒤집지 않는다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(start: Long, dur: Long, root: Int, q: ChordQuality) =
            ChordSegment(start, start + dur, ChordSymbol(root, q).btcId)

        // Asus4 - Am - E7 - Asus4 (A minor가 동명장조 A Major로 뒤집히지 않아야 함)
        val aMinorSus = listOf(
            seg(0 * bar, bar, 9, ChordQuality.SUS4),
            seg(1 * bar, bar, 9, ChordQuality.MIN),
            seg(2 * bar, bar, 4, ChordQuality.DOM7),
            seg(3 * bar, bar, 9, ChordQuality.SUS4),
        )
        assertEquals(MusicalKey(9, isMinor = true), KeyEstimator.estimateKey(aMinorSus))

        // 64초 C-G-Am-F 진행 양 끝에 0.28초(3프레임) Am 잔향 파편이 붙어도 C Major 유지
        val glitch = 3L * ChordAnalyzer.HOP_44K // ~0.28s
        val prog = ArrayList<ChordSegment>()
        var cursor = 0L
        prog.add(seg(cursor, glitch, 9, ChordQuality.MIN)); cursor += glitch
        repeat(8) {
            for ((root, q) in listOf(
                0 to ChordQuality.MAJ,
                7 to ChordQuality.MAJ,
                9 to ChordQuality.MIN,
                5 to ChordQuality.MAJ,
            )) {
                prog.add(seg(cursor, bar, root, q)); cursor += bar
            }
        }
        prog.add(seg(cursor, glitch, 9, ChordQuality.MIN))
        assertEquals(MusicalKey(0, isMinor = false), KeyEstimator.estimateKey(prog))
    }

    @Test
    fun `슬래시 코드 ID 패킹·이조·카포 변환·표기 및 키·카포 추천이 정확하다`() {
        val gOverB = ChordSymbol(7, ChordQuality.MAJ, bass = 11)
        assertEquals("G/B", gOverB.format(preferFlats = false))
        assertEquals(gOverB, ChordSymbol.fromBtcId(gOverB.id))
        assertTrue(ChordSymbol.isValidEncodedId(gOverB.id))

        // 이조(+2): G/B -> A/C#
        val aOverCs = gOverB.transpose(2)
        assertEquals(ChordSymbol(9, ChordQuality.MAJ, bass = 1), aOverCs)
        assertEquals("A/C♯", aOverCs.format(preferFlats = false))

        // 카포(1): Eb/G -> D/F#
        val ebOverG = ChordSymbol(3, ChordQuality.MAJ, bass = 7)
        val dOverFs = ebOverG.capoShape(1)
        assertEquals(ChordSymbol(2, ChordQuality.MAJ, bass = 6), dOverFs)
        assertEquals("D/F♯", dOverFs.format(preferFlats = false))

        // bass == root 인코딩은 일반 코드로 정규화되고, 잘못된 인코딩은 거부한다
        assertEquals(ChordSymbol(0, ChordQuality.MAJ).btcId, ChordSymbol.encodeId(0, ChordQuality.MAJ, bass = 0))
        val invalidSameBass = ((0 + 1) shl 8) or ChordSymbol(0, ChordQuality.MAJ).btcId
        assertNull(ChordSymbol.fromBtcId(invalidSameBass))
        assertTrue(!ChordSymbol.isValidEncodedId(invalidSameBass))

        // 슬래시 베이스 하행 진행: C -> G/B -> Am7 -> Am7/G -> F -> C/E -> Dm7 -> G (C Major, 카포 0)
        val bar = 2L * PIPELINE_SAMPLE_RATE
        val walk = listOf(
            ChordSymbol(0, ChordQuality.MAJ),
            ChordSymbol(7, ChordQuality.MAJ, bass = 11),
            ChordSymbol(9, ChordQuality.MIN7),
            ChordSymbol(9, ChordQuality.MIN7, bass = 7),
            ChordSymbol(5, ChordQuality.MAJ),
            ChordSymbol(0, ChordQuality.MAJ, bass = 4),
            ChordSymbol(2, ChordQuality.MIN7),
            ChordSymbol(7, ChordQuality.MAJ),
        ).mapIndexed { i, sym -> ChordSegment(i * bar, (i + 1) * bar, sym.id) }
        assertEquals(MusicalKey(0, isMinor = false), KeyEstimator.estimateKey(walk))
        assertEquals(0, KeyEstimator.recommendCapo(walk).capo)
    }

    @Test
    fun `폴백 슬래시 코드는 오픈 비중에서 제외해 실제 오픈 슬래시가 열리는 카포를 추천하고 오픈 키는 유지한다`() {
        val bar = 2L * PIPELINE_SAMPLE_RATE
        fun seg(i: Int, sym: ChordSymbol) = ChordSegment(i * bar, (i + 1) * bar, sym.id)

        // 1) C/F# (실제 슬래시 운지 없음 -> 기본 C 폴백): 카포 0 기준 openRatioAtZero가 1.0으로 과대 계산되면 안 된다
        val cOverFs = listOf(seg(0, ChordSymbol(0, ChordQuality.MAJ, bass = 6)))
        val cOverFsRec = KeyEstimator.recommendCapo(cOverFs)
        assertEquals(0.0f, cOverFsRec.openRatioAtZero, 0.001f)

        // 2) E - A/B - E/D - A: 카포 0은 A/B·E/D가 폴백(실제 오픈 50%), 카포 2는 D - G/A - D/C - G(실제 오픈 100%)
        val eSlashProg = listOf(
            seg(0, ChordSymbol(4, ChordQuality.MAJ)),
            seg(1, ChordSymbol(9, ChordQuality.MAJ, bass = 11)), // A/B -> 카포 2에서 G/A
            seg(2, ChordSymbol(4, ChordQuality.MAJ, bass = 2)), // E/D -> 카포 2에서 D/C
            seg(3, ChordSymbol(9, ChordQuality.MAJ)),
        )
        val eSlashRec = KeyEstimator.recommendCapo(eSlashProg)
        assertEquals(2, eSlashRec.capo)
        assertEquals(0.5f, eSlashRec.openRatioAtZero, 0.001f)
        assertEquals(1.0f, eSlashRec.openRatio, 0.001f)
        assertTrue(eSlashRec.openRatio > eSlashRec.openRatioAtZero + 0.12f)

        // 3) G - C/D - Em - C/D: 기본 오픈 키 진행은 C/D 폴백이 있어도 scoreSum(1.6) 가중치로 카포 0을 유지한다
        val gWithFallbackSlash = listOf(
            seg(0, ChordSymbol(7, ChordQuality.MAJ)),
            seg(1, ChordSymbol(0, ChordQuality.MAJ, bass = 2)), // C/D (폴백)
            seg(2, ChordSymbol(4, ChordQuality.MIN)),
            seg(3, ChordSymbol(0, ChordQuality.MAJ, bass = 2)),
        )
        val gRec = KeyEstimator.recommendCapo(gWithFallbackSlash)
        assertEquals(0, gRec.capo)

        // 4) 자동 생성 오픈 슬래시(C6/E, Am7/E, A7/E, D7/A)와 EASY_SHAPES 기반 오픈 슬래시(F/A, Bm/A)는 openRatio에 반영한다
        val autoOpenSlashes = listOf(
            seg(0, ChordSymbol(0, ChordQuality.MAJ6, bass = 4)), // C6/E
            seg(1, ChordSymbol(9, ChordQuality.MIN7, bass = 4)), // Am7/E
            seg(2, ChordSymbol(9, ChordQuality.DOM7, bass = 4)), // A7/E
            seg(3, ChordSymbol(2, ChordQuality.DOM7, bass = 9)), // D7/A
            seg(4, ChordSymbol(5, ChordQuality.MAJ, bass = 9)), // F/A (EASY_SHAPES + 오픈 슬래시)
            seg(5, ChordSymbol(11, ChordQuality.MIN, bass = 9)), // Bm/A (EASY_SHAPES + 오픈 슬래시)
        )
        val autoOpenRec = KeyEstimator.recommendCapo(autoOpenSlashes)
        assertEquals(0, autoOpenRec.capo)
        assertEquals(1.0f, autoOpenRec.openRatioAtZero, 0.001f)

        // 5) 비오픈 화성 자동 슬래시(F#aug/A, Cdim7/E)와 풀 바레 슬래시(Bm/F#)는 openRatio에서 제외한다
        val nonOpenSlashes = listOf(
            seg(0, ChordSymbol(6, ChordQuality.AUG, bass = 9)), // F#aug/A
            seg(1, ChordSymbol(0, ChordQuality.DIM7, bass = 4)), // Cdim7/E
            seg(2, ChordSymbol(11, ChordQuality.MIN, bass = 6)), // Bm/F# (풀 바레)
        )
        val nonOpenRec = KeyEstimator.recommendCapo(nonOpenSlashes)
        assertEquals(0.0f, nonOpenRec.openRatioAtZero, 0.001f)
    }
}
