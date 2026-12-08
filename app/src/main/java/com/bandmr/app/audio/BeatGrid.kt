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

    fun swing(frame: Long): Float {
        val ticks = detected ?: return swingBetween(frame, anchorFrame, period)
        val next = ticks.lowerBound(frame)
        if (next == 0) return swingBetween(frame, ticks.first(), period)
        if (next == ticks.size) {
            val swing = swingBetween(frame, ticks.last(), period)
            return if (ticks.lastIndex % 2 == 0) swing else -swing
        }
        val left = next - 1
        val swing = swingBetween(frame, ticks[left], ticks[next] - ticks[left])
        return if (left % 2 == 0) swing else -swing
    }

    companion object {
        const val DEFAULT_BPM = 120.0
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
            val bpm = 60.0 * PIPELINE_SAMPLE_RATE / intervals[intervals.size / 2]
            return if (bpm in bpmRange) BeatGrid(beats, beats[0], bpm) else null
        }

        fun encodePositions(beats: LongArray): ByteArray =
            ByteBuffer.allocate(beats.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .apply { beats.forEach { putLong(it) } }.array()
    }
}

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

    fun swing(frame: Long): Float = swingBetween(frame, firstFrame, period)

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
