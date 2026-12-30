package com.bandmr.app.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** 박 위치와 클릭은 재생·분석 공통 44.1 kHz 원곡 프레임 좌표를 사용한다. */
internal class BeatGrid private constructor(
    private val detected: LongArray?,
    /** 분석된 박마다의 마디 안 위치. 다운비트가 없으면 첫 박부터 [barBeats]박씩 센다. */
    private val barPositions: IntArray?,
    val barBeats: Int,
    val anchorFrame: Long,
    val bpm: Double,
) {
    private val period = (60 * PIPELINE_SAMPLE_RATE / bpm).roundToLong()

    /** 첫 분석 박 앞을 이어 셀 간격. 카운트인과 같은 값을 써야 카운트인이 끝날 때 표시가 튀지 않는다. */
    private val leadInPeriod = detected?.let { localPeriod(it, 0) } ?: period

    private fun barPosition(index: Int): Int = barPositions?.get(index) ?: index % barBeats

    fun countIn(target: Long, beats: Int): CountIn {
        val ticks = detected
        val nextIndex = ticks?.lowerBound(target) ?: 0
        val next = ticks?.getOrNull(nextIndex)
        val step = if (ticks != null && next != null) localPeriod(ticks, nextIndex) else period
        val reference = next ?: ticks?.last() ?: anchorFrame
        val referenceIndex = if (next != null) nextIndex else ticks?.lastIndex ?: 0
        var gap = Math.floorMod(reference - target, step)
        // 박 바로 뒤에서 시작하면 그 박에 맞춰 들어온 것으로 보고 한 박 앞에서 센다. 그 박까지 세면
        // 마지막 클릭이 곡 시작에 걸려 잘리고, 키를 바꿔 클릭을 늦춘 때에는 통째로 빠진다.
        if (step - gap <= countInSnapFrames) gap -= step
        // 카운트인이 끝나고 처음 닿는 박의 마디 위치에서 거꾸로 세어, 표시가 본곡으로 그대로 이어지게 한다.
        val landingOffset = (target + gap - reference) / step
        val landing = barPosition(referenceIndex) + landingOffset
        val firstInBar = Math.floorMod(landing - beats, barBeats.toLong()).toInt()
        // 진자 방향도 곡의 박 번호에서 거꾸로 센다. 카운트인 첫 클릭부터 따로 세면 본곡으로 넘어갈 때 진자가 반대편으로 튄다.
        val firstOdd = Math.floorMod(referenceIndex + landingOffset - beats, 2L) != 0L
        return CountIn(target + gap - beats * step, target, step, beats, barBeats, firstInBar, firstOdd)
    }

    /** target 주변 정상 박 간격 최대 4개를 평균해 50fps 양자화 오차 누적을 줄이고 이상치 간격을 걸러낸다. */
    private fun localPeriod(ticks: LongArray, around: Int): Long {
        val lo = (period * LOCAL_PERIOD_MIN_RATIO).toLong()
        val hi = (period * LOCAL_PERIOD_MAX_RATIO).toLong()
        val center = around.coerceIn(0, ticks.lastIndex - 1)
        val from = (center - 1).coerceAtLeast(0)
        val to = (from + 3).coerceAtMost(ticks.lastIndex - 1)
        var sum = 0L
        var count = 0
        for (i in from..to) {
            val dt = ticks[i + 1] - ticks[i]
            if (dt in lo..hi) {
                sum += dt
                count++
            }
        }
        return if (count > 0) (sum.toDouble() / count).roundToLong() else period
    }

    fun mixClicks(pcm: ShortArray, start: Long, frames: Int, volume: Int, subdivision: Int = DEFAULT_SUBDIVISION) {
        if (frames <= 0 || volume <= 0) return
        val div = normalizeSubdivision(subdivision)
        val ticks = detected
        val earliest = start - clickSamples.size + 1
        val end = start + frames
        if (ticks == null) {
            var beat = anchorFrame + Math.floorDiv(earliest - anchorFrame, period) * period
            while (beat < end) {
                mixClick(pcm, start, end, beat, volume, clickSamples)
                if (div > 1) {
                    mixSubBeatClicks(pcm, start, end, beat, period, div, volume)
                }
                beat += period
            }
        } else {
            val maxSubdivideSpan = (period * SUBDIVISION_MAX_SPAN_RATIO).toLong()
            val minSubdivideSpan = clickSamples.size.toLong() * div
            var i = (ticks.lowerBound(earliest) - 1).coerceAtLeast(0)
            while (i < ticks.size && ticks[i] < end) {
                val beat = ticks[i]
                mixClick(pcm, start, end, beat, volume, clickSamples)
                if (div > 1 && i + 1 < ticks.size) {
                    val span = ticks[i + 1] - beat
                    if (span in minSubdivideSpan..maxSubdivideSpan) {
                        mixSubBeatClicks(pcm, start, end, beat, span, div, volume)
                    }
                }
                i++
            }
        }
    }

    private fun mixSubBeatClicks(
        pcm: ShortArray,
        start: Long,
        end: Long,
        beatStart: Long,
        span: Long,
        div: Int,
        volume: Int,
    ) {
        for (step in 1 until div) {
            val subTick = beatStart + (span.toDouble() * step / div).roundToLong()
            if (subTick >= end) break
            mixClick(pcm, start, end, subTick, volume, subBeatClickSamples)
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
                add(ScrollBeat(distance, firstInBar = barPosition(index) == 0))
                index++
            }
        }
    }

    data class BeatSlot(val beatInBar: Int, val startFrame: Long, val endFrame: Long)

    /**
     * 곡 전체(`[0, totalFrames)`)를 박·마디 경계 슬롯 목록으로 펼친다(코드 악보 정렬용).
     * 분석 박 앞/뒤 구간도 [phase]와 같은 간격([leadInPeriod], [period])으로 이어 나간다.
     */
    fun beatTimeline(totalFrames: Long): List<BeatSlot> {
        if (totalFrames <= 0L) return emptyList()
        val ticks = detected
        if (ticks == null) {
            val step = period.coerceAtLeast(1L)
            val firstBeatIdx = Math.floorDiv(-anchorFrame, step)
            val out = ArrayList<BeatSlot>()
            var beatIdx = firstBeatIdx
            while (true) {
                val start = (anchorFrame + beatIdx * step).coerceAtLeast(0L)
                val end = minOf(anchorFrame + (beatIdx + 1) * step, totalFrames)
                if (start >= totalFrames) break
                if (end > start) {
                    val inBar = Math.floorMod(beatIdx, barBeats.toLong()).toInt()
                    out.add(BeatSlot(inBar, start, end))
                }
                beatIdx++
            }
            return out
        }

        val out = ArrayList<BeatSlot>(ticks.size + 8)
        // 첫 분석 박 앞의 인트로 구간
        val firstTick = ticks.first()
        if (firstTick > 0L) {
            val step = leadInPeriod.coerceAtLeast(1L)
            val firstInBar = barPosition(0)
            val leadCount = ((firstTick + step - 1) / step).toInt()
            for (k in leadCount downTo 1) {
                val start = (firstTick - k * step).coerceAtLeast(0L)
                val end = minOf(firstTick - (k - 1) * step, totalFrames)
                if (end > start) {
                    val inBar = Math.floorMod(firstInBar - k, barBeats)
                    out.add(BeatSlot(inBar, start, end))
                }
            }
        }
        // 분석된 박 구간
        for (i in ticks.indices) {
            val start = ticks[i]
            if (start >= totalFrames) break
            val next = if (i + 1 < ticks.size) ticks[i + 1] else minOf(start + period, totalFrames)
            val end = minOf(next, totalFrames)
            if (end > start) {
                out.add(BeatSlot(barPosition(i), start, end))
            }
        }
        // 마지막 분석 박 뒤의 아웃트로 구간
        var tailStart = ticks.last() + period
        var tailOffset = 1L
        val lastInBar = barPosition(ticks.lastIndex)
        while (tailStart < totalFrames) {
            val end = minOf(tailStart + period, totalFrames)
            if (end > tailStart) {
                val inBar = Math.floorMod(lastInBar + tailOffset, barBeats.toLong()).toInt()
                out.add(BeatSlot(inBar, tailStart, end))
            }
            tailStart = end
            tailOffset++
        }
        return out
    }

    fun phase(frame: Long): BeatPhase {
        val ticks = detected ?: return steadyPhase(frame, anchorFrame, 0)
        val match = ticks.binarySearch(frame)
        // 타격 프레임이 현재 박의 시작이 되도록 그다음 박을 찾는다.
        val next = if (match >= 0) match + 1 else -match - 1
        if (next == 0) return steadyPhase(frame, ticks.first(), 0, leadInPeriod)
        if (next == ticks.size) return steadyPhase(frame, ticks.last(), ticks.lastIndex)
        val left = next - 1
        val span = (ticks[next] - ticks[left]).coerceAtLeast(1L)
        return BeatPhase(
            beatInBar = barPosition(left),
            beatProgress = ((frame - ticks[left]).toDouble() / span).toFloat().coerceIn(0f, 1f),
            oddBeat = left % 2 != 0,
        )
    }

    private fun steadyPhase(frame: Long, anchor: Long, anchorIndex: Int, step: Long = period): BeatPhase {
        val rel = frame - anchor
        val beats = Math.floorDiv(rel, step)
        return BeatPhase(
            beatInBar = Math.floorMod(barPosition(anchorIndex) + beats, barBeats.toLong()).toInt(),
            beatProgress = (Math.floorMod(rel, step).toDouble() / step).toFloat().coerceIn(0f, 1f),
            oddBeat = Math.floorMod(anchorIndex + beats, 2L) != 0L,
        )
    }

    companion object {
        const val DEFAULT_BPM = 120.0
        const val BAR_BEATS = 4
        const val DEFAULT_SUBDIVISION = 1
        const val SCROLL_BEATS_AHEAD = 3.4f
        const val SCROLL_BEATS_BEHIND = 0.45f
        val bpmRange = 30.0..300.0
        private val barBeatRange = 2..12
        private val countInSnapFrames = PitchShifter.LATENCY_FRAMES + clickSamples.size
        private const val SUB_BEAT_MIN_RATIO = 0.65
        // 이웃한 두 간격의 합이 대표 간격의 ±15% 안이면 한 박이 둘로 쪼개진 것으로 본다.
        private const val SPLIT_PAIR_TOLERANCE = 0.15
        // 짧은 간격이 이만큼(4/4 한 마디) 이어져야 실제로 빠른 구간으로 본다. 그보다 짧은 묶음은 군더더기 피크다.
        private const val FAST_RUN_MIN_BEATS = 4.0
        // 정리 뒤에 남는 이보다 긴 짧은 간격은 실제로 빠른 구간이므로 카운트인이 따라간다.
        private const val LOCAL_PERIOD_MIN_RATIO = (1 + SPLIT_PAIR_TOLERANCE) / 2
        private const val LOCAL_PERIOD_MAX_RATIO = 1.45
        // 브레이크·무음 등으로 박 간격이 대표 간격의 이 비율을 넘으면 서브비트 등분을 생략한다.
        private const val SUBDIVISION_MAX_SPAN_RATIO = LOCAL_PERIOD_MAX_RATIO
        private const val DP_SMOOTH_MAX_RATIO = 1.35
        private const val DP_PHASE_MAX_RATIO = 3.5

        fun normalizeSubdivision(value: Int): Int = if (value in 1..4) value else DEFAULT_SUBDIVISION

        fun manual(bpm: Double, anchorFrame: Long): BeatGrid {
            val safeBpm = if (bpm.isFinite()) bpm.coerceIn(bpmRange) else DEFAULT_BPM
            return BeatGrid(null, null, BAR_BEATS, anchorFrame, safeBpm)
        }

        /**
         * 분석 직후 피크 로짓·다운비트를 함께 써서 30초 청크 2배속 옥타브 플립이나 중복 피크를 정리한다.
         * 입력이 유효하지 않으면 그대로 돌려준다(유효성 거부는 [fromPositions]가 담당).
         */
        fun cleanDetectedBeats(
            rawBeats: LongArray,
            downbeats: LongArray? = null,
            logits: FloatArray? = null,
        ): LongArray {
            val representative = representativeInterval(rawBeats) ?: return rawBeats
            return pruneSubBeats(rawBeats, representative, downbeats, logits)
        }

        /** [downbeats]는 [positions]에 든 박 가운데 마디 첫 박의 위치다. 없으면 첫 박을 마디의 시작으로 본다. */
        fun fromPositions(positions: ByteArray, downbeats: ByteArray? = null): BeatGrid? {
            val rawBeats = decodePositions(positions) ?: return null
            val initialRepresentative = representativeInterval(rawBeats) ?: return null
            val rawDownbeats = downbeats?.let(::decodePositions)
            val beats = pruneSubBeats(rawBeats, initialRepresentative, rawDownbeats, logits = null)
            val representative = if (beats === rawBeats) initialRepresentative
            else representativeInterval(beats) ?: return null
            val rawBpm = 60.0 * PIPELINE_SAMPLE_RATE / representative
            if (!rawBpm.isFinite() || rawBpm < bpmRange.start - 0.5 || rawBpm > bpmRange.endInclusive + 0.5) return null
            val bpm = rawBpm.roundToInt().toDouble().coerceIn(bpmRange)
            val bars = rawDownbeats?.map { beats.binarySearch(it) }?.filter { it >= 0 }
                ?.distinct()?.sorted().orEmpty()
            if (bars.isEmpty()) return BeatGrid(beats, null, BAR_BEATS, beats[0], bpm)
            // 놓치거나 잘못 잡은 다운비트가 섞여도 흔들리지 않도록 가장 흔한 간격을 마디 길이로 쓴다.
            val barBeats = bars.zipWithNext { a, b -> b - a }.filter { it in barBeatRange }
                .groupingBy { it }.eachCount().entries.maxWithOrNull(compareBy({ it.value }, { -it.key }))?.key ?: BAR_BEATS
            var bar = 0
            val barPositions = IntArray(beats.size) { index ->
                while (bar < bars.lastIndex && bars[bar + 1] <= index) bar++
                Math.floorMod(index - bars[bar], barBeats)
            }
            return BeatGrid(beats, barPositions, barBeats, beats[0], bpm)
        }

        /**
         * 유효 박 배열에서 구간 길이 가중 중앙값 ±10% 평균으로 대표 박 간격을 구한다.
         * 2배속 청크가 박 개수를 부풀려도 음악 시간 과반을 차지하는 템포가 대표가 되도록 시간 가중치를 쓴다.
         */
        private fun representativeInterval(beats: LongArray): Double? {
            if (beats.size < 3 || beats[0] < 0) return null
            val intervals = LongArray(beats.lastIndex) { beats[it + 1] - beats[it] }
            if (intervals.any { it <= 0 }) return null
            val median = weightedMedianInterval(intervals)
            // 50fps 격자 양자화 오차를 줄이기 위해 중앙값 ±10% 구간 평균으로 대표 간격을 구한다.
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
            return if (count > 0) sum / count else median.toDouble()
        }

        private fun weightedMedianInterval(intervals: LongArray): Long {
            val maxValid = (60.0 * PIPELINE_SAMPLE_RATE / (bpmRange.start - 0.5)).roundToLong()
            val valid = intervals.filter { it <= maxValid }.sorted()
            val sorted = if (valid.isNotEmpty()) valid else intervals.sorted()
            var total = 0L
            for (dt in sorted) total += dt
            val half = total / 2L
            var acc = 0L
            for (dt in sorted) {
                acc += dt
                if (acc > half) return dt
            }
            return sorted.last()
        }

        /**
         * 대표 간격의 0.65배 미만인 반박 쪼개짐·중복 피크 충돌만 O(N) DP로 해소한다.
         * 정리할 간격이 없으면 원본 배열을 그대로 돌려주며,
         * 정박 위상·다운비트·로짓 강도를 우선해 누락 박 뒤에서도 엇박 고정을 막는다.
         *
         * 짧은 간격 가운데 이웃 간격과 합쳐 한 박이 되거나(2배속 쪼개짐) 홀로 떨어진 것(중복 피크),
         * 한 마디보다 짧게 끝나는 묶음(한 박 안에 여러 번 잡힌 피크)을 정리한다.
         * 셋잇단이나 실제로 빨라진 구간처럼 짧은 간격이 한 마디 넘게 이어지면서 둘을 합쳐도 한 박이 안 되는 곳은 그대로 둔다.
         * 그 구간의 템포가 대표 간격에서 15% 넘게 벗어난 2배속 쪼개짐은 구분하지 못해 남는다.
         */
        private fun pruneSubBeats(
            beats: LongArray,
            periodFrames: Double,
            downbeats: LongArray?,
            logits: FloatArray?,
        ): LongArray {
            if (beats.size < 2) return beats
            val n = beats.size
            val minGap = (periodFrames * SUB_BEAT_MIN_RATIO).toLong()
            val pairRange = periodFrames * (1 - SPLIT_PAIR_TOLERANCE)..periodFrames * (1 + SPLIT_PAIR_TOLERANCE)
            fun short(k: Int) = k in 0 until n - 1 && beats[k + 1] - beats[k] < minGap
            fun pairsToBeat(k: Int) = k >= 0 && k + 2 < n && (beats[k + 2] - beats[k]).toDouble() in pairRange
            val split = BooleanArray(n - 1) { k ->
                short(k) && (pairsToBeat(k - 1) || pairsToBeat(k) || !(short(k - 1) || short(k + 1)))
            }
            var run = 0
            while (run < n - 1) {
                if (!short(run) || split[run]) {
                    run++
                    continue
                }
                var end = run
                while (short(end + 1) && !split[end + 1]) end++
                if (beats[end + 1] - beats[run] < periodFrames * FAST_RUN_MIN_BEATS) split.fill(true, run, end + 1)
                run = end + 1
            }
            if (split.none { it }) return beats

            val downbeatSet = downbeats?.toHashSet()
            val useLogits = logits != null && logits.size == beats.size
            val dp = DoubleArray(n)
            val prev = IntArray(n) { -1 }
            val farLimit = periodFrames * DP_PHASE_MAX_RATIO
            var farPtr = 0
            var bestFarIdx = -1
            var bestFarVal = Double.NEGATIVE_INFINITY

            for (i in 0 until n) {
                val frame = beats[i]
                while (farPtr < i && (frame - beats[farPtr]) > farLimit) {
                    if (dp[farPtr] > bestFarVal) {
                        bestFarVal = dp[farPtr]
                        bestFarIdx = farPtr
                    }
                    farPtr++
                }

                var bestPrev = -1
                var bestScore = 0.0
                if (bestFarIdx != -1) {
                    val cand = bestFarVal - 0.2
                    if (cand > bestScore) {
                        bestScore = cand
                        bestPrev = bestFarIdx
                    }
                }

                for (j in farPtr until i) {
                    val dt = frame - beats[j]
                    if (dt < minGap) break
                    val r = dt / periodFrames
                    val transition = if (r <= DP_SMOOTH_MAX_RATIO) {
                        val err = r - 1.0
                        -0.5 * err * err
                    } else {
                        val phaseErr = r - r.roundToLong()
                        -0.2 - 1.2 * phaseErr * phaseErr
                    }
                    val cand = dp[j] + transition
                    if (cand > bestScore) {
                        bestScore = cand
                        bestPrev = j
                    }
                }
                // 쪼개짐이 아닌 짧은 간격은 감점 없이 그대로 잇는다.
                if (i > 0 && !split[i - 1] && short(i - 1) && dp[i - 1] > bestScore) {
                    bestScore = dp[i - 1]
                    bestPrev = i - 1
                }

                var nodeScore = 1.0
                if (downbeatSet != null && frame in downbeatSet) nodeScore += 3.0
                if (useLogits) {
                    val v = logits[i].toDouble()
                    if (v > 0.0 && v.isFinite()) nodeScore += 0.3 * (v / (1.0 + v))
                }
                dp[i] = bestScore + nodeScore
                prev[i] = bestPrev
            }

            var endIdx = 0
            for (i in 1 until n) {
                if (dp[i] > dp[endIdx]) endIdx = i
            }
            val reversed = ArrayList<Long>(n)
            var cur = endIdx
            while (cur != -1) {
                reversed.add(beats[cur])
                cur = prev[cur]
            }
            return LongArray(reversed.size) { reversed[reversed.lastIndex - it] }
        }

        private fun decodePositions(bytes: ByteArray): LongArray? {
            if (bytes.size % Long.SIZE_BYTES != 0) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return LongArray(bytes.size / Long.SIZE_BYTES) { buffer.long }
        }

        fun encodePositions(beats: LongArray): ByteArray =
            ByteBuffer.allocate(beats.size * Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .apply { beats.forEach { putLong(it) } }.array()
    }
}

internal data class BeatPhase(
    val beatInBar: Int,
    val beatProgress: Float,
    /** 곡에서 이어 센 박 번호의 홀짝. 마디 길이가 홀수여도 진자가 박마다 방향을 바꾸게 한다. */
    val oddBeat: Boolean,
)

internal data class MetronomeSettings(
    val grid: BeatGrid,
    val clickEnabled: Boolean,
    val countInBeats: Int,
    val volume: Int,
    val subdivision: Int = BeatGrid.DEFAULT_SUBDIVISION,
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
    private val barBeats: Int,
    private val firstInBar: Int,
    private val firstOdd: Boolean,
) {
    fun render(pcm: ShortArray, start: Long, frames: Int, volume: Int) {
        pcm.fill(0, toIndex = frames * 2)
        val end = start + frames
        var tick = start - clickSamples.size + 1
        tick = (tick + Math.floorMod(firstFrame - tick, period)).coerceAtLeast(firstFrame)
        val last = firstFrame + (beats - 1) * period
        while (tick < end && tick <= last) {
            mixClick(pcm, start, end, tick, volume)
            tick += period
        }
    }

    fun phase(frame: Long): BeatPhase {
        val rel = (frame - firstFrame).coerceAtLeast(0L)
        val beatNum = rel / period
        val offset = rel % period
        return BeatPhase(
            beatInBar = ((firstInBar + beatNum) % barBeats).toInt(),
            beatProgress = (offset.toDouble() / period).toFloat().coerceIn(0f, 1f),
            oddBeat = (beatNum % 2 != 0L) != firstOdd,
        )
    }

    fun beatNumber(frame: Long): Int = ((frame - firstFrame) / period + 1).toInt().coerceIn(1, beats)
}

private fun LongArray.lowerBound(frame: Long): Int =
    binarySearch(frame).let { if (it >= 0) it else -it - 1 }

// 중심에 배치한 짧은 합성 클릭. 양 끝을 감쇠해 청크 경계와 관계없이 같은 PCM을 믹스한다.
private val clickSamples = IntArray(PIPELINE_SAMPLE_RATE / 65) { i ->
    val phase = i.toDouble() / (PIPELINE_SAMPLE_RATE / 65 - 1)
    val envelope = sin(PI * phase) * (1.0 - phase)
    (12_000 * envelope * sin(2 * PI * 1_750 * i / PIPELINE_SAMPLE_RATE)).roundToInt()
}

// 정박보다 짧고 낮은 톤·음량의 보조 클릭. 정박을 덮지 않으면서 서브비트를 또렷하게 구분한다.
private val subBeatClickSamples = IntArray(PIPELINE_SAMPLE_RATE / 110) { i ->
    val phase = i.toDouble() / (PIPELINE_SAMPLE_RATE / 110 - 1)
    val envelope = sin(PI * phase) * (1.0 - phase)
    (6_200 * envelope * sin(2 * PI * 1_150 * i / PIPELINE_SAMPLE_RATE)).roundToInt()
}

private fun mixClick(
    pcm: ShortArray,
    start: Long,
    end: Long,
    tick: Long,
    volume: Int,
    samples: IntArray = clickSamples,
) {
    val from = maxOf(start, tick)
    val to = minOf(end, tick + samples.size)
    for (frame in from until to) {
        val sample = samples[(frame - tick).toInt()] * volume / 100
        val i = ((frame - start) * 2).toInt()
        pcm[i] = (pcm[i] + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        pcm[i + 1] = (pcm[i + 1] + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
