package com.bandmr.app.chords

import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.data.ChordSegmentsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    fun `BeatGrid 마디 경계 정렬과 실시간 스냅샷 조회`() {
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

        // 마디 1의 3번째 박(beatIndex=2) 중간 지점 스냅샷
        val packed = ChordAlignment.locateSlotPacked(measures, beatFrames * 2 + beatFrames / 2)
        assertTrue(packed >= 0L)
        val snap = ChordAlignment.snapshotForSlot(measures, (packed ushr 32).toInt(), packed.toInt())
        assertNotNull(snap)
        assertEquals(0, snap!!.measureIndex)
        assertEquals(2, snap.slotIndex)
        assertEquals(cId, snap.currentChordId)

        // 마지막 코드 구간 스냅샷
        val endPacked = ChordAlignment.locateSlotPacked(measures, barFrames * 2 + beatFrames * 3)
        assertTrue(endPacked >= 0L)
        val endSnap = ChordAlignment.snapshotForSlot(measures, (endPacked ushr 32).toInt(), endPacked.toInt())
        assertNotNull(endSnap)
        assertEquals(2, endSnap!!.measureIndex)
        assertEquals(3, endSnap.slotIndex)
        assertEquals(gId, endSnap.currentChordId)

        // 빈 목록 및 경계 바깥 프레임 처리
        assertEquals(-1L, ChordAlignment.locateSlotPacked(emptyList(), 0L))
        assertEquals(0L, ChordAlignment.locateSlotPacked(measures, -100L))
        val overflowPacked = ChordAlignment.locateSlotPacked(measures, totalFrames + 10_000L)
        assertEquals(2, (overflowPacked ushr 32).toInt())
        assertEquals(3, overflowPacked.toInt())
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
    fun `로짓 디코더가 짧은 튐을 흡수하고 3프레임 이상 구간과 X-N 정규화를 정확히 처리한다`() {
        val frames = 20
        val numClasses = ChordAnalyzer.NUM_CLASSES
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val amId = ChordSymbol(9, ChordQuality.MIN).btcId
        val logits = FloatArray(frames * numClasses) { -5f }

        // 0..4: C
        // 5..6: 2프레임 G 튐(이동평균을 통과해 MIN_SEGMENT_FRAMES=3 미만인 2프레임 런으로 남았다가 인접 C 구간에 흡수되어야 함)
        // 7..11: C
        // 12..15: 4프레임 Am(>= MIN_SEGMENT_FRAMES → 유지되어야 함)
        // 16..19: 4프레임 UNKNOWN_CHORD_ID(168) → NO_CHORD_ID(169)로 정규화되어야 함
        for (f in 0 until frames) {
            val id = when (f) {
                in 5..6 -> gId
                in 12..15 -> amId
                in 16..19 -> ChordSymbol.UNKNOWN_CHORD_ID
                else -> cId
            }
            logits[f * numClasses + id] = 20f
        }
        val totalAudio = frames * ChordAnalyzer.HOP_44K
        val segs = ChordAnalyzer.decodeSegmentsFromLogits(logits, frames, totalAudio)
        assertEquals(3, segs.size)
        assertEquals(cId, segs[0].chordId)
        assertEquals(0L, segs[0].startFrame)
        assertEquals(12L * ChordAnalyzer.HOP_44K, segs[0].endFrame)
        assertEquals(amId, segs[1].chordId)
        assertEquals(12L * ChordAnalyzer.HOP_44K, segs[1].startFrame)
        assertEquals(16L * ChordAnalyzer.HOP_44K, segs[1].endFrame)
        assertEquals(ChordSymbol.NO_CHORD_ID, segs[2].chordId)
        assertEquals(16L * ChordAnalyzer.HOP_44K, segs[2].startFrame)
        assertEquals(totalAudio, segs[2].endFrame)

        // 청크 시작 인덱스 생성 확인
        assertEquals(listOf(0), ChordAnalyzer.buildChunkStartFrames(80))
        assertEquals(listOf(0, 54, 108, 142), ChordAnalyzer.buildChunkStartFrames(250))
    }

    @Test
    fun `BeatGrid beatTimeline이 인트로·다운비트·아웃트로와 비영 앵커를 연속 구간으로 펼친다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 0.5s (120 BPM)
        // 3/4박자 분석 박: 첫 박이 1.25초(인트로 2.5박), 다운비트는 0, 3, 6번째 박, 곡 끝은 마지막 박 + 2.5박
        val firstTick = beat * 2L + beat / 2L
        val ticks = LongArray(7) { i -> firstTick + i * beat }
        val downbeats = longArrayOf(ticks[0], ticks[3], ticks[6])
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(ticks),
            BeatGrid.encodePositions(downbeats),
        )!!
        val totalFrames = ticks.last() + beat * 2L + beat / 2L
        val slots = grid.beatTimeline(totalFrames)

        assertTrue(slots.isNotEmpty())
        assertEquals(0L, slots.first().startFrame)
        assertEquals(totalFrames, slots.last().endFrame)
        for (i in 1 until slots.size) {
            assertEquals("슬롯 경계가 끊김 없이 이어져야 함", slots[i - 1].endFrame, slots[i].startFrame)
            assertTrue(slots[i].endFrame > slots[i].startFrame)
        }
        // 첫 분석 박 위치의 슬롯은 다운비트(beatInBar == 0)여야 함
        val firstDetectedSlot = slots.first { it.startFrame == firstTick }
        assertEquals(0, firstDetectedSlot.beatInBar)
        // 3/4박자이므로 다음 다운비트는 3박 뒤
        val idxFirst = slots.indexOf(firstDetectedSlot)
        assertEquals(1, slots[idxFirst + 1].beatInBar)
        assertEquals(2, slots[idxFirst + 2].beatInBar)
        assertEquals(0, slots[idxFirst + 3].beatInBar)

        // 수동 BPM 비영 앵커: [0, anchor) 픽업 슬롯 포함해 전체 연속 커버
        val anchor = beat / 2L
        val manualTotal = beat * 4L + anchor
        val manualSlots = BeatGrid.manual(120.0, anchor).beatTimeline(manualTotal)
        assertEquals(0L, manualSlots.first().startFrame)
        assertEquals(anchor, manualSlots.first().endFrame)
        assertEquals(3, manualSlots.first().beatInBar)
        assertEquals(0, manualSlots[1].beatInBar)
        assertEquals(manualTotal, manualSlots.last().endFrame)
    }

    @Test
    fun `dominantChord는 점유 길이가 동률일 때 먼저 등장한 코드를 결정적으로 선택한다`() {
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val half = 10_000L
        assertEquals(
            gId,
            ChordAlignment.dominantChord(
                listOf(ChordSegment(0L, half, gId), ChordSegment(half, half * 2, cId)),
                0L,
                half * 2,
            ),
        )
        assertEquals(
            cId,
            ChordAlignment.dominantChord(
                listOf(ChordSegment(0L, half, cId), ChordSegment(half, half * 2, gId)),
                0L,
                half * 2,
            ),
        )
    }

    @Test
    fun `로짓 디코더가 곡 맨 앞과 맨 끝의 짧은 1-2프레임 잡음도 인접 구간으로 흡수한다`() {
        val frames = 12
        val numClasses = ChordAnalyzer.NUM_CLASSES
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val fId = ChordSymbol(5, ChordQuality.MAJ).btcId
        val logits = FloatArray(frames * numClasses) { -5f }

        // 0..1: 2프레임 G 잡음, 2..9: 8프레임 C 본구간, 10..11: 2프레임 F 잡음
        for (f in 0 until frames) {
            val id = when (f) {
                in 0..1 -> gId
                in 10..11 -> fId
                else -> cId
            }
            logits[f * numClasses + id] = 20f
        }
        val totalAudio = frames * ChordAnalyzer.HOP_44K
        val segs = ChordAnalyzer.decodeSegmentsFromLogits(logits, frames, totalAudio)
        assertEquals(1, segs.size)
        assertEquals(cId, segs[0].chordId)
        assertEquals(0L, segs[0].startFrame)
        assertEquals(totalAudio, segs[0].endFrame)
    }

    @Test
    fun `로짓 디코더가 연속된 짧은 튐도 끝단과 전환 구간에서 모두 수렴 흡수한다`() {
        val numClasses = ChordAnalyzer.NUM_CLASSES
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val dId = ChordSymbol(2, ChordQuality.MAJ).btcId
        val eId = ChordSymbol(4, ChordQuality.MIN).btcId
        val fId = ChordSymbol(5, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val aId = ChordSymbol(9, ChordQuality.MIN).btcId

        fun logitsFor(ids: IntArray): FloatArray {
            val out = FloatArray(ids.size * numClasses) { -5f }
            for (f in ids.indices) out[f * numClasses + ids[f]] = 20f
            return out
        }

        // 앞단 연속 짧은 튐: [A(1), G(1), C(10)] -> [C(12)]
        val leadingIds = IntArray(12) { f ->
            when (f) {
                0 -> aId
                1 -> gId
                else -> cId
            }
        }
        val leadingSegs = ChordAnalyzer.decodeSegmentsFromLogits(
            logitsFor(leadingIds),
            leadingIds.size,
            leadingIds.size * ChordAnalyzer.HOP_44K,
        )
        assertEquals(1, leadingSegs.size)
        assertEquals(cId, leadingSegs[0].chordId)

        // 끝단 연속 짧은 튐: [C(10), G(1), A(1)] -> [C(12)]
        val trailingIds = IntArray(12) { f ->
            when (f) {
                10 -> gId
                11 -> aId
                else -> cId
            }
        }
        val trailingSegs = ChordAnalyzer.decodeSegmentsFromLogits(
            logitsFor(trailingIds),
            trailingIds.size,
            trailingIds.size * ChordAnalyzer.HOP_44K,
        )
        assertEquals(1, trailingSegs.size)
        assertEquals(cId, trailingSegs[0].chordId)

        // 중간 연속 짧은 튐: [C(6), D(1), E(2), F(2), G(6)] -> [C(7), G(10)]
        val middleIds = IntArray(17) { f ->
            when (f) {
                in 0..5 -> cId
                6 -> dId
                in 7..8 -> eId
                in 9..10 -> fId
                else -> gId
            }
        }
        val middleSegs = ChordAnalyzer.decodeSegmentsFromLogits(
            logitsFor(middleIds),
            middleIds.size,
            middleIds.size * ChordAnalyzer.HOP_44K,
        )
        assertEquals(2, middleSegs.size)
        assertEquals(cId, middleSegs[0].chordId)
        assertEquals(7L * ChordAnalyzer.HOP_44K, middleSegs[0].endFrame)
        assertEquals(gId, middleSegs[1].chordId)
        assertEquals(7L * ChordAnalyzer.HOP_44K, middleSegs[1].startFrame)
        assertEquals(17L * ChordAnalyzer.HOP_44K, middleSegs[1].endFrame)
    }

    @Test
    fun `buildMeasures는 초반 40ms 무음과 끝단 1ms 자투리를 흡수하되 250ms 실제 픽업은 보존한다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 0.5s (120 BPM)
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId

        // MP3 프라이밍 무음 40ms 후 첫 다운비트 + 끝단 1ms 자투리
        val priming = PIPELINE_SAMPLE_RATE * 40L / 1000L
        val ticks = LongArray(8) { i -> priming + i * beat }
        val downbeats = longArrayOf(ticks[0], ticks[4])
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(ticks),
            BeatGrid.encodePositions(downbeats),
        )!!
        val trailing1ms = PIPELINE_SAMPLE_RATE / 1000L
        val total = ticks.last() + beat + trailing1ms
        val segs = listOf(
            ChordSegment(0L, ticks[4], cId),
            ChordSegment(ticks[4], total, gId),
        )
        val measures = ChordAlignment.buildMeasures(segs, total, grid)
        assertEquals(2, measures.size)
        assertEquals(0L, measures.first().startFrame)
        assertEquals(total, measures.last().endFrame)
        assertEquals(4, measures[0].slots.size)
        assertEquals(4, measures[1].slots.size)
        assertEquals(cId, measures[0].slots[0].chordId)
        assertEquals(gId, measures[1].slots[0].chordId)

        // 실제 반박 픽업(250ms)은 별도 픽업 마디로 유지한다
        val pickup = beat / 2L
        val pickupTotal = pickup + beat * 4L
        val pickupMeasures = ChordAlignment.buildMeasures(
            segments = listOf(ChordSegment(0L, pickupTotal, cId)),
            totalFrames = pickupTotal,
            grid = BeatGrid.manual(120.0, pickup),
        )
        assertEquals(2, pickupMeasures.size)
        assertEquals(1, pickupMeasures[0].slots.size)
        assertEquals(0L, pickupMeasures[0].startFrame)
        assertEquals(pickup, pickupMeasures[0].endFrame)
        assertEquals(4, pickupMeasures[1].slots.size)
    }

    @Test
    fun `첫 박이 다운비트가 아니어도 초반 유령 조각을 흡수한다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 0.5s (120 BPM)
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val priming = PIPELINE_SAMPLE_RATE * 40L / 1000L
        val ticks = LongArray(8) { i -> priming + i * beat }
        // 첫 다운비트가 첫 박(ticks[0])이 아니어서 첫 박의 beatInBar가 3인 격자
        val downbeats = longArrayOf(ticks[1], ticks[5])
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(ticks),
            BeatGrid.encodePositions(downbeats),
        )!!
        val total = ticks.last() + beat
        val measures = ChordAlignment.buildMeasures(
            segments = listOf(ChordSegment(0L, total, cId)),
            totalFrames = total,
            grid = grid,
        )
        assertEquals(3, measures.size)
        assertEquals(0L, measures[0].startFrame)
        assertEquals(1, measures[0].slots.size)
        assertEquals(0L, measures[0].slots[0].startFrame)
        assertEquals(ticks[1], measures[0].endFrame)
        assertEquals(4, measures[1].slots.size)
        assertEquals(3, measures[2].slots.size)
    }

    @Test
    fun `3박 픽업 앞 40ms 초반 유령 조각은 beatInBar가 0이어도 흡수한다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 0.5s (120 BPM)
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val priming = PIPELINE_SAMPLE_RATE * 40L / 1000L
        val ticks = LongArray(8) { i -> priming + i * beat }
        // 3박 픽업(ticks[0..2]의 beatInBar = 1, 2, 3; 첫 다운비트 = ticks[3]) -> 초반 40ms 유령 슬롯의 beatInBar는 0
        val downbeats = longArrayOf(ticks[3], ticks[7])
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(ticks),
            BeatGrid.encodePositions(downbeats),
        )!!
        val total = ticks.last() + beat
        val measures = ChordAlignment.buildMeasures(
            segments = listOf(ChordSegment(0L, total, cId)),
            totalFrames = total,
            grid = grid,
        )
        assertEquals(3, measures.size)
        assertEquals(3, measures[0].slots.size)
        assertEquals(0L, measures[0].slots[0].startFrame)
        assertEquals(ticks[1], measures[0].slots[0].endFrame)
        assertFalse(measures[0].slots[0].continuation)
        assertEquals(4, measures[1].slots.size)
        assertEquals(ticks[3], measures[1].startFrame)
    }

    @Test
    fun `손상된 세그먼트 페이로드(음수·역전·겹침·초과프레임·잘못된ID)는 디코딩에서 거부한다`() {
        fun rawBlob(vararg records: Triple<Long, Long, Int>): ByteArray {
            val buf = ByteBuffer.allocate(5 + records.size * 18).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(1.toByte())
            buf.putInt(records.size)
            for ((s, e, id) in records) {
                buf.putLong(s)
                buf.putLong(e)
                buf.putShort(id.toShort())
            }
            return buf.array()
        }

        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        // 음수 시작 프레임
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(-10L, 44100L, cId))).isEmpty())
        // end <= start
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(44100L, 44100L, cId))).isEmpty())
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(88200L, 44100L, cId))).isEmpty())
        // 겹치거나 비정렬된 세그먼트
        assertTrue(
            ChordSegmentsCodec.decode(
                rawBlob(
                    Triple(0L, 50000L, cId),
                    Triple(40000L, 90000L, cId),
                ),
            ).isEmpty(),
        )
        // 상한을 초과한 비정상 끝 프레임 (OOM/ANR 유발 방지)
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(0L, Long.MAX_VALUE, cId))).isEmpty())
        assertTrue(
            ChordSegmentsCodec.decode(
                rawBlob(Triple(0L, ChordSegmentsCodec.MAX_SEGMENT_FRAMES + 1L, cId)),
            ).isEmpty(),
        )
        // 허용 범위 밖 코드 ID
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(0L, 44100L, ChordSymbol.NUM_CLASSES))).isEmpty())
        assertTrue(ChordSegmentsCodec.decode(rawBlob(Triple(0L, 44100L, 0xFFFF))).isEmpty())
    }

    @Test
    fun `buildMeasures는 곡 길이를 크게 넘는 손상 세그먼트 끝값을 상한으로 제한한다`() {
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val songFrames = 6L * PIPELINE_SAMPLE_RATE // 6초 곡
        val corrupted = listOf(ChordSegment(0L, Long.MAX_VALUE, cId))

        // totalFrames(6초) + 10초 여유 = 최대 16초(120 BPM 기준 8마디)로 제한되어 폭주하지 않는다.
        val measures = ChordAlignment.buildMeasures(corrupted, songFrames, grid = null)
        assertEquals(8, measures.size)
        assertEquals(16L * PIPELINE_SAMPLE_RATE, measures.last().endFrame)

        // 메타데이터·WAV 길이 소폭 차이(예: 1초)는 그대로 보존한다.
        val slightDrift = listOf(ChordSegment(0L, 7L * PIPELINE_SAMPLE_RATE, cId))
        val driftMeasures = ChordAlignment.buildMeasures(slightDrift, songFrames, grid = null)
        assertEquals(7L * PIPELINE_SAMPLE_RATE, driftMeasures.last().endFrame)
    }

    @Test
    fun `슬래시 코드 세그먼트 v2 코덱 왕복 직렬화 및 v1 호환성을 유지한다`() {
        val plainOnly = listOf(
            ChordSegment(0L, 44100L, ChordSymbol(0, ChordQuality.MAJ).id),
        )
        val v1Bytes = ChordSegmentsCodec.encode(plainOnly)
        assertEquals(1.toByte(), v1Bytes[0])
        assertEquals(plainOnly, ChordSegmentsCodec.decode(v1Bytes))

        val withSlash = listOf(
            ChordSegment(0L, 44100L, ChordSymbol(0, ChordQuality.MAJ).id),
            ChordSegment(44100L, 88200L, ChordSymbol(7, ChordQuality.MAJ, bass = 11).id), // G/B
            ChordSegment(88200L, 132300L, ChordSymbol(9, ChordQuality.MIN7, bass = 7).id), // Am7/G
            ChordSegment(132300L, 176400L, ChordSymbol.NO_CHORD_ID),
        )
        val v2Bytes = ChordSegmentsCodec.encode(withSlash)
        assertEquals(2.toByte(), v2Bytes[0])
        assertEquals(withSlash, ChordSegmentsCodec.decode(v2Bytes))
    }

    @Test
    fun `앙상블 융합과 슬래시 베이스 추출이 베이스 하행과 짧은 잡음 억제를 정확히 처리한다`() {
        val amId = ChordSymbol(9, ChordQuality.MIN).btcId
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val amOverGId = ChordSymbol(9, ChordQuality.MIN, bass = 7).id
        val gOverBId = ChordSymbol(7, ChordQuality.MAJ, bass = 11).id

        // 1) fuseChunkBtcAndCnn: BTC가 Am과 C 사이에서 애매할 때 CNN-LSTM이 Am(min, root=9)을 지지하면 Am이 우승
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val btc = FloatArray(ChordAnalyzer.NUM_CLASSES) { -5f }.apply {
            this[cId] = 2.0f
            this[amId] = 1.95f
        }
        val cnn = FloatArray(ChordAnalyzer.CNN_OUT_DIM) { 0.001f }.apply {
            // triad group 2 (MIN), root 9 -> (2-1)*12 + 1 + 9 = 22
            this[ChordAnalyzer.CNN_TRIAD_OFFSET + 22] = 0.90f
            this[ChordAnalyzer.CNN_SEVENTH_OFFSET + 0] = 0.95f
            this[ChordAnalyzer.CNN_THIRTEENTH_OFFSET + 0] = 0.95f
        }
        val fused = ChordAnalyzer.fuseChunkBtcAndCnn(btc, cnn, frameCount = 1)
        assertTrue(fused[amId] > fused[cId])

        // 2) resolveSlashBass: 구성음 전위(G/B)는 0.50에서 채택, 경과 베이스(Am/G)는 0.60에서 채택·0.48에서는 기각
        val gSym = ChordSymbol(7, ChordQuality.MAJ)
        val amSym = ChordSymbol(9, ChordQuality.MIN)
        val gOverBProbs = FloatArray(ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }.apply {
            this[1 + 11] = 0.50f // B
            this[1 + 7] = 0.30f // G
        }
        assertEquals(11, ChordAnalyzer.resolveSlashBass(gSym, gOverBProbs))

        // no-bass(N, 인덱스 0) 확률이 더 높으면 구성음 전위여도 슬래시를 채택하지 않는다
        val noBassDominant = FloatArray(ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }.apply {
            this[0] = 0.50f
            this[1 + 11] = 0.46f
            this[1 + 7] = 0.02f
        }
        assertEquals(null, ChordAnalyzer.resolveSlashBass(gSym, noBassDominant))

        val weakPassingProbs = FloatArray(ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }.apply {
            this[1 + 7] = 0.48f // G (Am 트라이어드 비구성음 -> 0.55 미만이라 기각)
            this[1 + 9] = 0.25f
        }
        assertEquals(null, ChordAnalyzer.resolveSlashBass(amSym, weakPassingProbs))

        val strongPassingProbs = FloatArray(ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }.apply {
            this[1 + 7] = 0.62f // G
            this[1 + 9] = 0.25f
        }
        assertEquals(7, ChordAnalyzer.resolveSlashBass(amSym, strongPassingProbs))

        // 3) decodeEnsembleSegments: Am(6프레임) -> Am/G(6프레임) 분할 + 1프레임 슬래시 튐 흡수
        val frames = 18
        val fusedSeq = FloatArray(frames * ChordAnalyzer.NUM_CLASSES) { -5f }
        val bassSeq = FloatArray(frames * ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }
        for (f in 0 until frames) {
            val base = f * ChordAnalyzer.NUM_CLASSES
            val bBase = f * ChordAnalyzer.CNN_BASS_CLASSES
            when {
                f < 6 -> {
                    fusedSeq[base + amId] = 4f
                    // f == 2에 1프레임 G 베이스 튐이 있어도 3프레임 이동평균·흡수로 제거되어야 함
                    if (f == 2) bassSeq[bBase + 1 + 7] = 0.70f else bassSeq[bBase + 1 + 9] = 0.85f
                }
                f < 12 -> {
                    fusedSeq[base + amId] = 4f
                    bassSeq[bBase + 1 + 7] = 0.80f // Am/G
                    bassSeq[bBase + 1 + 9] = 0.10f
                }
                else -> {
                    fusedSeq[base + gId] = 4f
                    bassSeq[bBase + 1 + 11] = 0.75f // G/B
                    bassSeq[bBase + 1 + 7] = 0.15f
                }
            }
        }
        val segs = ChordAnalyzer.decodeEnsembleSegments(fusedSeq, bassSeq, frames, frames * ChordAnalyzer.HOP_44K)
        assertEquals(listOf(amId, amOverGId, gOverBId), segs.map { it.chordId })
    }

    @Test
    fun `앙상블 디코더는 짧은 본코드 안에서 슬래시 베이스가 바뀌어도 본코드를 이웃 코드로 소실시키지 않는다`() {
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val amId = ChordSymbol(9, ChordQuality.MIN).btcId
        val fId = ChordSymbol(5, ChordQuality.MAJ).btcId

        fun runCase(amFrameCount: Int, slashFrames: Set<Int>): List<ChordSegment> {
            val frames = 8 + amFrameCount + 8
            val fused = FloatArray(frames * ChordAnalyzer.NUM_CLASSES) { -5f }
            val bass = FloatArray(frames * ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }
            for (f in 0 until frames) {
                val base = f * ChordAnalyzer.NUM_CLASSES
                val bBase = f * ChordAnalyzer.CNN_BASS_CLASSES
                when {
                    f < 8 -> {
                        fused[base + cId] = 4f
                        bass[bBase + 1 + 0] = 0.85f
                    }
                    f < 8 + amFrameCount -> {
                        fused[base + amId] = 4f
                        if ((f - 8) in slashFrames) {
                            bass[bBase + 1 + 7] = 0.85f // G (Am/G)
                            bass[bBase + 1 + 9] = 0.05f
                        } else {
                            bass[bBase + 1 + 9] = 0.85f // A (Am)
                        }
                    }
                    else -> {
                        fused[base + fId] = 4f
                        bass[bBase + 1 + 5] = 0.85f
                    }
                }
            }
            return ChordAnalyzer.decodeEnsembleSegments(fused, bass, frames, frames * ChordAnalyzer.HOP_44K)
        }

        // [C(8), Am(2), Am/G(2), F(8)] -> Am(4)가 소실되지 않고 2프레임 슬래시 조각은 Am으로 폴백
        val split4 = runCase(amFrameCount = 4, slashFrames = setOf(2, 3))
        assertEquals(listOf(cId, amId, fId), split4.map { it.chordId })
        assertEquals(8L * ChordAnalyzer.HOP_44K, split4[1].startFrame)
        assertEquals(12L * ChordAnalyzer.HOP_44K, split4[1].endFrame)

        // [C(8), Am(2), Am/G(1), Am(2), F(8)] -> 중앙 1프레임 슬래시 튐에도 Am(5) 보존
        val jitter5 = runCase(amFrameCount = 5, slashFrames = setOf(2))
        assertEquals(listOf(cId, amId, fId), jitter5.map { it.chordId })
        assertEquals(8L * ChordAnalyzer.HOP_44K, jitter5[1].startFrame)
        assertEquals(13L * ChordAnalyzer.HOP_44K, jitter5[1].endFrame)

        // [C(8), Am(2), Am/G(3), F(8)] -> 3프레임 이상 지속되는 Am/G는 유지되고 앞 2프레임은 Am/G로 흡수
        val amOverGId = ChordSymbol(9, ChordQuality.MIN, bass = 7).id
        val sustained5 = runCase(amFrameCount = 5, slashFrames = setOf(2, 3, 4))
        assertEquals(listOf(cId, amOverGId, fId), sustained5.map { it.chordId })
    }

    @Test
    fun `앙상블 융합은 BTC의 UNKNOWN과 NO_CHORD 확률을 합산해 비화성 구간 오탐을 막고 확실한 코드는 보존한다`() {
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId

        fun btcLogitsFromProbs(probs: Map<Int, Double>): FloatArray {
            val remainder = (1.0 - probs.values.sum()).coerceAtLeast(1e-9)
            val otherCount = ChordAnalyzer.NUM_CLASSES - probs.size
            val otherProb = remainder / otherCount
            return FloatArray(ChordAnalyzer.NUM_CLASSES) { c ->
                kotlin.math.ln(probs[c] ?: otherProb).toFloat()
            }
        }

        fun cnnProbs(noChord: Float, cMajTriad: Float): FloatArray {
            val out = FloatArray(ChordAnalyzer.CNN_OUT_DIM) { 1e-4f }
            out[ChordAnalyzer.CNN_TRIAD_OFFSET] = noChord
            // triad group 1 (MAJ), root 0 (C) -> (1-1)*12 + 1 + 0 = 1
            out[ChordAnalyzer.CNN_TRIAD_OFFSET + 1] = cMajTriad
            out[ChordAnalyzer.CNN_SEVENTH_OFFSET + 0] = 0.96f
            out[ChordAnalyzer.CNN_THIRTEENTH_OFFSET + 0] = 0.96f
            return out
        }

        // 1) 양쪽 모두 비화성 확신(BTC: X=0.90, N=0.01, C=0.04 / CNN: N=0.60, C=0.15) -> NO_CHORD 우승
        val nonHarmonicBtc = btcLogitsFromProbs(
            mapOf(
                ChordSymbol.UNKNOWN_CHORD_ID to 0.90,
                ChordSymbol.NO_CHORD_ID to 0.01,
                cId to 0.04,
            ),
        )
        val nonHarmonicCnn = cnnProbs(noChord = 0.60f, cMajTriad = 0.15f)
        val fusedNonHarmonic = ChordAnalyzer.fuseChunkBtcAndCnn(nonHarmonicBtc, nonHarmonicCnn, frameCount = 1)
        assertTrue(fusedNonHarmonic[ChordSymbol.UNKNOWN_CHORD_ID] == Float.NEGATIVE_INFINITY)
        assertTrue(fusedNonHarmonic[ChordSymbol.NO_CHORD_ID] > fusedNonHarmonic[cId])

        // 2) 프레임마다 BTC가 X와 N 사이를 교차해도 3프레임 이동평균·디코딩에서 NO_CHORD 유지(NaN 없음)
        val frames = 6
        val alternatingBtc = FloatArray(frames * ChordAnalyzer.NUM_CLASSES)
        val alternatingCnn = FloatArray(frames * ChordAnalyzer.CNN_OUT_DIM)
        val bassSeq = FloatArray(frames * ChordAnalyzer.CNN_BASS_CLASSES) { 0.01f }
        for (f in 0 until frames) {
            val frameBtc = if (f % 2 == 0) {
                btcLogitsFromProbs(mapOf(ChordSymbol.UNKNOWN_CHORD_ID to 0.90, ChordSymbol.NO_CHORD_ID to 0.001, cId to 0.08))
            } else {
                btcLogitsFromProbs(mapOf(ChordSymbol.UNKNOWN_CHORD_ID to 0.001, ChordSymbol.NO_CHORD_ID to 0.90, cId to 0.08))
            }
            val frameCnn = cnnProbs(noChord = 0.70f, cMajTriad = 0.20f)
            frameBtc.copyInto(alternatingBtc, f * ChordAnalyzer.NUM_CLASSES)
            frameCnn.copyInto(alternatingCnn, f * ChordAnalyzer.CNN_OUT_DIM)
            bassSeq[f * ChordAnalyzer.CNN_BASS_CLASSES] = 0.85f
        }
        val fusedAlternating = ChordAnalyzer.fuseChunkBtcAndCnn(alternatingBtc, alternatingCnn, frameCount = frames)
        val segs = ChordAnalyzer.decodeEnsembleSegments(
            fusedAlternating,
            bassSeq,
            frames,
            frames * ChordAnalyzer.HOP_44K,
        )
        assertEquals(listOf(ChordSymbol.NO_CHORD_ID), segs.map { it.chordId })

        // 3) 파워코드 등 애매한 화음에서 BTC가 X=0.60, C=0.30, N=0.01이어도 CNN이 C=0.80, N=0.02로 확신하면 C 채택
        val ambiguousBtc = btcLogitsFromProbs(
            mapOf(
                ChordSymbol.UNKNOWN_CHORD_ID to 0.60,
                ChordSymbol.NO_CHORD_ID to 0.01,
                cId to 0.30,
            ),
        )
        val confidentCnn = cnnProbs(noChord = 0.02f, cMajTriad = 0.80f)
        val fusedConfident = ChordAnalyzer.fuseChunkBtcAndCnn(ambiguousBtc, confidentCnn, frameCount = 1)
        assertTrue(fusedConfident[cId] > fusedConfident[ChordSymbol.NO_CHORD_ID])
    }
}
