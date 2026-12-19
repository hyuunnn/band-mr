package com.bandmr.app.audio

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
 * `playbackHeadPosition`은 믹서 주기마다 한 번씩 오르는 계단식 값이라, 그대로 그리면 배속이 높을수록
 * (주기 × 샘플레이트 × 배속) 프레임씩 크게 뛴다. [at]에 시각과 출력 속도를 주면 마지막으로 헤드가
 * 오른 시각부터 외삽해 계단 사이를 채운다. 외삽은 직전 계단 간격의 [EXTRAPOLATION_SLACK]배까지만 하고,
 * 결과는 뒤로 가지 않는다(헤드가 멈추면 잠시 뒤 멈추고, 앞서 나간 만큼은 실제 헤드가 따라올 때까지 기다린다).
 */
internal class QueuedBeatClock {
    private data class Span(val outputStart: Long, var outputEnd: Long, val songStart: Long, val countIn: CountIn?)
    internal data class Position(val frame: Long, val countIn: CountIn?)

    private val spans = ArrayDeque<Span>()
    private var head = 0L

    // 외삽 상태. 헤드가 처음 오르기 전(트랙 시작 대기)에는 외삽하지 않는다.
    private var anchorHead = 0L
    private var anchorNanos = 0L
    private var anchored = false
    private var lastSeenNanos = 0L
    private var stepNanos = 0L
    private var smoothHead = 0L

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
        val span = spans.firstOrNull() ?: return null
        if (head < span.outputStart || head >= span.outputEnd) return null
        return Position(span.songStart + head - span.outputStart, span.countIn)
    }

    /**
     * 화면 표시용 위치. [nowNanos]와 출력 속도([framesPerSecond] = 샘플레이트 × 배속)로 계단 사이를 외삽한다.
     * 외삽한 위치가 큐에 쓴 구간을 벗어나면 실제 헤드 위치를 쓴다.
     */
    fun at(playbackHead: UInt, nowNanos: Long, framesPerSecond: Double): Position? {
        advance(playbackHead)
        observe(nowNanos)
        val real = at(playbackHead) ?: return null
        if (!anchored || framesPerSecond <= 0.0) return real
        val elapsed = (nowNanos - anchorNanos).coerceIn(0L, (stepNanos * EXTRAPOLATION_SLACK).toLong())
        val estimate = anchorHead + (elapsed * framesPerSecond / NANOS_PER_SECOND).toLong()
        smoothHead = maxOf(smoothHead, estimate, head)
        val span = spans.firstOrNull { smoothHead >= it.outputStart && smoothHead < it.outputEnd } ?: return real
        return Position(span.songStart + smoothHead - span.outputStart, span.countIn)
    }

    /** 헤드가 오른 시각을 기록한다. 실제로 오른 때는 직전 관측과 이번 관측 사이 어딘가이므로 가운데로 잡는다. */
    private fun observe(nowNanos: Long) {
        if (head != anchorHead) {
            val sinceSeen = nowNanos - lastSeenNanos
            val changedAt = if (lastSeenNanos > 0 && sinceSeen in 0..MAX_STEP_NANOS) nowNanos - sinceSeen / 2 else nowNanos
            stepNanos = if (anchored) {
                (changedAt - anchorNanos).coerceIn(MIN_STEP_NANOS, MAX_STEP_NANOS)
            } else {
                DEFAULT_STEP_NANOS
            }
            anchored = true
            anchorHead = head
            anchorNanos = changedAt
        }
        lastSeenNanos = nowNanos
    }

    private fun advance(playbackHead: UInt) {
        val delta = playbackHead - head.toUInt()
        if (delta > Int.MAX_VALUE.toUInt()) return
        head += delta.toLong()
        while (spans.firstOrNull()?.let { head >= it.outputEnd } == true) spans.removeFirst()
    }

    fun clear() {
        spans.clear()
        head = 0
        anchorHead = 0
        anchorNanos = 0
        anchored = false
        lastSeenNanos = 0
        stepNanos = 0
        smoothHead = 0
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val EXTRAPOLATION_SLACK = 1.5
        const val MIN_STEP_NANOS = 5_000_000L
        const val DEFAULT_STEP_NANOS = 40_000_000L
        const val MAX_STEP_NANOS = 200_000_000L
    }
}
