package com.bandmr.app.audio

internal data class MetronomeVisual(val swing: Float, val count: Int?)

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
