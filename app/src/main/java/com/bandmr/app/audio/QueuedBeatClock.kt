package com.bandmr.app.audio

import kotlin.math.exp
import kotlin.math.roundToLong

internal data class MetronomeVisual(
    /** 마디 안의 현재 박 인덱스(0 until [BeatGrid.barBeats]). */
    val beatInBar: Int,
    /** 현재 박 타격(0f)에서 다음 박 직전(1f)까지의 진행률. */
    val beatProgress: Float,
    val count: Int?,
    /** 분석된 스크롤 노트. 수동 BPM과 카운트인은 고른 간격으로 그린다. */
    val scrollBeats: List<ScrollBeat>? = null,
    val oddBeat: Boolean = beatInBar % 2 != 0,
)

internal data class ScrollBeat(val distance: Float, val firstInBar: Boolean)

/**
 * Maps AudioTrack's consumed frame count back to the song, including queued A–B wraps and count-ins.
 *
 * `playbackHeadPosition`은 믹서 주기마다 오르는 계단식 값이고, 원곡 속도가 아닐 때는
 * 타임스트레처(Sonic)가 프레임을 불규칙한 덩어리로 소비해 스텝 폭과 간격이 크게 흔들린다.
 * 화면 표시는 [displayAt]으로 경과 시간만큼 연속 전진하면서 실제 헤드와의 차이를 완만하게 보정한다.
 */
internal class QueuedBeatClock {
    private data class Span(val outputStart: Long, var outputEnd: Long, val songStart: Long, val countIn: CountIn?)
    internal data class Position(val frame: Long, val countIn: CountIn?)

    private val spans = ArrayDeque<Span>()
    private var head = 0L

    // 표시용 연속 시계 상태. 헤드가 한 번도 오르기 전(!started)에는 외삽하지 않는다.
    private var started = false
    private var smoothHead = 0.0
    private var lastNanos = 0L

    fun record(playbackHead: UInt, submitted: Long, position: Long, frames: Int, countIn: CountIn?) {
        if (frames == 0) return
        advance(playbackHead)
        val last = spans.lastOrNull()
        if (last != null && last.outputEnd == submitted && last.countIn === countIn &&
            last.songStart + submitted - last.outputStart == position
        ) {
            last.outputEnd += frames
        } else {
            spans.addLast(Span(submitted, submitted + frames, position, countIn))
        }
    }

    /** 실제 헤드 위치. 일시정지 처리처럼 정확한 값이 필요한 곳에 쓴다. */
    fun at(playbackHead: UInt): Position? {
        advance(playbackHead)
        val span = spanAt(head) ?: return null
        return Position(span.songStart + head - span.outputStart, span.countIn)
    }

    /**
     * 화면 표시용 위치. 매 호출의 경과 시간 × [framesPerSecond](샘플레이트 × 배속)로 연속 전진하되,
     * 실제 헤드와의 차이는 속도 변화 폭을 제한한 1차 보정으로 완만하게 수렴한다.
     * 외삽 중에는 뒤로 가지 않으며, 큐 끝과 정체 상한을 넘지 않는다.
     * 폴링 공백이 길거나 실제 헤드가 크게 앞서면 즉시 동기화하고, 출력 속도가 없거나 첫 움직임
     * 전이면 실제 헤드 위치([at])를 쓴다. 일시정지 처리처럼 정확한 값이 필요한 곳은 [at]을 쓴다.
     */
    fun displayAt(playbackHead: UInt, nowNanos: Long, framesPerSecond: Double): Position? {
        val real = at(playbackHead) ?: return null
        if (!framesPerSecond.isFinite() || framesPerSecond <= 0.0) {
            started = false
            trimSpans()
            return real
        }
        if (!started) {
            if (head == 0L) return real
            started = true
            smoothHead = head.toDouble()
            lastNanos = nowNanos
            return real
        }
        val dtNanos = (nowNanos - lastNanos).coerceAtLeast(0L)
        if (dtNanos > 0L) lastNanos = nowNanos
        val dtSec = dtNanos / NANOS_PER_SECOND
        val maxHead = (spans.last().outputEnd - 1).toDouble()
        val candidate = if (dtSec > RESYNC_GAP_SEC) {
            maxOf(smoothHead, head.toDouble()).coerceAtMost(maxHead)
        } else {
            val budget = BURST_BUDGET_FRAMES + BURST_BUDGET_SEC * framesPerSecond
            val advance = dtSec * framesPerSecond
            val predicted = smoothHead + advance
            val error = head.toDouble() - predicted
            val next = if (error > budget) {
                head.toDouble()
            } else {
                val pull = error * (1.0 - exp(-dtSec / CORRECTION_TAU_SEC))
                val maxAdjust = advance * MAX_RATE_ADJUST
                predicted + pull.coerceIn(-maxAdjust, maxAdjust)
            }
            val stallCap = minOf(head.toDouble() + budget, maxHead)
            next.coerceIn(smoothHead, maxOf(smoothHead, stallCap))
        }
        val displayFrame = candidate.roundToLong()
        val span = spanAt(displayFrame)
        if (span == null) {
            smoothHead = head.toDouble()
            trimSpans()
            return real
        }
        smoothHead = candidate
        trimSpans()
        return Position(span.songStart + displayFrame - span.outputStart, span.countIn)
    }

    private fun advance(playbackHead: UInt) {
        val delta = playbackHead - head.toUInt()
        if (delta > Int.MAX_VALUE.toUInt()) return
        head += delta.toLong()
        trimSpans()
    }

    private fun spanAt(position: Long): Span? =
        spans.firstOrNull { position >= it.outputStart && position < it.outputEnd }

    private fun trimSpans() {
        val keepFrom = if (started) {
            minOf(head, maxOf(smoothHead.toLong(), head - MAX_RETAIN_FRAMES))
        } else {
            head
        }
        while (spans.firstOrNull()?.let { keepFrom >= it.outputEnd } == true) spans.removeFirst()
    }

    fun clear() {
        spans.clear()
        head = 0
        started = false
        smoothHead = 0.0
        lastNanos = 0
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
        /** 관측 헤드와의 오차를 흡수하는 1차 시정수(초). Sonic 버스트 지터를 매끄럽게 평활한다. */
        const val CORRECTION_TAU_SEC = 0.35
        /** 오차 보정 시 프레임당 허용 속도 편차 비율(±15%). 멈춤·역행·급점프를 막는다. */
        const val MAX_RATE_ADJUST = 0.15
        /** 저배속 타임스트레치 버스트를 스냅 없이 흡수하는 원본 프레임 여유 + 고배속 시간 여유. */
        const val BURST_BUDGET_FRAMES = 4_096.0
        const val BURST_BUDGET_SEC = 0.05
        /** 이보다 긴 폴링 공백 뒤에는 누적 외삽 대신 실제 헤드로 재동기화한다. */
        const val RESYNC_GAP_SEC = 0.25
        /** smoothHead가 뒤따르는 동안 이전 스팬을 보존하는 최대 범위(displayAt 미호출 시 메모리 상한). */
        const val MAX_RETAIN_FRAMES = 44_100L
    }
}
