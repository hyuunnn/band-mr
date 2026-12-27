package com.bandmr.app.tuner

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class TunerConfig(
    val preset: TuningPreset = TuningPresets.CHROMATIC,
    val a4Hz: Int = TunerTheory.DEFAULT_A4_HZ,
    val preferFlats: Boolean = false,
    /** 프리셋 모드에서 특정 줄 번호에 수동 고정한 경우. null이면 자동 줄 감지(Auto). */
    val manualStringNumber: Int? = null,
    val soundEnabled: Boolean = true,
)

data class TunerUiState(
    val listening: Boolean = false,
    val errorMessage: String? = null,
    /** 현재 유효한 음이 들어오고 있는지(홀드 상태면 false) */
    val active: Boolean = false,
    val detectedHz: Double? = null,
    val noteName: String? = null,
    val octave: Int? = null,
    val targetHz: Double? = null,
    /** 목표 음(크로매틱 최인접 음 또는 프리셋 대상 줄) 기준 센트 오차 */
    val cents: Float = 0f,
    val inTune: Boolean = false,
    /** 프리셋 모드에서 현재 매칭되거나 고정된 줄 번호 */
    val activeStringNumber: Int? = null,
    /** 현재 프리셋에서 정음 완료 판정된 줄 번호 집합 */
    val tunedStrings: Set<Int> = emptySet(),
    /** 기준음을 재생 중인 키(프리셋 줄 번호 또는 크로매틱 MIDI 번호, 미재생이면 null) */
    val playingToneKey: Int? = null,
    /** 줄이 정음 완료 판정될 때마다 증가(UI 햅틱 피드백 트리거용) */
    val tunedEventCount: Int = 0,
)

/**
 * 마이크(AudioRecord) → [PitchDetector] → [TunerSmoother] 실시간 파이프라인과
 * [ReferenceTonePlayer] 기준음 재생을 통합 관리한다.
 */
class TunerEngine {

    private val _state = MutableStateFlow(TunerUiState())
    val state: StateFlow<TunerUiState> = _state.asStateFlow()

    /**
     * 마이크 입력 레벨(0..1).
     * 매 홉(~47Hz)마다 변하는 입력 레벨을 메인 UI 상태와 분리해 게이지 레벨 바만 리컴포지션한다.
     */
    private val _inputLevel = MutableStateFlow(0f)
    val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()

    @Volatile
    private var config = TunerConfig()

    @Volatile
    private var activeSessionId = 0L

    @Volatile
    private var muteMicUntilMs = 0L

    private val lifecycleLock = Any()
    private var nextSessionId = 0L
    private var captureThread: Thread? = null
    private var activeRecord: AudioRecord? = null

    private val tonePlayer = ReferenceTonePlayer()
    private val smootherLock = Any()
    private val smoother = TunerSmoother()

    fun updateConfig(newConfig: TunerConfig) {
        val old = config
        config = newConfig
        val presetChanged = old.preset.id != newConfig.preset.id || old.preset.strings != newConfig.preset.strings
        val manualChanged = old.manualStringNumber != newConfig.manualStringNumber
        val a4Changed = old.a4Hz != newConfig.a4Hz
        val flatsChanged = old.preferFlats != newConfig.preferFlats

        if (presetChanged) {
            tonePlayer.stop()
        }
        if (presetChanged || manualChanged || a4Changed) {
            synchronized(smootherLock) {
                if (presetChanged) smoother.reset() else smoother.resetInTuneHold()
            }
        }

        if (presetChanged || manualChanged || a4Changed || flatsChanged) {
            val a4 = newConfig.a4Hz.toDouble()
            val manualString = if (newConfig.preset.isChromatic) {
                null
            } else {
                newConfig.manualStringNumber?.let { num ->
                    newConfig.preset.strings.firstOrNull { it.stringNumber == num }
                }
            }
            _state.update { current ->
                if (presetChanged) {
                    current.copy(
                        active = false,
                        detectedHz = null,
                        noteName = manualString?.noteName(newConfig.preferFlats),
                        octave = manualString?.octave(),
                        targetHz = manualString?.frequencyHz(a4),
                        cents = 0f,
                        inTune = false,
                        activeStringNumber = manualString?.stringNumber,
                        tunedStrings = emptySet(),
                        playingToneKey = null,
                    )
                } else if (current.detectedHz == null) {
                    current.copy(
                        noteName = manualString?.noteName(newConfig.preferFlats),
                        octave = manualString?.octave(),
                        targetHz = manualString?.frequencyHz(a4),
                        cents = 0f,
                        inTune = false,
                        activeStringNumber = manualString?.stringNumber,
                    )
                } else {
                    val hz = current.detectedHz
                    if (newConfig.preset.isChromatic) {
                        val pitch = TunerTheory.toChromaticPitch(hz, a4, newConfig.preferFlats)
                        current.copy(
                            noteName = pitch.noteName,
                            octave = pitch.octave,
                            targetHz = pitch.targetHz,
                            cents = pitch.cents,
                            inTune = current.active && abs(pitch.cents) <= TunerTheory.IN_TUNE_CENTS,
                            activeStringNumber = null,
                        )
                    } else {
                        val target = manualString ?: TunerTheory.nearestString(hz, newConfig.preset, a4)
                        if (target == null) {
                            current
                        } else {
                            val targetHz = target.frequencyHz(a4)
                            val cents = TunerTheory.centsBetween(hz, targetHz)
                            current.copy(
                                noteName = target.noteName(newConfig.preferFlats),
                                octave = target.octave(),
                                targetHz = targetHz,
                                cents = cents,
                                inTune = current.active && abs(cents) <= TunerTheory.IN_TUNE_CENTS,
                                activeStringNumber = target.stringNumber,
                            )
                        }
                    }
                }
            }
        }
    }

    fun clearTunedStrings() {
        synchronized(smootherLock) { smoother.resetInTuneHold() }
        _state.update { it.copy(tunedStrings = emptySet()) }
    }

    /** 프리셋 줄 또는 기준음을 재생한다. 재생 중에는 스피커 소리가 튜너에 잡히지 않게 마이크를 잠시 뮤트한다. */
    fun playReferenceTone(frequencyHz: Double, toneKey: Int) {
        val now = SystemClock.elapsedRealtime()
        muteMicUntilMs = now + ReferenceTonePlayer.REFERENCE_DURATION_MS + 180L
        synchronized(smootherLock) { smoother.reset() }
        _inputLevel.value = 0f
        _state.update {
            it.copy(
                playingToneKey = toneKey,
                active = false,
                detectedHz = null,
                cents = 0f,
                inTune = false,
            )
        }
        tonePlayer.playReferenceTone(frequencyHz) {
            _state.update { current ->
                if (current.playingToneKey == toneKey) current.copy(playingToneKey = null) else current
            }
        }
    }

    fun stopReferenceTone() {
        tonePlayer.stop()
        muteMicUntilMs = SystemClock.elapsedRealtime() + 120L
        _state.update { it.copy(playingToneKey = null) }
    }

    /**
     * 마이크 캡처를 시작한다. 호출자는 `RECORD_AUDIO` 권한을 먼저 확보해야 한다.
     */
    @SuppressLint("MissingPermission")
    fun start() {
        synchronized(lifecycleLock) {
            if (activeRecord != null) return
            val opened = openAudioRecord()
            if (opened == null) {
                _state.update {
                    it.copy(
                        listening = false,
                        errorMessage = "마이크를 열 수 없습니다. 다른 앱이 마이크를 사용 중인지 확인해 주세요.",
                    )
                }
                return
            }
            val (record, sampleRate) = opened
            val sessionId = ++nextSessionId
            activeSessionId = sessionId
            activeRecord = record
            synchronized(smootherLock) { smoother.reset() }
            _state.update { it.copy(listening = true, errorMessage = null) }

            val thread = Thread({ runCaptureLoop(record, sampleRate, sessionId) }, "BandMrTuner")
            captureThread = thread
            thread.start()
        }
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            activeSessionId = 0L
            val record = activeRecord
            activeRecord = null
            if (record != null) {
                // read() 블로킹만 깨우고 release()는 캡처 스레드 종료 시점에 단일 수행한다.
                runCatching { record.stop() }
            }
            threadToJoin = captureThread
            captureThread = null
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(350L) }
        }
        tonePlayer.stop()
        _inputLevel.value = 0f
        _state.update {
            it.copy(
                listening = false,
                active = false,
                detectedHz = null,
                cents = 0f,
                inTune = false,
                playingToneKey = null,
            )
        }
    }

    private fun runCaptureLoop(record: AudioRecord, sampleRate: Int, sessionId: Long) {
        val windowSize = PitchDetector.DEFAULT_WINDOW_SIZE
        val hopSize = HOP_SIZE
        val detector = PitchDetector(sampleRate = sampleRate, windowSize = windowSize)
        val readBuf = ShortArray(hopSize)
        val ring = FloatArray(windowSize)
        val analysisWindow = FloatArray(windowSize)
        var ringPos = 0
        var filled = 0
        var smoothedLevel = 0f

        try {
            if (activeSessionId != sessionId) return
            record.startRecording()
            while (activeSessionId == sessionId) {
                val read = record.read(readBuf, 0, readBuf.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (activeSessionId != sessionId) break
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_DEAD_OBJECT) {
                        if (activeSessionId == sessionId) {
                            _inputLevel.value = 0f
                            _state.update {
                                it.copy(
                                    listening = false,
                                    active = false,
                                    errorMessage = "마이크 입력이 중단되었습니다. 다시 시도해 주세요.",
                                )
                            }
                        }
                        break
                    }
                    continue
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs < muteMicUntilMs) {
                    // 기준음/완료음 재생 중에는 링 버퍼를 비워 피드백을 차단
                    filled = 0
                    ringPos = 0
                    smoothedLevel *= 0.6f
                    if (activeSessionId == sessionId) publishInputLevel(0f)
                    continue
                }

                // 링 버퍼에 새 샘플 적재
                for (i in 0 until read) {
                    ring[ringPos] = readBuf[i] / 32768f
                    ringPos = (ringPos + 1) % windowSize
                }
                filled = (filled + read).coerceAtMost(windowSize)
                if (filled < windowSize) continue

                // 시간 순서대로 연속 창 복사
                val tailLen = windowSize - ringPos
                System.arraycopy(ring, ringPos, analysisWindow, 0, tailLen)
                if (ringPos > 0) {
                    System.arraycopy(ring, 0, analysisWindow, tailLen, ringPos)
                }

                val detection = detector.detect(analysisWindow)
                // 입력 레벨 미터(지각적 스케일링)
                val rawLevel = sqrt((detection.rms * 7.5f).coerceIn(0f, 1f))
                smoothedLevel = max(rawLevel, smoothedLevel * 0.78f)

                if (activeSessionId == sessionId) {
                    publishInputLevel(smoothedLevel)
                    publishDetection(detection.frequencyHz, nowMs)
                }
            }
        } catch (_: Throwable) {
            if (activeSessionId == sessionId) {
                _inputLevel.value = 0f
                _state.update {
                    it.copy(
                        listening = false,
                        active = false,
                        errorMessage = "마이크 입력 중 오류가 발생했습니다.",
                    )
                }
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            synchronized(lifecycleLock) {
                if (activeRecord === record) {
                    activeRecord = null
                    captureThread = null
                }
                if (activeSessionId == sessionId) {
                    activeSessionId = 0L
                }
            }
        }
    }

    private fun publishInputLevel(level: Float) {
        val quantized = if (level < 0.02f) 0f else ((level * 50f).toInt() / 50f).coerceIn(0f, 1f)
        _inputLevel.value = quantized
    }

    private fun publishDetection(rawHz: Double?, nowMs: Long) {
        val cfg = config
        val a4 = cfg.a4Hz.toDouble()
        val preset = cfg.preset
        var matchedString: TuningString? = null

        val smoothed = synchronized(smootherLock) {
            smoother.update(
                detectedHz = rawHz,
                nowMs = nowMs,
                resolveTarget = if (preset.isChromatic) {
                    null
                } else {
                    { smoothedHz ->
                        val target = cfg.manualStringNumber?.let { num ->
                            preset.strings.firstOrNull { it.stringNumber == num }
                        } ?: TunerTheory.nearestString(smoothedHz, preset, a4)
                        matchedString = target
                        target?.let { TunerSmoother.Target(it.stringNumber, it.frequencyHz(a4)) }
                    }
                },
            )
        }

        val hz = smoothed.frequencyHz
        val newlyTuned = smoothed.newlyTunedStringNumber
        if (newlyTuned != null && cfg.soundEnabled) {
            muteMicUntilMs = nowMs + ReferenceTonePlayer.CHIME_DURATION_MS + 90L
            tonePlayer.playTunedChime()
        }

        if (hz == null) {
            val manualString = if (preset.isChromatic) {
                null
            } else {
                cfg.manualStringNumber?.let { num ->
                    preset.strings.firstOrNull { it.stringNumber == num }
                }
            }
            _state.update { current ->
                current.copy(
                    active = false,
                    detectedHz = null,
                    noteName = manualString?.noteName(cfg.preferFlats),
                    octave = manualString?.octave(),
                    targetHz = manualString?.frequencyHz(a4),
                    cents = 0f,
                    inTune = false,
                    activeStringNumber = manualString?.stringNumber,
                )
            }
            return
        }

        if (preset.isChromatic) {
            val pitch = TunerTheory.toChromaticPitch(hz, a4, cfg.preferFlats)
            _state.update { current ->
                current.copy(
                    active = smoothed.active,
                    detectedHz = hz,
                    noteName = pitch.noteName,
                    octave = pitch.octave,
                    targetHz = pitch.targetHz,
                    cents = pitch.cents,
                    inTune = smoothed.active && abs(pitch.cents) <= TunerTheory.IN_TUNE_CENTS,
                    activeStringNumber = null,
                )
            }
        } else {
            val targetString = matchedString
                ?: cfg.manualStringNumber?.let { num -> preset.strings.firstOrNull { it.stringNumber == num } }
                ?: TunerTheory.nearestString(hz, preset, a4)
            if (targetString == null) return
            val targetHz = targetString.frequencyHz(a4)
            val cents = TunerTheory.centsBetween(hz, targetHz)
            val inTune = smoothed.active && abs(cents) <= TunerTheory.IN_TUNE_CENTS
            _state.update { current ->
                val updatedTuned = if (newlyTuned != null) current.tunedStrings + newlyTuned else current.tunedStrings
                current.copy(
                    active = smoothed.active,
                    detectedHz = hz,
                    noteName = targetString.noteName(cfg.preferFlats),
                    octave = targetString.octave(),
                    targetHz = targetHz,
                    cents = cents,
                    inTune = inTune,
                    activeStringNumber = targetString.stringNumber,
                    tunedStrings = updatedTuned,
                    tunedEventCount = if (newlyTuned != null) current.tunedEventCount + 1 else current.tunedEventCount,
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(): Pair<AudioRecord, Int>? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        val rates = intArrayOf(48_000, 44_100)
        for (rate in rates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val bufBytes = max(minBuf * 2, PitchDetector.DEFAULT_WINDOW_SIZE * 2)
            for (source in sources) {
                val candidate = runCatching {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes,
                    )
                }.getOrNull() ?: continue
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate to rate
                }
                runCatching { candidate.release() }
            }
        }
        return null
    }

    companion object {
        private const val HOP_SIZE = 1024
    }
}
