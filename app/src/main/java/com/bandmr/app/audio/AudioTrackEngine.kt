package com.bandmr.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/**
 * AudioTrack 기반 WAV 재생 엔진의 공통 골격.
 * [SourceWavPlayer](AI OFF 원본+DSP)와 [StemMixPlayer](AI ON 스템 믹서)가 공유하는
 * 재생 스레드 루프·A-B 랩·시크/배속 상태 관리를 한곳에 모아, 동시성 수정이
 * 양쪽에 이중으로 반영되어야 하는 중복을 없앤다.
 *
 * 서브클래스가 구현할 것:
 *  - [totalFrames] / [sampleRate]: 곡 길이와 출력 샘플레이트
 *  - [renderChunk]: [AudioTrackEngine.CHUNK] 이하 프레임을 [outShort]에 렌더
 *  - [closeSources]: 보유한 WAV 리더 정리
 *
 * AudioTrack에 쓰는 동작과 사용자 시크·일시정지는 stateLock으로 직렬화한다. 렌더링은
 * 락 밖에서 하고, 그 사이 출력이 초기화된 청크는 출력에 쓰지 않는다.
 */
abstract class AudioTrackEngine(
    private val threadName: String,
    private val onEndedCallback: () -> Unit = {},
) {

    private var thread: Thread? = null

    private var output: PlaybackOutput? = null
    private var outputEpoch = 0L
    private var submittedFrames = 0L
    private val beatClock = QueuedBeatClock()
    private var countIn: CountIn? = null
    private var countInFrame = 0L

    @Volatile
    internal var metronome: MetronomeSettings? = null
        set(value) {
            synchronized(stateLock) {
                field = value
                if (value == null || value.countInBeats <= 0) {
                    val lead = activeCountIn()
                    if (lead != null) {
                        framePos = lead.endFrame
                        discardQueuedOutput()
                    }
                }
            }
        }

    // wait/notify가 필요한 모니터 객체 — kotlin.Any에는 이 메서드가 없어 java.lang.Object를 쓴다
    protected val stateLock = Object()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 렌더 결과 버퍼. [renderChunk]가 채우고 [loop]가 트랙에 쓴다 */
    protected val outShort = ShortArray(CHUNK * 2)

    @Volatile
    var isPlaying = false
        private set

    @Volatile
    var framePos = 0L
        protected set

    @Volatile
    private var running = false

    /**
     * [release] 이후에는 곡 끝 통보를 보내지 않는다.
     *
     * [finish]가 `mainHandler`에 올려둔 콜백이 해제 뒤에 도착하는 창이 있다(오디오 스레드가
     * 마지막 청크를 끝내는 사이 화면이 곡을 바꾸거나 알림으로 종료하는 경우). 콜백에는 어느
     * 엔진이 보냈는지가 실려 있지 않아서, 그대로 도착하면 이미 교체된 **새 엔진의 재생**을
     * UI에서 일시정지로 뒤집고 오디오 포커스까지 반납한다.
     *
     * [stopEngine]이 아니라 [release]에서만 세운다 — `stopEngine`은 [StemMixPlayer.load]가
     * 재사용을 위해 부르기도 하므로, 거기서 세우면 이후 정상 종료를 영구히 못 알린다.
     */
    @Volatile
    private var released = false

    /** [release]가 시작됐는지. 해제 중에 생기는 정상적인 실패(닫힌 리더 읽기 등)를 구분하는 데 쓴다 */
    protected val isReleased: Boolean get() = released

    // UI 스레드에서 바꿀 수 있으므로 shifter.semitones는 오디오 스레드(loop)에서 동기화한다.
    @Volatile
    var semitones: Int = 0

    /** 재생 속도(0.25~2.0). 키와 독립 — AudioTrack 타임스트레치 */
    @Volatile
    var speed: Float = PlaybackSpeed.DEFAULT
        set(value) {
            val v = PlaybackSpeed.snap(value)
            if (field != v) {
                field = v
                applySpeed()
            }
        }

    private var requestedLoopStart = PlaybackLoop.DISABLED_FRAME
    private var requestedLoopEnd = PlaybackLoop.DISABLED_FRAME
    private val loopInsideSong: Boolean get() = PlaybackLoop.startsInside(requestedLoopStart, totalFrames)
    private val loopStartFrame: Long
        get() = if (loopInsideSong) requestedLoopStart else PlaybackLoop.DISABLED_FRAME
    private val loopEndFrame: Long
        get() = if (loopInsideSong) requestedLoopEnd else PlaybackLoop.DISABLED_FRAME

    fun setLoopFrames(start: Long, end: Long) {
        synchronized(stateLock) {
            requestedLoopStart = start
            requestedLoopEnd = end
            stateLock.notifyAll()
        }
    }

    // 시크가 세우고 오디오 스레드가 소비하는 리셋 요청.
    // DSP 프로세서(특히 SpectralStage FIFO)는 스레드 안전하지 않아 UI 스레드에서 직접
    // reset()하면 오디오 스레드의 인덱스 계산이 깨진다(fifoSize 음수 → AIOOBE).
    @Volatile
    private var processorsDirty = false

    private val shifter = PitchShifter()

    /** 엔진이 재생할 전체 프레임 수 (시크 클램프·A-B 상한·곡 끝 판정) */
    protected abstract val totalFrames: Long

    /** 출력 AudioTrack 샘플레이트 */
    protected abstract val sampleRate: Int

    val durationFrames: Long get() = totalFrames

    fun positionFrames(): Long = framePos

    /** 지금 들리는 곡 위치. 재생 중에는 [framePos]가 출력 큐에 쌓인 만큼 앞서 있고, 카운트인 중에는 시작할 위치다. */
    internal fun audibleFrame(): Long = synchronized(stateLock) {
        val heard = output?.let { heardPosition(it) } ?: return@synchronized framePos
        (heard.countIn?.endFrame ?: heard.frame).coerceAtLeast(0)
    }

    fun play(withCountIn: Boolean = true) {
        synchronized(stateLock) {
            if (released || totalFrames == 0L || isPlaying) return
            val limit = PlaybackLoop.limitFrames(totalFrames, loopStartFrame, loopEndFrame)
            // 끝 위치는 UI의 ms 왕복 변환으로 몇 프레임 앞에 올 수 있다.
            if (PlaybackLoop.isAtLimit(framePos, limit, sampleRate)) {
                seekToFrame(PlaybackLoop.restartFrame(loopStartFrame, loopEndFrame) ?: 0)
            }
            val rhythm = metronome
            if (withCountIn && rhythm != null && rhythm.countInBeats > 0) {
                val lead = rhythm.grid.countIn(framePos, rhythm.countInBeats)
                countIn = lead
                countInFrame = lead.firstFrame
            }
            isPlaying = true
            startEngineIfNeeded()
            stateLock.notifyAll()
        }
    }

    fun pause() {
        synchronized(stateLock) {
            if (!isPlaying) return
            val lead = activeCountIn()
            if (lead != null) {
                framePos = lead.endFrame
            }
            isPlaying = false
            discardQueuedOutput()
        }
    }

    private fun activeCountIn(): CountIn? =
        output?.let { beatClock.at(it.playbackHead)?.countIn } ?: countIn

    fun seekToFrame(frame: Long) {
        synchronized(stateLock) {
            framePos = frame.coerceIn(0, maxOf(0, totalFrames))
            discardQueuedOutput()
        }
    }

    /** 명시적인 시크·일시정지만 이미 큐에 있는 오디오를 버린다. */
    private fun discardQueuedOutput() {
        outputEpoch++
        submittedFrames = 0
        beatClock.clear()
        countIn = null
        processorsDirty = true
        output?.let { runCatching { it.pause(); it.flush() } }
        stateLock.notifyAll()
    }

    fun release() {
        released = true
        stopEngine()
        closeSources()
    }

    // ---------- 서브클래스 훅 ----------

    /**
     * [posFrames]부터 최대 [request]프레임을 [outShort]에 렌더하고 실제 프레임 수를 반환한다.
     * 0은 곡 끝으로 보고 랩 또는 종료 처리하며, 음수는 읽기 실패로 보고 즉시 종료한다.
     * 내부 파이프라인 순서(피치 → 제거 DSP 등)는 서브클래스가 소유한다.
     */
    protected abstract fun renderChunk(posFrames: Long, request: Int): Int

    /**
     * 시크 직후 프로세서 상태를 제자리 리셋한다. 오디오 스레드에서, stateLock 안에서 호출된다.
     * 스펙트럼 FIFO 잔여분이 시크 직후 잡음으로 붙는 것을 막는 훅이다.
     * 새 객체를 만들지 말 것 — 스크럽 시크가 초당 10회 들어온다.
     */
    protected open fun resetProcessors() {}

    /** 보유 오디오 소스(WAV 리더 등)를 닫는다. [release]에서 stopEngine 뒤에 호출된다. */
    protected abstract fun closeSources()

    /** 곡 끝 처리. 종료 전에 할 일이 있으면 확장한다 */
    protected open fun finish() {
        synchronized(stateLock) {
            isPlaying = false
            submittedFrames = 0
            beatClock.clear()
            output?.stop()
        }
        // 대기 중 해제되거나 다시 재생됐으면 이전 종료 통보는 폐기한다.
        postToMain { if (!released && !isPlaying) onEndedCallback() }
    }

    /** 곡 끝 통보를 메인 큐에 전달한다. */
    protected open fun postToMain(callback: () -> Unit) {
        mainHandler.post(callback)
    }

    // ---------- 내부 ----------

    /**
     * 시크 요청이 있었으면 프로세서를 제자리 리셋한다. 반드시 오디오 스레드에서,
     * framePos를 읽기 전에(그리고 곡 끝 판정보다도 먼저) stateLock 아래에서 호출할 것.
     * 순서가 뒤바뀌면 "pos 읽음 → 시크 끼어듦 → 리셋" 이 되어 방금 비운 체인에
     * 시크 이전 오디오가 들어간다 — 리셋이 막으려던 잡음을 리셋이 만든다.
     */
    private fun consumeResetRequest() {
        if (!processorsDirty) return
        processorsDirty = false
        shifter.reset()
        resetProcessors()
    }

    /** interleaved shorts [frames]프레임 → 피치 적용해 [outShort]에 기록 */
    protected fun pitchShortToOut(src: ShortArray, frames: Int) {
        if (!running) shifter.semitones = semitones
        shifter.renderTo(src, frames, outShort)
    }

    /**
     * 피치 시프터의 지연 버퍼를 비운다. 서브클래스가 시크 없이 읽는 위치를 옮길 때 쓴다
     * (시크는 [consumeResetRequest]가 이미 비운다). 오디오 스레드에서만 호출할 것.
     */
    protected fun resetPitch() {
        shifter.reset()
    }

    /** interleaved floats [frames]프레임 → 피치 적용해 [outShort]에 기록 */
    protected fun pitchFloatToOut(src: FloatArray, frames: Int) {
        if (!running) shifter.semitones = semitones
        shifter.renderTo(src, frames, outShort)
    }

    private fun applySpeed() {
        synchronized(stateLock) {
            output?.takeIf { it.playing }?.setSpeed(speed)
        }
    }

    private fun startEngineIfNeeded() {
        if (thread?.isAlive == true) return
        running = true
        thread = Thread(::loop, threadName).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** B까지 넣은 출력 뒤에 A부터의 출력을 이어 쓴다. 리셋은 다음 렌더에서 소비한다. */
    private fun wrapOrFinish(epoch: Long, sink: PlaybackOutput) {
        if (!isCurrentOutput(epoch)) return
        if (!PlaybackLoop.framesArmed(loopStartFrame, loopEndFrame)) drainOutput(epoch, sink)
        if (!isCurrentOutput(epoch)) return

        val restart = PlaybackLoop.restartFrame(loopStartFrame, loopEndFrame)
        if (restart != null) {
            framePos = restart
            processorsDirty = true
        } else {
            finish()
        }
    }

    /** 종료 콜백은 Android가 마지막 PCM 프레임을 소비한 뒤 보낸다. */
    private fun drainOutput(epoch: Long, sink: PlaybackOutput) {
        if (submittedFrames == 0L) return
        val target = submittedFrames.toUInt()
        var lastHead = sink.playbackHead
        var lastProgress = System.nanoTime()
        while (isCurrentOutput(epoch) && !PlaybackLoop.framesArmed(loopStartFrame, loopEndFrame) &&
            (lastHead - target) > Int.MAX_VALUE.toUInt()
        ) {
            stateLock.wait(OUTPUT_WAIT_MS)
            val head = sink.playbackHead
            val now = System.nanoTime()
            if (head != lastHead) {
                lastProgress = now
                lastHead = head
            } else if (now - lastProgress >= DRAIN_STALL_NS) {
                break
            }
        }
    }

    private fun isCurrentOutput(epoch: Long): Boolean =
        running && isPlaying && outputEpoch == epoch && thread === Thread.currentThread()

    internal fun metronomeVisual(includeScrollBeats: Boolean = false): MetronomeVisual? = synchronized(stateLock) {
        if (!isPlaying) return@synchronized null
        val sink = output ?: return@synchronized null
        val rhythm = metronome ?: return@synchronized null
        val beat = heardPosition(sink) ?: return@synchronized null
        val lead = beat.countIn
        if (lead != null) {
            lead.phase(beat.frame).visual(lead.beatNumber(beat.frame))
        } else if (rhythm.clickEnabled) {
            val scrollBeats = if (includeScrollBeats) rhythm.grid.scrollBeats(beat.frame) else null
            rhythm.grid.phase(beat.frame).visual(null, scrollBeats)
        } else null
    }

    /**
     * 카운트인 진행 상태를 반환한다.
     * 들리는 박 번호(1..N), 첫 출력 대기 중이면 0, 카운트인이 끝났거나 없으면 null.
     */
    internal fun countInBeat(): Int? = synchronized(stateLock) {
        if (!isPlaying) return@synchronized null
        val beat = output?.let { heardPosition(it) }
        val lead = beat?.countIn
        when {
            lead != null -> lead.beatNumber(beat.frame)
            countIn != null -> 0
            else -> null
        }
    }

    /** 화면용 들리는 위치. 계단식 재생 헤드를 출력 속도(샘플레이트 × 배속)로 외삽한다. stateLock 안에서 부른다. */
    private fun heardPosition(sink: PlaybackOutput): QueuedBeatClock.Position? {
        val framesPerSecond = if (sink.playing) sampleRate.toDouble() * speed else 0.0
        return beatClock.displayAt(sink.playbackHead, System.nanoTime(), framesPerSecond)
    }

    private fun BeatPhase.visual(count: Int?, scrollBeats: List<ScrollBeat>? = null) =
        MetronomeVisual(beatInBar, beatProgress, count, scrollBeats, oddBeat)

    private fun loop() {
        val sink = try {
            openOutput()
        } catch (failure: Exception) {
            runCatching { android.util.Log.e(threadName, "오디오 출력 열기 실패", failure) }
            synchronized(stateLock) {
                if (thread === Thread.currentThread()) onOutputError()
            }
            return
        }
        var closedAfterError = false
        try {
            synchronized(stateLock) {
                if (thread !== Thread.currentThread() || !running) return
                output = sink
                submittedFrames = 0
            }
            while (awaitPlayback()) {
                val pos: Long
                val limit: Long
                val epoch: Long
                val lead: CountIn?
                val leadFrame: Long
                val rhythm: MetronomeSettings?
                synchronized(stateLock) {
                    epoch = outputEpoch
                    if (!running || thread !== Thread.currentThread()) break
                    if (!isPlaying) continue
                    consumeResetRequest()
                    pos = framePos
                    limit = PlaybackLoop.limitFrames(totalFrames, loopStartFrame, loopEndFrame)
                    rhythm = metronome
                    lead = countIn
                    leadFrame = countInFrame
                }
                val currentSemitones = semitones
                shifter.semitones = currentSemitones
                // 피치 시프터를 지난 소리는 그만큼 늦게 나오므로, 클릭과 박 표시도 같은 만큼 늦춘다.
                val heardDelay = PitchShifter.latencyFrames(currentSemitones)
                if (lead != null) {
                    val frames = minOf(lead.endFrame - leadFrame, CHUNK.toLong()).toInt()
                    lead.render(outShort, leadFrame - heardDelay, frames, rhythm?.volume ?: 0)
                    if (!writeChunk(epoch, sink, frames, leadFrame - heardDelay, lead)) {
                        closedAfterError = true
                        break
                    }
                    continue
                }
                if (pos >= limit) {
                    synchronized(stateLock) {
                        if (framePos >= PlaybackLoop.limitFrames(totalFrames, loopStartFrame, loopEndFrame)) {
                            wrapOrFinish(epoch, sink)
                        }
                    }
                    continue
                }
                val produced = renderChunk(pos, PlaybackLoop.chunkFrames(pos, limit, CHUNK))
                if (produced < 0) {
                    synchronized(stateLock) {
                        if (isCurrentOutput(epoch)) finish()
                    }
                    continue
                }
                if (produced == 0) {
                    synchronized(stateLock) {
                        if (PlaybackLoop.restartFrame(loopStartFrame, loopEndFrame) == pos) {
                            if (isCurrentOutput(epoch)) finish()
                        } else {
                            wrapOrFinish(epoch, sink)
                        }
                    }
                    continue
                }
                if (rhythm?.clickEnabled == true && rhythm.volume > 0) {
                    rhythm.grid.mixClicks(outShort, pos - heardDelay, produced, rhythm.volume, rhythm.subdivision)
                }
                if (!writeChunk(epoch, sink, produced, pos - heardDelay)) {
                    closedAfterError = true
                    break
                }
            }
        } catch (failure: Exception) {
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
            } else {
                runCatching { android.util.Log.e(threadName, "오디오 재생 루프 오류", failure) }
            }
            synchronized(stateLock) {
                if (thread === Thread.currentThread()) {
                    closeOutputOnError(sink)
                    closedAfterError = true
                }
            }
        } finally {
            if (!closedAfterError) {
                synchronized(stateLock) {
                    if (output === sink) output = null
                    runCatching { sink.release() }
                }
            }
        }
    }

    /** 짧은 쓰기는 남은 샘플부터 계속한다. 실패하면 락 안에서 트랙을 닫고 false를 반환한다. */
    private fun writeChunk(epoch: Long, sink: PlaybackOutput, frames: Int, heardPosition: Long, lead: CountIn? = null): Boolean =
        synchronized(stateLock) {
            val samples = frames * 2
            var offset = 0
            while (offset < samples && isCurrentOutput(epoch)) {
                val written = sink.write(outShort, offset, samples - offset)
                if (written < 0) {
                    closeOutputOnError(sink)
                    return false
                }
                if (written == 0) {
                    stateLock.wait(OUTPUT_WAIT_MS)
                    continue
                }
                val writtenFrames = written / 2
                beatClock.record(sink.playbackHead, submittedFrames, heardPosition + offset / 2, writtenFrames, lead)
                submittedFrames += writtenFrames
                if (lead == null) {
                    framePos += writtenFrames
                } else {
                    countInFrame += writtenFrames
                    if (countInFrame >= lead.endFrame) countIn = null
                }
                offset += written
                if (!sink.playing) {
                    sink.play()
                    sink.setSpeed(speed)
                }
            }
            true
        }

    private fun closeOutputOnError(sink: PlaybackOutput) {
        if (output === sink) {
            val lead = runCatching { beatClock.at(sink.playbackHead)?.countIn }.getOrNull() ?: countIn
            if (lead != null) framePos = lead.endFrame
            output = null
        }
        processorsDirty = true
        runCatching { sink.release() }
        onOutputError()
    }

    /** 실패한 트랙을 닫은 뒤 호출한다. 곡 끝의 DSP flush 없이 위치를 보존해 재시도할 수 있다. */
    private fun onOutputError() {
        synchronized(stateLock) {
            isPlaying = false
            running = false
            countIn = null
            beatClock.clear()
            // 중단 통보 직후 재생을 누르면, 아직 반환 중인 이전 스레드 대신 새 트랙을 연다.
            thread = null
        }
        postToMain { if (!released && !isPlaying) onEndedCallback() }
    }

    private fun awaitPlayback(): Boolean = synchronized(stateLock) {
        // stop의 notify가 락 획득보다 먼저 지나가도 종료된 스레드는 대기하지 않는다.
        while (running && !isPlaying && thread === Thread.currentThread()) stateLock.wait()
        running && thread === Thread.currentThread()
    }

    protected fun stopEngine() {
        val oldThread = synchronized(stateLock) {
            isPlaying = false
            running = false
            discardQueuedOutput()
            output = null
            thread.also { thread = null }
        }
        if (oldThread !== Thread.currentThread()) oldThread?.join(500)
    }

    internal open fun openOutput(): PlaybackOutput {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 4)
            .build()
        // 짧은 파일이나 끝부분 시크도 첫 write의 PCM만으로 재생을 시작할 수 있어야 한다.
        track.setStartThresholdInFrames(1)
        return AndroidPlaybackOutput(track)
    }

    companion object {
        protected const val CHUNK = 2048
        private const val OUTPUT_WAIT_MS = 10L
        private const val DRAIN_STALL_NS = 5_000_000_000L
    }
}

internal interface PlaybackOutput {
    val playbackHead: UInt
    val playing: Boolean
    fun write(pcm: ShortArray, offset: Int, samples: Int): Int
    fun play()
    fun pause()
    fun stop()
    fun flush()
    fun setSpeed(speed: Float)
    fun release()
}

private class AndroidPlaybackOutput(private val track: AudioTrack) : PlaybackOutput {
    override val playbackHead: UInt get() = track.playbackHeadPosition.toUInt()
    override val playing: Boolean get() = track.playState == AudioTrack.PLAYSTATE_PLAYING
    override fun write(pcm: ShortArray, offset: Int, samples: Int): Int =
        track.write(pcm, offset, samples, AudioTrack.WRITE_NON_BLOCKING)

    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun stop() = track.stop()
    override fun flush() = track.flush()
    override fun setSpeed(speed: Float) = PlaybackSpeed.applyTo(track, speed)
    override fun release() = track.release()
}
