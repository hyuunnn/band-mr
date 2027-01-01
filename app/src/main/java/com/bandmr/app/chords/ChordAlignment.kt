package com.bandmr.app.chords

import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import kotlin.math.roundToLong

/** 마디 안의 한 박(또는 시간 칸) 슬롯. */
data class ChordBeatSlot(
    val beatInBar: Int,
    val startFrame: Long,
    val endFrame: Long,
    val chordId: Int,
    /**
     * 같은 마디 안에서 직전 박과 같은 코드가 이어지는지(마디 첫 박은 항상 false).
     * 악보에서는 코드 이름을 한 번만 쓰고 이어지는 박 수만큼 칸을 합쳐 표시한다.
     */
    val continuation: Boolean,
)

/** 악보 그리드의 한 마디. */
data class ChordMeasure(
    val index: Int,
    val startFrame: Long,
    val endFrame: Long,
    val slots: List<ChordBeatSlot>,
)

/** 현재 들리는 위치([audibleFrame]) 기준 실시간 코드 표시 스냅샷. */
data class LiveChordSnapshot(
    val measureIndex: Int,
    val slotIndex: Int,
    val currentChordId: Int,
    val nextChordId: Int?,
    /** 다음 코드 전환까지 남은 박 수(또는 슬롯 수). 전환 예정이 없으면 null. */
    val beatsUntilNext: Int?,
)

/**
 * 분석된 [ChordSegment] 목록을 [BeatGrid](또는 시간 기반 폴백 격자)에 정렬해
 * 마디별 코드 악보와 실시간 하이라이트 스냅샷을 계산한다.
 */
object ChordAlignment {

    /** 메타데이터·WAV 길이 반올림 오차 여유(10초). 손상된 세그먼트 끝값이 곡 길이를 폭주시키지 않게 제한한다. */
    private const val DURATION_SLACK_FRAMES = 10L * PIPELINE_SAMPLE_RATE
    /** 44.1 kHz 스테레오 PCM16 WAV 한계를 감안한 정렬 타임라인 상한(8시간). */
    private const val MAX_EFFECTIVE_FRAMES = 8L * 3600L * PIPELINE_SAMPLE_RATE

    /**
     * [grid]가 있으면 분석/수동 박·마디 경계에 맞춰 정렬하고,
     * [grid]가 null이면(BPM 미분석) 120 BPM 기준 4박(2초 마디, 0.5초 슬롯) 시간 격자로 나눈다.
     */
    internal fun buildMeasures(
        segments: List<ChordSegment>,
        totalFrames: Long,
        grid: BeatGrid?,
    ): List<ChordMeasure> {
        if (segments.isEmpty()) return emptyList()
        val maxSegEnd = segments.maxOf { it.endFrame }
        val effectiveTotal = when {
            totalFrames > 0L -> {
                val clampedSong = totalFrames.coerceAtMost(MAX_EFFECTIVE_FRAMES)
                val upperBound = (clampedSong + DURATION_SLACK_FRAMES).coerceAtMost(MAX_EFFECTIVE_FRAMES)
                maxOf(clampedSong, maxSegEnd).coerceAtMost(upperBound)
            }
            else -> maxSegEnd.coerceAtMost(MAX_EFFECTIVE_FRAMES)
        }
        if (effectiveTotal <= 0L) return emptyList()

        val rawBounds = grid?.beatTimeline(effectiveTotal) ?: fallbackTimeline(effectiveTotal)
        if (rawBounds.isEmpty()) return emptyList()
        val beatBounds = absorbGhostEdgeSlots(rawBounds)

        val measures = ArrayList<ChordMeasure>()
        var currentMeasureSlots = ArrayList<ChordBeatSlot>()
        var measureIndex = 0
        var prevChordId = -1

        for (slot in beatBounds) {
            if (slot.beatInBar == 0 && currentMeasureSlots.isNotEmpty()) {
                measures.add(
                    ChordMeasure(
                        index = measureIndex++,
                        startFrame = currentMeasureSlots.first().startFrame,
                        endFrame = currentMeasureSlots.last().endFrame,
                        slots = currentMeasureSlots,
                    ),
                )
                currentMeasureSlots = ArrayList()
            }
            val chordId = dominantChord(segments, slot.startFrame, slot.endFrame)
            // 마디 첫 박에서는 이전 마디와 같은 코드여도 코드 이름을 다시 표시해 가독성을 높인다.
            val continuation = slot.beatInBar > 0 && chordId == prevChordId
            currentMeasureSlots.add(
                ChordBeatSlot(
                    beatInBar = slot.beatInBar,
                    startFrame = slot.startFrame,
                    endFrame = slot.endFrame,
                    chordId = chordId,
                    continuation = continuation,
                ),
            )
            prevChordId = chordId
        }
        if (currentMeasureSlots.isNotEmpty()) {
            measures.add(
                ChordMeasure(
                    index = measureIndex,
                    startFrame = currentMeasureSlots.first().startFrame,
                    endFrame = currentMeasureSlots.last().endFrame,
                    slots = currentMeasureSlots,
                ),
            )
        }
        return measures
    }

    /**
     * 현재 들리는 프레임([frame])이 속한 `(measureIndex, slotIndex)`를 힙 할당 없이 64비트로 패킹해 반환한다.
     * 비어 있으면 `-1L`.
     */
    internal fun locateSlotPacked(measures: List<ChordMeasure>, frame: Long): Long {
        if (measures.isEmpty()) return -1L
        val mIdx = findMeasureIndex(measures, frame)
        val slots = measures[mIdx].slots
        if (slots.isEmpty()) return -1L
        val sIdx = findSlotIndex(slots, frame)
        return (mIdx.toLong() shl 32) or (sIdx.toLong() and 0xFFFF_FFFFL)
    }

    /** 패킹된 슬롯 위치에 대해 현재 코드·다음 코드 전환 예고 스냅샷을 계산한다(박이 바뀔 때만 호출). */
    internal fun snapshotForSlot(
        measures: List<ChordMeasure>,
        measureIndex: Int,
        slotIndex: Int,
    ): LiveChordSnapshot? {
        val measure = measures.getOrNull(measureIndex) ?: return null
        val slot = measure.slots.getOrNull(slotIndex) ?: return null

        // 앞으로 다른 코드가 처음 등장하는 슬롯을 찾아 다음 코드와 남은 박 수를 계산한다.
        var nextChordId: Int? = null
        var beatsUntil = 0
        var found = false
        outer@ for (mi in measureIndex until measures.size) {
            val mSlots = measures[mi].slots
            val startSi = if (mi == measureIndex) slotIndex + 1 else 0
            for (si in startSi until mSlots.size) {
                beatsUntil++
                val cid = mSlots[si].chordId
                if (cid != slot.chordId) {
                    nextChordId = cid
                    found = true
                    break@outer
                }
            }
        }
        return LiveChordSnapshot(
            measureIndex = measureIndex,
            slotIndex = slotIndex,
            currentChordId = slot.chordId,
            nextChordId = if (found) nextChordId else null,
            beatsUntilNext = if (found) beatsUntil else null,
        )
    }

    /** 구간 `[start, end)`에서 가장 긴 시간 비중을 차지하는 코드 ID를 고른다. */
    internal fun dominantChord(segments: List<ChordSegment>, start: Long, end: Long): Int {
        if (segments.isEmpty() || end <= start) return ChordSymbol.NO_CHORD_ID
        // start 이전 마지막 세그먼트 근처로 이진 탐색
        var lo = 0
        var hi = segments.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (segments[mid].endFrame <= start) lo = mid + 1 else hi = mid
        }
        val durations = LinkedHashMap<Int, Long>(4)
        var i = lo
        while (i < segments.size && segments[i].startFrame < end) {
            val seg = segments[i]
            val overlapStart = maxOf(start, seg.startFrame)
            val overlapEnd = minOf(end, seg.endFrame)
            if (overlapEnd > overlapStart) {
                durations[seg.chordId] = (durations[seg.chordId] ?: 0L) + (overlapEnd - overlapStart)
            }
            i++
        }
        return durations.maxByOrNull { it.value }?.key ?: ChordSymbol.NO_CHORD_ID
    }

    private fun findMeasureIndex(measures: List<ChordMeasure>, frame: Long): Int {
        if (frame <= measures.first().startFrame) return 0
        if (frame >= measures.last().endFrame) return measures.lastIndex
        var lo = 0
        var hi = measures.lastIndex
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (measures[mid].startFrame <= frame) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun findSlotIndex(slots: List<ChordBeatSlot>, frame: Long): Int {
        if (frame <= slots.first().startFrame) return 0
        if (frame >= slots.last().endFrame) return slots.lastIndex
        var lo = 0
        var hi = slots.lastIndex
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (slots[mid].startFrame <= frame) lo = mid else hi = mid - 1
        }
        return lo
    }

    private const val MAX_GHOST_EDGE_FRAMES = PIPELINE_SAMPLE_RATE * 80L / 1000L // 80ms

    /**
     * MP3/AAC 초반 프라이밍 무음(20~60ms)이나 곡 끝 반올림 자투리로 생기는 극단적으로 짧은
     * 1슬롯 유령 마디/파편을 인접 슬롯에 흡수해 마디 번호·그리드 정렬 밀림을 방지한다.
     * 실제 반박 픽업(예: 120 BPM 250ms)이나 다중 슬롯 인트로는 그대로 보존한다.
     */
    private fun absorbGhostEdgeSlots(raw: List<BeatGrid.BeatSlot>): List<BeatGrid.BeatSlot> {
        if (raw.size < 2) return raw
        val slots = ArrayList(raw)
        val firstDur = slots[0].endFrame - slots[0].startFrame
        val secondDur = slots[1].endFrame - slots[1].startFrame
        if (firstDur < minOf(MAX_GHOST_EDGE_FRAMES, secondDur / 4)) {
            slots[1] = slots[1].copy(startFrame = slots[0].startFrame)
            slots.removeAt(0)
        }
        if (slots.size >= 2) {
            val last = slots.last()
            val prev = slots[slots.lastIndex - 1]
            val lastDur = last.endFrame - last.startFrame
            val prevDur = prev.endFrame - prev.startFrame
            if (lastDur < minOf(MAX_GHOST_EDGE_FRAMES, prevDur / 4)) {
                slots[slots.lastIndex - 1] = prev.copy(endFrame = last.endFrame)
                slots.removeAt(slots.lastIndex)
            }
        }
        return slots
    }

    private fun fallbackTimeline(totalFrames: Long): List<BeatGrid.BeatSlot> {
        val beatFrames = (0.5 * PIPELINE_SAMPLE_RATE).roundToLong() // 120 BPM (0.5s/beat, 2.0s/bar)
        val out = ArrayList<BeatGrid.BeatSlot>()
        var idx = 0
        var pos = 0L
        while (pos < totalFrames) {
            val end = minOf(pos + beatFrames, totalFrames)
            out.add(BeatGrid.BeatSlot(beatInBar = idx % 4, startFrame = pos, endFrame = end))
            pos = end
            idx++
        }
        return out
    }
}
