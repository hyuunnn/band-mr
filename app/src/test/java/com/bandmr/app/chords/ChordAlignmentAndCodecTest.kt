package com.bandmr.app.chords

import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.data.ChordSegmentsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChordAlignmentAndCodecTest {

    @Test
    fun `코드 세그먼트 바이너리 코덱 왕복 직렬화 및 손상 바이트 거부`() {
        val original = listOf(
            ChordSegment(0L, 44100L, ChordSymbol(0, ChordQuality.MAJ).btcId),
            ChordSegment(44100L, 132300L, ChordSymbol(9, ChordQuality.MIN).btcId),
            ChordSegment(132300L, 176400L, ChordSymbol.NO_CHORD_ID),
        )
        val encoded = ChordSegmentsCodec.encode(original)
        assertEquals(original, ChordSegmentsCodec.decode(encoded))

        // 손상·잘림·버전 불일치 바이트는 빈 목록으로 안전하게 처리
        assertTrue(ChordSegmentsCodec.decode(ByteArray(0)).isEmpty())
        assertTrue(ChordSegmentsCodec.decode(encoded.copyOf(encoded.size - 3)).isEmpty())
        val wrongVersion = encoded.copyOf().also { it[0] = 99 }
        assertTrue(ChordSegmentsCodec.decode(wrongVersion).isEmpty())
    }

    @Test
    fun `BeatGrid 마디 경계 정렬과 실시간 스냅샷 전환 예고`() {
        val beatFrames = PIPELINE_SAMPLE_RATE / 2L // 120 BPM = 0.5s/beat
        val barFrames = beatFrames * 4L // 2.0s/bar
        val totalFrames = barFrames * 3L // 3마디 = 6초

        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val amId = ChordSymbol(9, ChordQuality.MIN).btcId
        val fId = ChordSymbol(5, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId

        val segments = listOf(
            ChordSegment(0L, barFrames, cId), // 마디 1: C . . .
            ChordSegment(barFrames, barFrames * 2, amId), // 마디 2: Am . . .
            ChordSegment(barFrames * 2, barFrames * 2 + beatFrames * 2, fId), // 마디 3 앞 2박: F .
            ChordSegment(barFrames * 2 + beatFrames * 2, totalFrames, gId), // 마디 3 뒤 2박: G .
        )

        val grid = BeatGrid.manual(120.0, 0L)
        val measures = ChordAlignment.buildMeasures(segments, totalFrames, grid)
        assertEquals(3, measures.size)

        // 마디 1: 첫 박만 새 코드, 나머지 3박은 continuation
        assertEquals(cId, measures[0].slots[0].chordId)
        assertFalse(measures[0].slots[0].continuation)
        assertTrue(measures[0].slots[1].continuation)
        assertTrue(measures[0].slots[2].continuation)
        assertTrue(measures[0].slots[3].continuation)

        // 마디 3: F . G .
        assertEquals(fId, measures[2].slots[0].chordId)
        assertFalse(measures[2].slots[0].continuation)
        assertTrue(measures[2].slots[1].continuation)
        assertEquals(gId, measures[2].slots[2].chordId)
        assertFalse(measures[2].slots[2].continuation)
        assertTrue(measures[2].slots[3].continuation)

        // 마디 1의 3번째 박(beatIndex=2) 중간 지점 스냅샷 -> 다음 코드 Am, 2박 후
        val snap = ChordAlignment.snapshotAt(measures, beatFrames * 2 + beatFrames / 2)
        assertNotNull(snap)
        assertEquals(0, snap!!.measureIndex)
        assertEquals(2, snap.slotIndex)
        assertEquals(cId, snap.currentChordId)
        assertEquals(amId, snap.nextChordId)
        assertEquals(2, snap.beatsUntilNext)
        assertEquals(0.5f, snap.slotProgress, 0.01f)

        // 마지막 코드 구간에서는 다음 코드가 null
        val endSnap = ChordAlignment.snapshotAt(measures, barFrames * 2 + beatFrames * 3)
        assertNotNull(endSnap)
        assertEquals(gId, endSnap!!.currentChordId)
        assertNull(endSnap.nextChordId)
    }

    @Test
    fun `BPM 미분석 폴백 격자에서도 마디를 생성한다`() {
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val total = 4L * PIPELINE_SAMPLE_RATE
        val measures = ChordAlignment.buildMeasures(
            segments = listOf(ChordSegment(0L, total, cId)),
            totalFrames = total,
            grid = null,
        )
        assertEquals(2, measures.size)
        assertEquals(4, measures[0].slots.size)
    }

    @Test
    fun `로짓 디코더가 짧은 튐과 X 클래스를 정리한다`() {
        val frames = 12
        val numClasses = ChordAnalyzer.NUM_CLASSES
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val logits = FloatArray(frames * numClasses) { -5f }

        // 0..4: C, 5: 단일 프레임 G 튐(흡수되어야 함), 6..11: C
        for (f in 0 until frames) {
            val id = if (f == 5) gId else cId
            logits[f * numClasses + id] = 10f
        }
        val totalAudio = frames * ChordAnalyzer.HOP_44K
        val segs = ChordAnalyzer.decodeSegmentsFromLogits(logits, frames, totalAudio)
        assertEquals(1, segs.size)
        assertEquals(cId, segs[0].chordId)
        assertEquals(0L, segs[0].startFrame)
        assertEquals(totalAudio, segs[0].endFrame)

        // 청크 시작 인덱스 생성 확인
        assertEquals(listOf(0), ChordAnalyzer.buildChunkStartFrames(80))
        assertEquals(listOf(0, 54, 108, 142), ChordAnalyzer.buildChunkStartFrames(250))
    }
}
