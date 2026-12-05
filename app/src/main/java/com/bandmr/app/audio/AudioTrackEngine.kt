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
 * 스레드 규약: track/running/isPlaying/framePos는 오디오 스레드와 UI 스레드가 함께
 * 건드리므로 @Volatile로 가시성을 보장하고, framePos 갱신은 stateLock 아래에서
 * 기존 값 비교로만 한다(진행 중 시크가 끼어들면 스테일 값으로 덮어쓰지 않음).
 */
abstract class AudioTrackEngine(
    private val threadName: String,
    private val onEndedCallback: () -> Unit = {},
) {

    private var thread: Thread? = null

    // 오디오 스레드가 생성하고 UI 스레드가 speed 적용 시 읽으므로 가시성 보장 필요
    @Volatile
    protected var track: AudioTrack? = null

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

    @Volatile
    var semitones: Int = 0
        set(value) {
            if (field != value) {
                field = value
                shifter.semitones = value
            }
        }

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

    /** A-B 반복. [PlaybackLoop.DISABLED_FRAME]이면 꺼짐. 오디오 스레드가 읽는다. */
    @Volatile
    var loopStartFrame: Long = PlaybackLoop.DISABLED_FRAME

    @Volatile
    var loopEndFrame: Long = PlaybackLoop.DISABLED_FRAME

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

    fun play() {
        if (totalFrames == 0L) return
        val limit = PlaybackLoop.limitFrames(totalFrames, loopStartFrame, loopEndFrame)
        // ms 양자화 때문에 "끝"이 끝보다 수십 프레임 앞일 수 있다 — PlaybackLoop.isAtLimit KDoc 참조
        if (PlaybackLoop.isAtLimit(framePos, limit, sampleRate)) {
            seekToFrame(PlaybackLoop.restartFrame(loopStartFrame, loopEndFrame) ?: 0)
        }
        synchronized(stateLock) {
            isPlaying = true
            stateLock.notifyAll()
        }
        startEngineIfNeeded()
        applySpeed()
    }

    fun pause() {
        synchronized(stateLock) {
            isPlaying = false
            // flush로 대기 중인 WRITE_BLOCKING write를 확실히 풀어준다 (스레드 정지 방지)
            track?.let { runCatching { it.pause(); it.flush() } }
        }
    }

    fun seekToFrame(frame: Long) {
        val f = frame.coerceIn(0, maxOf(0, totalFrames))
        synchronized(stateLock) {
            framePos = f
            // 프로세서 리셋은 오디오 스레드가 렌더 직전에 제자리로 수행한다(스레드 안전성).
            // 여기서 객체를 새로 만들면 스크럽 중 초당 10회 × 180KB가 재할당된다.
            processorsDirty = true
            track?.pause()
            track?.flush()
            if (isPlaying && totalFrames > 0) {
                track?.play()
                applySpeed()
            }
        }
    }

    fun release() {
        released = true
        stopEngine()
        closeSources()
    }

    // ---------- 서브클래스 훅 ----------

    /**
     * [posFrames]부터 최대 [request]프레임을 [outShort]에 렌더하고 실제 프레임 수를 반환한다.
     * <=0을 반환하면 곡 끝(또는 읽기 실패)으로 보고 랩 또는 종료 처리한다.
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
        synchronized(stateLock) { isPlaying = false }
        track?.pause()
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
        shifter.renderTo(src, frames, outShort)
    }

    private fun applySpeed() {
        PlaybackSpeed.applyTo(track, speed)
    }

    private fun startEngineIfNeeded() {
        if (thread?.isAlive == true) return
        running = true
        thread = Thread({ loop() }, threadName).apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun wrapOrFinish() {
        val restart = PlaybackLoop.restartFrame(loopStartFrame, loopEndFrame)
        if (restart != null) seekToFrame(restart) else finish()
    }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        track = buildTrack()
        applySpeed()
        var writeFailed = false
        while (running) {
            if (!awaitPlayback()) break
            if (track == null) continue

            val pos: Long
            val limit: Long
            // 리셋 소비는 framePos·limit 읽기와 원자적이어야 한다(위 consumeResetRequest 주석 참조)
            synchronized(stateLock) {
                consumeResetRequest()
                pos = framePos
                limit = PlaybackLoop.limitFrames(totalFrames, loopStartFrame, loopEndFrame)
            }
            if (pos >= limit) {
                wrapOrFinish()
                continue
            }
            val request = PlaybackLoop.chunkFrames(pos, limit, CHUNK)
            val produced = renderChunk(pos, request)
            if (produced <= 0) {
                wrapOrFinish()
                continue
            }
            val wrote = track?.write(outShort, 0, produced * 2, AudioTrack.WRITE_BLOCKING) ?: 0
            if (wrote < 0) {
                writeFailed = true
                break
            }
            // 진행 중 시크가 끼어들었으면(framePos 변경) 스테일 값으로 덮어쓰지 않는다
            synchronized(stateLock) {
                if (framePos == pos) framePos += produced
                // 이 바퀴 도중 pause()가 끼었으면(위 write가 flush로 풀린 것일 수 있다) 트랙을
                // 다시 켜지 않는다. 판정·재시작을 pause()의 track.pause()와 같은 락 안에서
                // 직렬화하지 않으면 그 사이에 pause가 끼어 isPlaying=false인데 트랙만
                // PLAYING으로 남고, flush로 비워진 큐에 쓴 청크 하나가 pause 뒤에 새어 들린다.
                // 정상 경로(첫 시작·재개)는 play()/seekToFrame이 먼저 isPlaying=true를 세우므로
                // 가드에 걸리지 않는다
                if (isPlaying && track?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track?.play()
                    applySpeed()
                }
            }
        }
        track?.release()
        track = null
        if (writeFailed) onOutputError()
    }

    /** 실패한 트랙을 닫은 뒤 호출한다. 곡 끝의 DSP flush 없이 위치를 보존해 재시도할 수 있다. */
    private fun onOutputError() {
        synchronized(stateLock) {
            isPlaying = false
            running = false
            // 중단 통보 직후 재생을 누르면, 아직 반환 중인 이전 스레드 대신 새 트랙을 연다.
            thread = null
        }
        postToMain { if (!released && !isPlaying) onEndedCallback() }
    }

    private fun awaitPlayback(): Boolean = synchronized(stateLock) {
        // stop의 notify가 락 획득보다 먼저 지나가도 종료된 스레드는 대기하지 않는다.
        while (running && !isPlaying) stateLock.wait()
        running
    }

    protected fun stopEngine() {
        synchronized(stateLock) {
            isPlaying = false
            running = false
            stateLock.notifyAll()
        }
        thread?.join(500)
        thread = null
        track?.let {
            runCatching { it.pause(); it.flush(); it.release() }
        }
        track = null
    }

    private fun buildTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        return AudioTrack.Builder()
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
    }

    companion object {
        protected const val CHUNK = 2048
    }
}
