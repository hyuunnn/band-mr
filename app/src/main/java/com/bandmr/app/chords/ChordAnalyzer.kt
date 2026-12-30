package com.bandmr.app.chords

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.readInputWav
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal data class AnalyzedChords(
    val segments: List<ChordSegment>,
    val key: MusicalKey?,
)

/**
 * ChordMini BTC 170종 ONNX(`chordmini_btc_170.onnx`) 기반 온디바이스 코드 분석기.
 *
 * 44.1 kHz 스테레오 MixCache WAV를 22.05 kHz 모노로 제로페이즈 다운샘플한 뒤
 * 10초(220,500샘플) 고정 입력 청크를 50% 겹쳐(54프레임 스텝) 추론하고,
 * 중첩 구간 로짓을 삼각 창 가중 평균해 경계 아티팩트 없는 코드 구간과 원곡 키를 추출한다.
 */
internal class ChordAnalyzer(private val modelFile: File) {

    fun analyze(
        file: File,
        onProgress: (Float) -> Unit = {},
        checkCancelled: () -> Unit,
    ): AnalyzedChords? {
        return readInputWav { WavReader(file) }.use { wav ->
            if (wav.sampleRate != PIPELINE_SAMPLE_RATE || wav.channels != 2 || wav.totalFrames <= 0) {
                throw InvalidInputWavException(
                    "코드 분석 입력 WAV 형식이 올바르지 않습니다 (${wav.sampleRate}Hz, ${wav.channels}ch, ${wav.totalFrames}프레임)",
                )
            }
            if (wav.totalFrames < PIPELINE_SAMPLE_RATE) return null

            val samples22k = (wav.totalFrames + 1) / 2
            val totalFeatureFrames = ((samples22k / HOP_22K) + 1).toInt().coerceAtLeast(1)
            val logitSum = FloatArray(totalFeatureFrames * NUM_CLASSES)
            val weightSum = FloatArray(totalFeatureFrames)

            val starts = buildChunkStartFrames(totalFeatureFrames)
            val env = OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                env.createSession(modelFile.absolutePath, options).use { session ->
                    starts.forEachIndexed { idx, startFrame ->
                        checkCancelled()
                        val sampleStart = startFrame.toLong() * HOP_22K
                        val audioChunk = readMonoHalfRateChunk(wav, samples22k, sampleStart)
                        checkCancelled()
                        val logits = runChunk(env, session, audioChunk)
                        checkCancelled()
                        val expectedSize = TIMESTEP * NUM_CLASSES
                        check(logits.size == expectedSize) {
                            "코드 모델 출력 크기가 예상과 다릅니다 (${logits.size} != $expectedSize)"
                        }
                        check(logits.all { it.isFinite() }) {
                            "코드 모델 출력에 비유한 값(NaN/Inf)이 포함되었습니다"
                        }
                        val validEnd = minOf(TIMESTEP, totalFeatureFrames - startFrame)
                        for (t in 0 until validEnd) {
                            val globalFrame = startFrame + t
                            val w = chunkWindowWeight(t, totalFeatureFrames)
                            weightSum[globalFrame] += w
                            val srcBase = t * NUM_CLASSES
                            val dstBase = globalFrame * NUM_CLASSES
                            for (c in 0 until NUM_CLASSES) {
                                logitSum[dstBase + c] += logits[srcBase + c] * w
                            }
                        }
                        onProgress(((idx + 1).toFloat() / starts.size).coerceIn(0f, 1f))
                    }
                }
            }

            checkCancelled()
            // 가중 평균 정규화
            for (f in 0 until totalFeatureFrames) {
                val w = weightSum[f]
                if (w > 0f) {
                    val base = f * NUM_CLASSES
                    for (c in 0 until NUM_CLASSES) logitSum[base + c] /= w
                }
            }

            val segments = decodeSegmentsFromLogits(logitSum, totalFeatureFrames, wav.totalFrames)
            if (segments.isEmpty()) return null
            val key = KeyEstimator.estimateKey(segments)
            AnalyzedChords(segments, key)
        }
    }

    private fun runChunk(env: OrtEnvironment, session: OrtSession, audio: FloatArray): FloatArray {
        val shape = longArrayOf(1L, CHUNK_SAMPLES.toLong())
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(audio), shape).use { tensor ->
            session.run(mapOf("audio" to tensor)).use { result ->
                val buffer = (result[0] as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }
    }

    /** 44.1 → 22.05 kHz 모노 청크 읽기. 끝을 넘는 구간은 0 패딩해 고정 [CHUNK_SAMPLES]로 반환한다. */
    private fun readMonoHalfRateChunk(wav: WavReader, totalSamples22k: Long, from22k: Long): FloatArray {
        val out = FloatArray(CHUNK_SAMPLES)
        val avail22k = (totalSamples22k - from22k).coerceIn(0L, CHUNK_SAMPLES.toLong()).toInt()
        if (avail22k <= 0) return out

        val start44k = from22k * 2
        val paddedStart = maxOf(0L, start44k - FIR_RADIUS)
        val paddedEnd = minOf(wav.totalFrames, (from22k + avail22k - 1) * 2 + FIR_RADIUS + 1)
        val frames44k = (paddedEnd - paddedStart).toInt()
        if (frames44k <= 0) return out

        val pcm = ShortArray(frames44k * 2)
        val read = readInputWav { wav.read(paddedStart, pcm, frames44k) }
        if (read != frames44k) {
            throw InvalidInputWavException("코드 분석 입력 WAV가 중간에 끝났습니다 ($read / $frames44k)")
        }
        val mono = FloatArray(frames44k) { (pcm[2 * it] + pcm[2 * it + 1]) / 65536f }
        val offset = (start44k - paddedStart).toInt()
        for (i in 0 until avail22k) {
            val center = offset + i * 2
            var sum = 0f
            for (j in taps.indices) {
                val index = center + j - FIR_RADIUS
                if (index in mono.indices) sum += mono[index] * taps[j]
            }
            out[i] = sum
        }
        return out
    }

    internal companion object {
        const val CHUNK_SAMPLES = 220_500
        const val HOP_22K = 2048
        const val HOP_44K = HOP_22K * 2L // 4096 frames @ 44.1 kHz (~92.88 ms)
        const val TIMESTEP = 108
        const val OVERLAP_STEP = 54
        const val NUM_CLASSES = ChordSymbol.NUM_CLASSES
        /** 짧은 튐(2프레임 이하 ≈ 0.19초)을 이웃 구간으로 흡수해 악보 가독성을 높인다. */
        const val MIN_SEGMENT_FRAMES = 3
        private const val FIR_RADIUS = 15

        private val taps = FloatArray(2 * FIR_RADIUS + 1) { i ->
            val n = i - FIR_RADIUS
            val sinc = if (n == 0) 0.5 else sin(PI * n / 2) / (PI * n)
            (sinc * (0.54 + 0.46 * cos(PI * n / FIR_RADIUS))).toFloat()
        }.also { filter ->
            val gain = filter.sum()
            filter.indices.forEach { filter[it] /= gain }
        }

        internal fun buildChunkStartFrames(totalFrames: Int): List<Int> {
            if (totalFrames <= TIMESTEP) return listOf(0)
            val starts = ArrayList<Int>()
            var pos = 0
            while (pos + TIMESTEP < totalFrames) {
                starts.add(pos)
                pos += OVERLAP_STEP
            }
            val last = (totalFrames - TIMESTEP).coerceAtLeast(0)
            if (starts.lastOrNull() != last) starts.add(last)
            return starts
        }

        /** 청크 중앙에 높은 가중치를 두는 삼각 창(양 끝 0.1 ~ 중앙 1.0). */
        private fun chunkWindowWeight(localFrame: Int, totalFrames: Int): Float {
            if (totalFrames <= TIMESTEP) return 1f
            val distFromEdge = minOf(localFrame, TIMESTEP - 1 - localFrame).toFloat()
            val normalized = (distFromEdge / (TIMESTEP / 2f)).coerceIn(0f, 1f)
            return 0.1f + 0.9f * normalized
        }

        /**
         * 프레임별 로짓 `[frames × 170]`을 3프레임 이동평균으로 살짝 안정화한 뒤
         * argmax → 짧은 잡음 구간 병합 → [ChordSegment] 목록으로 변환한다.
         */
        internal fun decodeSegmentsFromLogits(
            logits: FloatArray,
            frameCount: Int,
            totalAudioFrames: Long,
        ): List<ChordSegment> {
            if (frameCount <= 0 || totalAudioFrames <= 0L) return emptyList()
            val rawIds = IntArray(frameCount) { f ->
                val prev = (f - 1).coerceAtLeast(0)
                val next = (f + 1).coerceAtMost(frameCount - 1)
                var bestId = ChordSymbol.NO_CHORD_ID
                var bestScore = Float.NEGATIVE_INFINITY
                for (c in 0 until NUM_CLASSES) {
                    val v = logits[prev * NUM_CLASSES + c] * 0.25f +
                        logits[f * NUM_CLASSES + c] * 0.50f +
                        logits[next * NUM_CLASSES + c] * 0.25f
                    if (v > bestScore) {
                        bestScore = v
                        bestId = c
                    }
                }
                // unknown(168)은 no-chord(169)와 동일하게 정규화한다.
                if (bestId == ChordSymbol.UNKNOWN_CHORD_ID) ChordSymbol.NO_CHORD_ID else bestId
            }

            // 연속 구간 RLE
            data class Run(val startIdx: Int, var endIdx: Int, var chordId: Int)
            val runs = ArrayList<Run>()
            for (i in rawIds.indices) {
                val id = rawIds[i]
                val last = runs.lastOrNull()
                if (last != null && last.chordId == id) {
                    last.endIdx = i + 1
                } else {
                    runs.add(Run(i, i + 1, id))
                }
            }

            // 짧은 튐(MIN_SEGMENT_FRAMES 미만)을 인접한 더 긴 구간으로 흡수
            if (runs.size >= 3) {
                for (i in 1 until runs.lastIndex) {
                    val cur = runs[i]
                    if (cur.endIdx - cur.startIdx < MIN_SEGMENT_FRAMES) {
                        val left = runs[i - 1]
                        val right = runs[i + 1]
                        cur.chordId = if (left.chordId == right.chordId) {
                            left.chordId
                        } else if ((left.endIdx - left.startIdx) >= (right.endIdx - right.startIdx)) {
                            left.chordId
                        } else {
                            right.chordId
                        }
                    }
                }
            }
            // 곡 맨 앞·뒤의 1~2프레임 잡음도 이웃 구간이 충분히 길면 흡수해 키 추정 종지 보너스 왜곡을 막는다.
            if (runs.size >= 2) {
                val first = runs.first()
                val second = runs[1]
                if (first.endIdx - first.startIdx < MIN_SEGMENT_FRAMES &&
                    second.endIdx - second.startIdx >= MIN_SEGMENT_FRAMES
                ) {
                    first.chordId = second.chordId
                }
                val last = runs.last()
                val prev = runs[runs.lastIndex - 1]
                if (last.endIdx - last.startIdx < MIN_SEGMENT_FRAMES &&
                    prev.endIdx - prev.startIdx >= MIN_SEGMENT_FRAMES
                ) {
                    last.chordId = prev.chordId
                }
            }

            // 흡수 후 다시 같은 인접 코드 병합 + 44.1 kHz 프레임 좌표 변환
            val segments = ArrayList<ChordSegment>(runs.size)
            for (run in runs) {
                val startFrame = (run.startIdx * HOP_44K).coerceAtMost(totalAudioFrames)
                val endFrame = if (run.endIdx >= frameCount) {
                    totalAudioFrames
                } else {
                    (run.endIdx * HOP_44K).coerceAtMost(totalAudioFrames)
                }
                if (endFrame <= startFrame) continue
                val last = segments.lastOrNull()
                if (last != null && last.chordId == run.chordId) {
                    segments[segments.lastIndex] = last.copy(endFrame = endFrame)
                } else {
                    segments.add(ChordSegment(startFrame, endFrame, run.chordId))
                }
            }
            return segments
        }
    }
}
