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
 * (주기 × 샘플레이트 × 배속) 프레임씩 크게 뛴다. 화면 표시는 [displayAt]으로 계단 사이를 외삽해 채운다.
 */
internal class QueuedBeatClock {
    private data class Span(val outputStart: Long, var outputEnd: Long, val songStart: Long, val countIn: CountIn?)
    internal data class Position(val frame: Long, val countIn: CountIn?)

    private val spans = ArrayDeque<Span>()
    private var head = 0L

    // 표시용 외삽 상태. stepFrames가 0이면(헤드가 아직 한 번도 오르지 않았으면) 외삽하지 않는다.
    private var anchorHead = 0L
    private var anchorNanos = 0L
    private var stepFrames = 0L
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
     * 화면 표시용 위치. 헤드가 오른 것을 본 시각부터 [framesPerSecond](샘플레이트 × 배속)로 외삽하되
     * 직전에 관측한 헤드 증가분과 큐에 쓴 구간 끝까지만 나아간다. 외삽하는 동안 결과는 뒤로 가지 않으며,
     * 출력 속도가 없거나 외삽할 구간을 찾지 못하면 실제 헤드 위치([at])를 쓴다.
     * 일시정지 처리처럼 정확한 값이 필요한 곳은 [at]을 쓴다.
     */
    fun displayAt(playbackHead: UInt, nowNanos: Long, framesPerSecond: Double): Position? {
        val real = at(playbackHead) ?: return null
        if (head != anchorHead) {
            stepFrames = head - anchorHead
            anchorHead = head
            anchorNanos = nowNanos
        }
        if (stepFrames == 0L || framesPerSecond <= 0.0) return real
        val elapsed = ((nowNanos - anchorNanos).coerceAtLeast(0) * framesPerSecond / NANOS_PER_SECOND).toLong()
        val maxHead = spans.last().outputEnd - 1
        val candidate = maxOf(smoothHead, minOf(anchorHead + minOf(elapsed, stepFrames), maxHead))
        val span = spans.firstOrNull { candidate >= it.outputStart && candidate < it.outputEnd } ?: return real
        smoothHead = candidate
        return Position(span.songStart + smoothHead - span.outputStart, span.countIn)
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
        stepFrames = 0
        smoothHead = 0
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
