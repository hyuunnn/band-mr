package com.bandmr.app.audio

internal data class MetronomeVisual(
    /** 마디 안의 현재 박 인덱스(0 until [barBeats]). */
    val beatInBar: Int,
    /** 현재 박 타격(0f)에서 다음 박 직전(1f)까지의 진행률. */
    val beatProgress: Float,
    val count: Int?,
    /** 분석된 스크롤 노트. 수동 BPM과 카운트인은 고른 간격으로 그린다. */
    val scrollBeats: List<ScrollBeat>? = null,
    val barBeats: Int = BeatGrid.BAR_BEATS,
    val oddBeat: Boolean = beatInBar % 2 != 0,
)

internal data class ScrollBeat(val distance: Float, val firstInBar: Boolean)

/** Maps AudioTrack's consumed frame count back to the song, including queued A–B wraps and count-ins. */
internal class QueuedBeatClock {
    private data class Span(val outputStart: Long, var outputEnd: Long, val songStart: Long, val countIn: CountIn?)
    internal data class Position(val frame: Long, val countIn: CountIn?)

    private val spans = ArrayDeque<Span>()
    private var head = 0L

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

    fun at(playbackHead: UInt): Position? {
        advance(playbackHead)
        val span = spans.firstOrNull() ?: return null
        if (head < span.outputStart || head >= span.outputEnd) return null
        return Position(span.songStart + head - span.outputStart, span.countIn)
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
    }
}
