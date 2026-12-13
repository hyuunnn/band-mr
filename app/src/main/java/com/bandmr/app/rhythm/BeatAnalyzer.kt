package com.bandmr.app.rhythm

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.WavReader
import com.bandmr.app.separation.InvalidInputWavException
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** [downbeats]는 [positions]에 든 박 가운데 마디 첫 박이다. 둘 다 [BeatGrid.encodePositions] 형식이다. */
internal class AnalyzedBeats(val positions: ByteArray, val downbeats: ByteArray)

/** CPJKU Beat This! 30초 추론과 경계 6프레임 제거는 원본 구현과 같다. */
internal class BeatAnalyzer(private val frontendFile: File, private val detectorFile: File) {
    fun analyze(file: File, checkCancelled: () -> Unit): AnalyzedBeats? {
        return readBeatInputWav { WavReader(file) }.use { wav ->
            if (wav.sampleRate != PIPELINE_SAMPLE_RATE || wav.channels != 2 || wav.totalFrames <= 0) {
                throw InvalidInputWavException(
                    "BPM 분석 입력 WAV 형식이 올바르지 않습니다 (${wav.sampleRate}Hz, ${wav.channels}ch, ${wav.totalFrames}프레임)",
                )
            }
            if (wav.totalFrames < PIPELINE_SAMPLE_RATE) return null
            val samples = (wav.totalFrames + 1) / 2
            val frames = (samples / HOP + 1).toInt()
            val logits = FloatArray(frames)
            val downbeatLogits = FloatArray(frames)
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
                            val (beat, downbeat) = run(env, beatModel, "mel", input, longArrayOf(1, inputFrames.toLong(), MEL_BANDS.toLong()))
                            beat.copyInto(logits, cursor, BORDER + cursor - start, BORDER + end - start)
                            downbeat.copyInto(downbeatLogits, cursor, BORDER + cursor - start, BORDER + end - start)
                            cursor = end
                        }
                    }
                }
            }
            checkCancelled()
            val (rawBeats, rawBeatLogits) = findBeatPeaks(logits, wav.totalFrames)
            val rawDownbeats = findBeats(downbeatLogits, wav.totalFrames)
            val beats = BeatGrid.cleanDetectedBeats(
                rawBeats = rawBeats,
                downbeats = snapToBeats(rawDownbeats, rawBeats),
                logits = rawBeatLogits,
            )
            val positions = BeatGrid.encodePositions(beats)
            val downbeats = snapToBeats(rawDownbeats, beats)
            val downbeatBytes = BeatGrid.encodePositions(downbeats)
            if (BeatGrid.fromPositions(positions, downbeatBytes) == null) return null
            AnalyzedBeats(positions, downbeatBytes)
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
        val mel = run(env, session, "audio", mono, longArrayOf(1, mono.size.toLong())).first()
        return mel.copyOfRange((first - from) * MEL_BANDS, (last - from + 1) * MEL_BANDS)
    }

    private fun run(
        env: OrtEnvironment,
        session: OrtSession,
        name: String,
        values: FloatArray,
        shape: LongArray,
    ): List<FloatArray> = OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape).use { tensor ->
        session.run(mapOf(name to tensor)).use { result ->
            result.map { (_, value) ->
                val buffer = (value as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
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
        val read = readBeatInputWav { wav.read(paddedStart, pcm, frames) }
        if (read != frames) {
            throw InvalidInputWavException("BPM 분석 입력 WAV가 중간에 끝났습니다 ($read / $frames)")
        }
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

private inline fun <T> readBeatInputWav(block: () -> T): T = try {
    block()
} catch (e: FileNotFoundException) {
    // 정리로 사라진 캐시는 손상으로 처리하지 않는다. 같은 경로에 새 캐시가 생길 수 있다.
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: InvalidInputWavException) {
    throw e
} catch (e: Exception) {
    throw InvalidInputWavException(e.message ?: "BPM 분석 입력 WAV를 읽을 수 없습니다", e)
}

internal fun findBeats(logits: FloatArray, totalFrames: Long): LongArray =
    findBeatPeaks(logits, totalFrames).first

internal fun findBeatPeaks(logits: FloatArray, totalFrames: Long): Pair<LongArray, FloatArray> {
    if (logits.any { !it.isFinite() }) return LongArray(0) to FloatArray(0)
    val peaks = ArrayList<Long>()
    val scores = ArrayList<Float>()
    for (i in logits.indices) {
        val value = logits[i]
        if (value <= 0) continue
        val from = maxOf(0, i - 3)
        val end = minOf(logits.lastIndex, i + 3)
        if ((from until i).any { logits[it] >= value } || (i + 1..end).any { logits[it] > value }) continue
        val frame = i * (PIPELINE_SAMPLE_RATE / 50L)
        if (frame < totalFrames) {
            peaks.add(frame)
            scores.add(value)
        }
    }
    return peaks.toLongArray() to FloatArray(scores.size) { scores[it] }
}

/** 다운비트를 가장 가까운 박으로 옮기고, 같은 박에 겹친 것은 하나로 합친다(원본 후처리와 같다). */
internal fun snapToBeats(downbeats: LongArray, beats: LongArray): LongArray {
    if (beats.isEmpty()) return LongArray(0)
    return downbeats.map { downbeat ->
        val next = beats.binarySearch(downbeat).let { if (it >= 0) it else -it - 1 }
        when {
            next == 0 -> beats.first()
            next == beats.size -> beats.last()
            downbeat - beats[next - 1] <= beats[next] - downbeat -> beats[next - 1]
            else -> beats[next]
        }
    }.distinct().toLongArray()
}
