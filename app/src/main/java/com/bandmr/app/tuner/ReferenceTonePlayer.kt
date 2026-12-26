package com.bandmr.app.tuner

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * 튜너용 기준음(플럭/배음 합성)과 정음 완료 확인음을 재생한다.
 *
 * 스마트폰 스피커는 100Hz 이하 저음을 거의 재생하지 못하므로, 베이스 저음(E1=41Hz, B0=31Hz 등)에서는
 * 2·3·4배음 비중을 자동으로 높여 귀로 또렷하게 들리면서도 음정 인지가 흔들리지 않게 합성한다.
 */
class ReferenceTonePlayer {

    private val lock = Any()
    private val generation = AtomicInteger(0)
    private var activeTrack: AudioTrack? = null
    private var worker: Thread? = null

    /**
     * [frequencyHz]의 기준음을 [durationMs] 동안 재생한다.
     * 재생이 끝나거나 취소되면 [onDone]이 호출된다.
     */
    fun playReferenceTone(
        frequencyHz: Double,
        durationMs: Int = REFERENCE_DURATION_MS,
        onDone: (() -> Unit)? = null,
    ) {
        if (frequencyHz <= 0.0) return
        val pcm = synthesizePluck(frequencyHz, durationMs)
        playPcm(pcm, onDone)
    }

    /** 정음 완료 시 짧고 은은한 2음 확인 차임 */
    fun playTunedChime() {
        val pcm = synthesizeChime()
        playPcm(pcm, onDone = null)
    }

    fun stop() {
        generation.incrementAndGet()
        synchronized(lock) {
            releaseTrackLocked()
        }
    }

    private fun playPcm(pcm: ShortArray, onDone: (() -> Unit)?) {
        val token = generation.incrementAndGet()
        synchronized(lock) {
            releaseTrackLocked()
        }
        val thread = Thread({
            var track: AudioTrack? = null
            try {
                val byteLength = pcm.size * 2
                val created = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(byteLength)
                    .build()

                if (generation.get() != token) {
                    created.release()
                    return@Thread
                }
                val written = created.write(pcm, 0, pcm.size)
                if (written <= 0) {
                    created.release()
                    return@Thread
                }
                synchronized(lock) {
                    if (generation.get() != token) {
                        created.release()
                        return@Thread
                    }
                    activeTrack = created
                }
                track = created
                created.play()

                // MODE_STATIC 재생이 끝날 때까지 대기 (중단 요청 시 즉시 탈출)
                val waitMs = (pcm.size * 1000L) / SAMPLE_RATE + 40L
                val deadline = System.currentTimeMillis() + waitMs
                while (generation.get() == token && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20L)
                }
            } catch (_: Throwable) {
                // 오디오 트랙 초기화·중단 예외는 조용히 정리
            } finally {
                synchronized(lock) {
                    if (activeTrack === track) {
                        releaseTrackLocked()
                    } else {
                        runCatching { track?.release() }
                    }
                }
                if (generation.get() == token) {
                    onDone?.invoke()
                }
            }
        }, "TunerTone")
        worker = thread
        thread.start()
    }

    private fun releaseTrackLocked() {
        val t = activeTrack ?: return
        activeTrack = null
        runCatching { t.pause() }
        runCatching { t.flush() }
        runCatching { t.release() }
    }

    companion object {
        private const val SAMPLE_RATE = 44_100
        const val REFERENCE_DURATION_MS = 1_650
        const val CHIME_DURATION_MS = 220

        internal fun synthesizePluck(frequencyHz: Double, durationMs: Int): ShortArray {
            val totalSamples = ((SAMPLE_RATE.toLong() * durationMs) / 1000L).toInt().coerceAtLeast(1)
            val out = ShortArray(totalSamples)
            val attackSamples = (SAMPLE_RATE * 0.012).toInt().coerceAtLeast(1)
            val releaseSamples = (SAMPLE_RATE * 0.080).toInt().coerceAtLeast(1)

            // 저음일수록 폰 스피커 가청성을 위해 2~4배음 비중을 높인다.
            val lowBoost = ((110.0 - frequencyHz) / 80.0).coerceIn(0.0, 1.0)
            val w1 = 1.0 - 0.35 * lowBoost
            val w2 = 0.38 + 0.34 * lowBoost
            val w3 = 0.16 + 0.24 * lowBoost
            val w4 = 0.07 + 0.14 * lowBoost
            val norm = w1 + w2 + w3 + w4
            val twoPi = 2.0 * PI

            for (i in 0 until totalSamples) {
                val t = i.toDouble() / SAMPLE_RATE
                val env = exp(-1.65 * t) *
                    (if (i < attackSamples) i.toDouble() / attackSamples else 1.0) *
                    (if (i >= totalSamples - releaseSamples) (totalSamples - i).toDouble() / releaseSamples else 1.0)
                // 고배음은 기음보다 빨리 감쇠해 자연스러운 현악기 음색을 만든다.
                val d2 = exp(-2.4 * t)
                val d3 = exp(-3.6 * t)
                val d4 = exp(-5.0 * t)
                val phase = twoPi * frequencyHz * t
                val sample = (
                    w1 * sin(phase) +
                        w2 * d2 * sin(2.0 * phase) +
                        w3 * d3 * sin(3.0 * phase) +
                        w4 * d4 * sin(4.0 * phase)
                    ) / norm
                val scaled = (sample * env * 0.62 * Short.MAX_VALUE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i] = scaled.toShort()
            }
            return out
        }

        internal fun synthesizeChime(): ShortArray {
            val totalSamples = ((SAMPLE_RATE.toLong() * CHIME_DURATION_MS) / 1000L).toInt()
            val out = ShortArray(totalSamples)
            val split = totalSamples / 3
            val twoPi = 2.0 * PI
            val f1 = 1046.50 // C6
            val f2 = 1318.51 // E6

            for (i in 0 until totalSamples) {
                val t = i.toDouble() / SAMPLE_RATE
                var v = 0.0
                if (i < split + (SAMPLE_RATE * 0.08).toInt()) {
                    val env1 = min(1.0, i / (SAMPLE_RATE * 0.006)) * exp(-18.0 * t)
                    v += sin(twoPi * f1 * t) * env1
                }
                if (i >= split) {
                    val t2 = (i - split).toDouble() / SAMPLE_RATE
                    val env2 = min(1.0, (i - split) / (SAMPLE_RATE * 0.006)) * exp(-14.0 * t2)
                    v += sin(twoPi * f2 * t2) * env2
                }
                val tailFade = if (i > totalSamples - 400) (totalSamples - i) / 400.0 else 1.0
                val scaled = (v * tailFade * 0.28 * Short.MAX_VALUE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i] = scaled.toShort()
            }
            return out
        }
    }
}
