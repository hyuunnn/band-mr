package com.bandmr.app.rhythm

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.WavReader
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** CPJKU Beat This! 30초 추론과 경계 6프레임 제거는 원본 구현과 같다. */
internal class BeatAnalyzer(private val frontendFile: File, private val detectorFile: File) {
    fun analyze(file: File, checkCancelled: () -> Unit): ByteArray? {
        return WavReader(file).use { wav ->
            require(wav.sampleRate == PIPELINE_SAMPLE_RATE && wav.channels == 2)
            if (wav.totalFrames < PIPELINE_SAMPLE_RATE) return null
            val samples = (wav.totalFrames + 1) / 2
            val frames = (samples / HOP + 1).toInt()
            val logits = FloatArray(frames)
            val env = OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                env.createSession(frontendFile.absolutePath, options).use { frontend ->
                    env.createSession(detectorFile.absolutePath, options).use { beatModel ->
                        var cursor = 0
                        while (cursor < frames) {
                            checkCancelled()
                            val start = minOf(cursor, (frames - BLOCK).coerceAtLeast(0))
                            val end = minOf(start + BLOCK, frames)
                            val spectrogram = spectrogram(env, frontend, wav, samples, start, end)
                            checkCancelled()
                            val inputFrames = end - start + 2 * BORDER
                            val input = FloatArray(inputFrames * MEL_BANDS)
                            val padding = (BORDER - start).coerceAtLeast(0)
                            spectrogram.copyInto(input, padding * MEL_BANDS)
                            val result = run(env, beatModel, "mel", input, longArrayOf(1, inputFrames.toLong(), MEL_BANDS.toLong()))
                            result.copyInto(logits, cursor, BORDER + cursor - start, BORDER + end - start)
                            cursor = end
                        }
                    }
                }
            }
            checkCancelled()
            val beats = BeatGrid.encodePositions(findBeats(logits, wav.totalFrames))
            beats.takeIf { BeatGrid.fromPositions(it) != null }
        }
    }

    private fun spectrogram(
        env: OrtEnvironment,
        session: OrtSession,
        wav: WavReader,
        samples: Long,
        start: Int,
        end: Int,
    ): FloatArray {
        val first = maxOf(0, start - BORDER)
        val last = minOf((samples / HOP).toInt(), end + BORDER - 1)
        // 창 중심은 전체 곡의 홉 격자에 고정한다. 양쪽에 두 홉을 더 읽어
        // 중간 청크의 STFT가 곡 끝과 같은 반사 패딩을 사용하지 않도록 한다.
        val from = maxOf(0, first - 2)
        val to = minOf(samples, (last + 2L) * HOP + 1)
        val mono = readMonoHalfRate(wav, from.toLong() * HOP, to)
        val mel = run(env, session, "audio", mono, longArrayOf(1, mono.size.toLong()))
        return mel.copyOfRange((first - from) * MEL_BANDS, (last - from + 1) * MEL_BANDS)
    }

    private fun run(
        env: OrtEnvironment,
        session: OrtSession,
        name: String,
        values: FloatArray,
        shape: LongArray,
    ): FloatArray = OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape).use { tensor ->
        session.run(mapOf(name to tensor)).use { result ->
            val buffer = (result.get(0) as OnnxTensor).floatBuffer
            FloatArray(buffer.remaining()).also { buffer.get(it) }
        }
    }

    /** 44.1 → 22.05 kHz. 가운데가 정렬된 Hamming-windowed sinc라 박 위치를 지연시키지 않는다. */
    private fun readMonoHalfRate(wav: WavReader, from: Long, to: Long): FloatArray {
        val length = (to - from).toInt()
        val start = from * 2
        val paddedStart = maxOf(0, start - FIR_RADIUS)
        val paddedEnd = minOf(wav.totalFrames, (to - 1) * 2 + FIR_RADIUS + 1)
        val frames = (paddedEnd - paddedStart).toInt()
        val pcm = ShortArray(frames * 2)
        check(wav.read(paddedStart, pcm, frames) == frames)
        val mono = FloatArray(frames) { (pcm[2 * it] + pcm[2 * it + 1]) / 65536f }
        val offset = (start - paddedStart).toInt()
        return FloatArray(length) { i ->
            val center = offset + i * 2
            var sum = 0f
            for (j in taps.indices) {
                val index = center + j - FIR_RADIUS
                if (index in mono.indices) sum += mono[index] * taps[j]
            }
            sum
        }
    }

    private companion object {
        const val BLOCK = 1488
        const val BORDER = 6
        const val MEL_BANDS = 128
        const val HOP = 441
        const val FIR_RADIUS = 15
        val taps = FloatArray(2 * FIR_RADIUS + 1) { i ->
            val n = i - FIR_RADIUS
            val sinc = if (n == 0) 0.5 else sin(PI * n / 2) / (PI * n)
            (sinc * (0.54 + 0.46 * cos(PI * n / FIR_RADIUS))).toFloat()
        }.also { filter ->
            val gain = filter.sum()
            filter.indices.forEach { filter[it] /= gain }
        }
    }
}

internal fun findBeats(logits: FloatArray, totalFrames: Long): LongArray {
    if (logits.any { !it.isFinite() }) return LongArray(0)
    val peaks = ArrayList<Long>()
    for (i in logits.indices) {
        val value = logits[i]
        if (value <= 0) continue
        val from = maxOf(0, i - 3)
        val end = minOf(logits.lastIndex, i + 3)
        if ((from until i).any { logits[it] >= value } || (i + 1..end).any { logits[it] > value }) continue
        val frame = i * (PIPELINE_SAMPLE_RATE / 50L)
        if (frame < totalFrames) peaks.add(frame)
    }
    return peaks.toLongArray()
}
