package com.bandmr.app.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** 박 위치와 클릭은 재생·분석 공통 44.1 kHz 원곡 프레임 좌표를 사용한다. */
internal class BeatGrid private constructor(
    private val detected: LongArray?,
    val anchorFrame: Long,
    val bpm: Double,
) {
    private val period = (60 * PIPELINE_SAMPLE_RATE / bpm).roundToLong()

    fun countIn(target: Long, beats: Int): CountIn {
        val ticks = detected
        val nextIndex = ticks?.lowerBound(target) ?: 0
        val next = ticks?.getOrNull(nextIndex)
        val periodNearTarget = if (ticks != null && next != null) {
            val i = nextIndex.coerceAtMost(ticks.lastIndex - 1)
            ticks[i + 1] - ticks[i]
        } else period
        // 튀는 추정값 하나가 도입부 전체를 늦추지 않도록 곡 템포 근처의 간격만 사용한다.
        val step = periodNearTarget.takeIf { it in period / 2..period * 2 } ?: period
        val gap = Math.floorMod((next ?: anchorFrame) - target, step)
        return CountIn(target + gap - beats * step, target, step, beats)
    }

    fun mixClicks(pcm: ShortArray, start: Long, frames: Int, volume: Int) {
        val ticks = detected
        val earliest = start - clickSamples.size + 1
        val end = start + frames
        if (ticks == null) {
            var tick = earliest + Math.floorMod(anchorFrame - earliest, period)
            while (tick < end) {
                mixClick(pcm, start, end, tick, volume)
                tick += period
            }
        } else {
            var i = ticks.lowerBound(earliest)
            while (i < ticks.size && ticks[i] < end) {
                mixClick(pcm, start, end, ticks[i], volume)
                i++
            }
        }
    }

    /** 분석된 타격의 시간 간격을 대표 BPM의 한 박 길이로 환산한다. */
    fun scrollBeats(frame: Long): List<ScrollBeat>? {
        val ticks = detected ?: return null
        val visibleStart = frame - (period * SCROLL_BEATS_BEHIND).toLong()
        var index = ticks.lowerBound(visibleStart)
        return buildList {
            while (index < ticks.size) {
                val distance = (ticks[index] - frame).toFloat() / period
                if (distance >= SCROLL_BEATS_AHEAD) break
                add(ScrollBeat(distance, firstInBar = index % BAR_BEATS == 0))
                index++
            }
        }
    }

    fun phase(frame: Long): BeatPhase {
        val ticks = detected
        if (ticks == null) {
            val rel = frame - anchorFrame
            val beatNum = Math.floorDiv(rel, period)
            val offset = Math.floorMod(rel, period)
            return BeatPhase(
                swing = swingBetween(frame, anchorFrame, period),
                beatInBar = Math.floorMod(beatNum, BAR_BEATS.toLong()).toInt(),
                beatProgress = (offset.toDouble() / period).toFloat().coerceIn(0f, 1f),
            )
        }
        val match = ticks.binarySearch(frame)
        // 타격 프레임이 현재 박의 시작이 되도록 그다음 박을 찾는다.
        val next = if (match >= 0) match + 1 else -match - 1
        if (next == 0) {
            val rel = frame - ticks.first()
            val beatNum = Math.floorDiv(rel, period)
            val offset = Math.floorMod(rel, period)
            return BeatPhase(
                swing = swingBetween(frame, ticks.first(), period),
                beatInBar = Math.floorMod(beatNum, BAR_BEATS.toLong()).toInt(),
                beatProgress = (offset.toDouble() / period).toFloat().coerceIn(0f, 1f),
            )
        }
        if (next == ticks.size) {
            val rel = frame - ticks.last()
            val extra = Math.floorDiv(rel, period)
            val offset = Math.floorMod(rel, period)
            val rawSwing = swingBetween(frame, ticks.last(), period)
            return BeatPhase(
                swing = if (ticks.lastIndex % 2 == 0) rawSwing else -rawSwing,
                beatInBar = Math.floorMod(ticks.lastIndex.toLong() + extra, BAR_BEATS.toLong()).toInt(),
                beatProgress = (offset.toDouble() / period).toFloat().coerceIn(0f, 1f),
            )
        }
        val left = next - 1
        val span = (ticks[next] - ticks[left]).coerceAtLeast(1L)
        val rawSwing = swingBetween(frame, ticks[left], span)
        return BeatPhase(
            swing = if (left % 2 == 0) rawSwing else -rawSwing,
            beatInBar = left % BAR_BEATS,
            beatProgress = ((frame - ticks[left]).toDouble() / span).toFloat().coerceIn(0f, 1f),
        )
    }

    companion object {
        const val DEFAULT_BPM = 120.0
        const val BAR_BEATS = 4
        const val SCROLL_BEATS_AHEAD = 3.4f
        const val SCROLL_BEATS_BEHIND = 0.45f
        val bpmRange = 30.0..300.0

        fun manual(bpm: Double, anchorFrame: Long): BeatGrid {
            val safeBpm = if (bpm.isFinite()) bpm.coerceIn(bpmRange) else DEFAULT_BPM
            return BeatGrid(null, anchorFrame, safeBpm)
        }

        fun fromPositions(positions: ByteArray): BeatGrid? {
            if (positions.size < Long.SIZE_BYTES * 3 || positions.size % Long.SIZE_BYTES != 0) return null
            val buffer = ByteBuffer.wrap(positions).order(ByteOrder.LITTLE_ENDIAN)
            val beats = LongArray(positions.size / Long.SIZE_BYTES) { buffer.long }
            val intervals = LongArray(beats.lastIndex) { beats[it + 1] - beats[it] }
            if (beats[0] < 0 || intervals.any { it <= 0 }) return null
            intervals.sort()
            val median = intervals[intervals.size / 2]
            // 50fps 격자 양자화 오차를 줄이기 위해 중앙값 ±10% 구간 평균으로 대표 BPM을 구하고 반올림한다.
            val lo = median * 9 / 10
            val hi = median * 11 / 10
            var sum = 0.0
            var count = 0
            for (interval in intervals) {
                if (interval in lo..hi) {
                    sum += interval
                    count++
                }
            }
            val representative = if (count > 0) sum / count else median.toDouble()
            val rawBpm = 60.0 * PIPELINE_SAMPLE_RATE / representative
            if (!rawBpm.isFinite() || rawBpm < bpmRange.start - 0.5 || rawBpm > bpmRange.endInclusive + 0.5) return null
            val bpm = rawBpm.roundToInt().toDouble().coerceIn(bpmRange)
            return BeatGrid(beats, beats[0], bpm)
        }

        fun encodePositions(beats: LongArray): ByteArray =
            ByteBuffer.allocate(beats.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .apply { beats.forEach { putLong(it) } }.array()
    }
}

internal data class BeatPhase(
    val swing: Float,
    val beatInBar: Int,
    val beatProgress: Float,
)

internal data class MetronomeSettings(
    val grid: BeatGrid,
    val clickEnabled: Boolean,
    val countInBeats: Int,
    val volume: Int,
) {
    companion object {
        const val MAX_COUNT_IN_BEATS = 16
    }
}

internal data class CountIn(
    val firstFrame: Long,
    val endFrame: Long,
    private val period: Long,
    private val beats: Int,
) {
    fun render(pcm: ShortArray, start: Long, frames: Int, volume: Int) {
        pcm.fill(0, toIndex = frames * 2)
        val end = start + frames
        var tick = start - clickSamples.size + 1
        tick = (tick + Math.floorMod(firstFrame - tick, period)).coerceAtLeast(firstFrame)
        while (tick < end) {
            mixClick(pcm, start, end, tick, volume)
            tick += period
        }
    }

    fun phase(frame: Long): BeatPhase {
        val rel = (frame - firstFrame).coerceAtLeast(0L)
        val beatNum = rel / period
        val offset = rel % period
        return BeatPhase(
            swing = swingBetween(frame, firstFrame, period),
            beatInBar = (beatNum % BeatGrid.BAR_BEATS).toInt(),
            beatProgress = (offset.toDouble() / period).toFloat().coerceIn(0f, 1f),
        )
    }

    fun beatNumber(frame: Long): Int = ((frame - firstFrame) / period + 1).toInt().coerceIn(1, beats)
}

private fun LongArray.lowerBound(frame: Long): Int =
    binarySearch(frame).let { if (it >= 0) it else -it - 1 }

private fun swingBetween(frame: Long, anchor: Long, period: Long): Float =
    -cos(PI * ((frame - anchor).toDouble() / period)).toFloat()

// 중심에 배치한 짧은 합성 클릭. 양 끝을 감쇠해 청크 경계와 관계없이 같은 PCM을 믹스한다.
private val clickSamples = IntArray(PIPELINE_SAMPLE_RATE / 65) { i ->
    val phase = i.toDouble() / (PIPELINE_SAMPLE_RATE / 65 - 1)
    val envelope = sin(PI * phase) * (1.0 - phase)
    (12_000 * envelope * sin(2 * PI * 1_750 * i / PIPELINE_SAMPLE_RATE)).roundToInt()
}

private fun mixClick(pcm: ShortArray, start: Long, end: Long, tick: Long, volume: Int) {
    val from = maxOf(start, tick)
    val to = minOf(end, tick + clickSamples.size)
    for (frame in from until to) {
        val sample = clickSamples[(frame - tick).toInt()] * volume / 100
        val i = ((frame - start) * 2).toInt()
        pcm[i] = (pcm[i] + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        pcm[i + 1] = (pcm[i + 1] + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
