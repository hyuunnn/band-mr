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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

internal data class AnalyzedChords(
    val segments: List<ChordSegment>,
    val key: MusicalKey?,
)

/**
 * 온디바이스 코드 분석기.
 *
 * - 단독 모드([cnnLstmModelFile] == null): ChordMini BTC 170종 ONNX(`chordmini_btc_170.onnx`)로
 *   10초(220,500샘플) 22.05 kHz 모노 청크를 50% 겹쳐(54프레임 스텝) 추론한다.
 * - 앙상블 모드([cnnLstmModelFile] != null): 같은 10초 청크를 ISMIR 2019 Chord-CNN-LSTM 5-Fold
 *   ONNX(`chord_cnn_lstm.onnx`)에도 동시에 넣어 170종 로그 확률을 가중 결합(BTC 0.65 + CNN-LSTM 0.35)하고,
 *   CNN-LSTM의 베이스 헤드(13종)로 전위·슬래시 코드(`/B`, `/F♯` 등)를 추출한다.
 */
internal class ChordAnalyzer(
    private val btcModelFile: File,
    private val cnnLstmModelFile: File? = null,
) {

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
            val bassProbSum = if (cnnLstmModelFile != null) {
                FloatArray(totalFeatureFrames * CNN_BASS_CLASSES)
            } else {
                null
            }
            val weightSum = FloatArray(totalFeatureFrames)

            val starts = buildChunkStartFrames(totalFeatureFrames)
            val env = OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                checkCancelled()
                env.createSession(btcModelFile.absolutePath, options).use { btcSession ->
                    checkCancelled()
                    val cnnSession = cnnLstmModelFile?.let { env.createSession(it.absolutePath, options) }
                    try {
                        starts.forEachIndexed { idx, startFrame ->
                            checkCancelled()
                            val sampleStart = startFrame.toLong() * HOP_22K
                            val audioChunk = readMonoHalfRateChunk(wav, samples22k, sampleStart)
                            checkCancelled()

                            val btcLogits = runChunk(env, btcSession, audioChunk)
                            checkCancelled()
                            val expectedBtcSize = TIMESTEP * NUM_CLASSES
                            check(btcLogits.size == expectedBtcSize) {
                                "코드 모델 출력 크기가 예상과 다릅니다 (${btcLogits.size} != $expectedBtcSize)"
                            }
                            check(btcLogits.all { it.isFinite() }) {
                                "코드 모델 출력에 비유한 값(NaN/Inf)이 포함되었습니다"
                            }

                            val cnnProbs = if (cnnSession != null) {
                                val raw = runChunk(env, cnnSession, audioChunk)
                                checkCancelled()
                                val expectedCnnSize = TIMESTEP * CNN_OUT_DIM
                                check(raw.size == expectedCnnSize) {
                                    "보조 코드 모델 출력 크기가 예상과 다릅니다 (${raw.size} != $expectedCnnSize)"
                                }
                                check(raw.all { it.isFinite() }) {
                                    "보조 코드 모델 출력에 비유한 값(NaN/Inf)이 포함되었습니다"
                                }
                                raw
                            } else {
                                null
                            }

                            val frameScores = if (cnnProbs != null) {
                                fuseChunkBtcAndCnn(btcLogits, cnnProbs)
                            } else {
                                btcLogits
                            }

                            val validEnd = minOf(TIMESTEP, totalFeatureFrames - startFrame)
                            for (t in 0 until validEnd) {
                                val globalFrame = startFrame + t
                                val w = chunkWindowWeight(t, totalFeatureFrames)
                                weightSum[globalFrame] += w
                                val srcBase = t * NUM_CLASSES
                                val dstBase = globalFrame * NUM_CLASSES
                                for (c in 0 until NUM_CLASSES) {
                                    logitSum[dstBase + c] += frameScores[srcBase + c] * w
                                }
                                if (cnnProbs != null && bassProbSum != null) {
                                    val cnnBassBase = t * CNN_OUT_DIM + CNN_BASS_OFFSET
                                    val dstBassBase = globalFrame * CNN_BASS_CLASSES
                                    for (b in 0 until CNN_BASS_CLASSES) {
                                        bassProbSum[dstBassBase + b] += cnnProbs[cnnBassBase + b] * w
                                    }
                                }
                            }
                            onProgress(((idx + 1).toFloat() / starts.size).coerceIn(0f, 1f))
                        }
                    } finally {
                        cnnSession?.close()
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
                    if (bassProbSum != null) {
                        val bBase = f * CNN_BASS_CLASSES
                        for (b in 0 until CNN_BASS_CLASSES) bassProbSum[bBase + b] /= w
                    }
                }
            }

            val segments = if (bassProbSum != null) {
                decodeEnsembleSegments(logitSum, bassProbSum, totalFeatureFrames, wav.totalFrames)
            } else {
                decodeSegmentsFromLogits(logitSum, totalFeatureFrames, wav.totalFrames)
            }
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

        // Chord-CNN-LSTM 5-Fold ONNX 출력([1, 108, 93]) 채널 배치
        const val CNN_TRIAD_OFFSET = 0
        const val CNN_TRIAD_CLASSES = 73
        const val CNN_BASS_OFFSET = 73
        const val CNN_BASS_CLASSES = 13
        const val CNN_SEVENTH_OFFSET = 86
        const val CNN_SEVENTH_CLASSES = 4
        const val CNN_THIRTEENTH_OFFSET = 90
        const val CNN_THIRTEENTH_CLASSES = 3
        const val CNN_OUT_DIM = CNN_TRIAD_CLASSES + CNN_BASS_CLASSES + CNN_SEVENTH_CLASSES + CNN_THIRTEENTH_CLASSES // 93

        // 앙상블 로그 확률 가중치 (2026 BTC 주축 + 2019 5-Fold CNN-LSTM 보정)
        private const val BTC_ENSEMBLE_WEIGHT = 0.65f
        private const val CNN_ENSEMBLE_WEIGHT = 0.35f
        private const val LOG_EPS = 1e-6f

        // 슬래시 베이스 판정 임계값 (구성음 전위는 느슨하게, 경과/페달 베이스는 보수적으로)
        private const val CHORD_TONE_BASS_MIN_PROB = 0.45f
        private const val CHORD_TONE_BASS_ROOT_RATIO = 1.35f
        private const val PASSING_BASS_MIN_PROB = 0.55f
        private const val PASSING_BASS_ROOT_RATIO = 1.60f

        /**
         * BTC 14개 코드 품질(btcIndex 0..13) → CNN-LSTM 구조 분해 헤드 인덱스 매핑:
         * `(triadGroup 1..6, seventhIdx 0..3, thirteenthIdx 0..2)`
         * - triadGroup: 1=maj, 2=min, 3=sus4, 4=sus2, 5=dim, 6=aug (`complex_chord.TriadTypes`)
         * - seventhIdx: 0=none, 1=add_7(maj7), 2=add_b7(7/m7/hdim7), 3=add_bb7(dim7)
         * - thirteenthIdx: 0=none, 1=add_13(6th), 2=add_b13
         */
        private val QUALITY_TO_CNN_TRIAD = intArrayOf(
            2, // 0: MIN
            1, // 1: MAJ
            5, // 2: DIM
            6, // 3: AUG
            2, // 4: MIN6
            1, // 5: MAJ6
            2, // 6: MIN7
            2, // 7: MINMAJ7
            1, // 8: MAJ7
            1, // 9: DOM7
            5, // 10: DIM7
            5, // 11: HDIM7
            4, // 12: SUS2
            3, // 13: SUS4
        )
        private val QUALITY_TO_CNN_SEVENTH = intArrayOf(
            0, // MIN
            0, // MAJ
            0, // DIM
            0, // AUG
            0, // MIN6
            0, // MAJ6
            2, // MIN7 (add_b7)
            1, // MINMAJ7 (add_7)
            1, // MAJ7 (add_7)
            2, // DOM7 (add_b7)
            3, // DIM7 (add_bb7)
            2, // HDIM7 (add_b7)
            0, // SUS2
            0, // SUS4
        )
        private val QUALITY_TO_CNN_THIRTEENTH = intArrayOf(
            0, // MIN
            0, // MAJ
            0, // DIM
            0, // AUG
            1, // MIN6 (add_13)
            1, // MAJ6 (add_13)
            0, // MIN7
            0, // MINMAJ7
            0, // MAJ7
            0, // DOM7
            0, // DIM7
            0, // HDIM7
            0, // SUS2
            0, // SUS4
        )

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
         * 한 청크의 BTC 로짓(`[TIMESTEP × 170]`)과 CNN-LSTM 5-Fold 확률(`[TIMESTEP × 93]`)을
         * 로그 확률 공간에서 가중 결합해 `[TIMESTEP × 170]` 점수로 반환한다.
         */
        internal fun fuseChunkBtcAndCnn(
            btcLogits: FloatArray,
            cnnProbs: FloatArray,
            frameCount: Int = TIMESTEP,
        ): FloatArray {
            val out = FloatArray(frameCount * NUM_CLASSES)
            val cnnRaw = FloatArray(NUM_CLASSES)
            for (t in 0 until frameCount) {
                val btcBase = t * NUM_CLASSES
                val cnnBase = t * CNN_OUT_DIM

                // 1) BTC log-softmax
                var maxBtc = Float.NEGATIVE_INFINITY
                for (c in 0 until NUM_CLASSES) {
                    val v = btcLogits[btcBase + c]
                    if (v > maxBtc) maxBtc = v
                }
                var sumExpBtc = 0.0
                for (c in 0 until NUM_CLASSES) {
                    sumExpBtc += exp((btcLogits[btcBase + c] - maxBtc).toDouble())
                }
                val lseBtc = maxBtc + ln(sumExpBtc.coerceAtLeast(1e-30)).toFloat()

                // 2) CNN-LSTM structured head -> 170종 log-prob projection & log-softmax
                var maxCnn = Float.NEGATIVE_INFINITY
                for (root in 0 until 12) {
                    for (q in 0 until ChordSymbol.QUALITY_COUNT) {
                        val c = root * ChordSymbol.QUALITY_COUNT + q
                        val triadIdx = (QUALITY_TO_CNN_TRIAD[q] - 1) * 12 + 1 + root
                        val pTriad = cnnProbs[cnnBase + CNN_TRIAD_OFFSET + triadIdx].coerceAtLeast(LOG_EPS)
                        val p7 = cnnProbs[cnnBase + CNN_SEVENTH_OFFSET + QUALITY_TO_CNN_SEVENTH[q]].coerceAtLeast(LOG_EPS)
                        val p13 = cnnProbs[cnnBase + CNN_THIRTEENTH_OFFSET + QUALITY_TO_CNN_THIRTEENTH[q]].coerceAtLeast(LOG_EPS)
                        val score = ln(pTriad) + ln(p7) + ln(p13)
                        cnnRaw[c] = score
                        if (score > maxCnn) maxCnn = score
                    }
                }
                // UNKNOWN(168)은 CNN-LSTM에 없으므로 합산에서 제외하고, NO_CHORD(169)는 triad[0] (N) 사용
                val pNoChord = cnnProbs[cnnBase + CNN_TRIAD_OFFSET].coerceAtLeast(LOG_EPS)
                val noChordScore = ln(pNoChord)
                cnnRaw[ChordSymbol.NO_CHORD_ID] = noChordScore
                if (noChordScore > maxCnn) maxCnn = noChordScore

                var sumExpCnn = 0.0
                for (c in 0 until NUM_CLASSES) {
                    if (c == ChordSymbol.UNKNOWN_CHORD_ID) continue
                    sumExpCnn += exp((cnnRaw[c] - maxCnn).toDouble())
                }
                val lseCnn = maxCnn + ln(sumExpCnn.coerceAtLeast(1e-30)).toFloat()

                // 3) Product-of-Experts 가중 결합 (169개 공통 사건 공간: 0..167 + {X∪N})
                // BTC는 비코드를 X(168)·N(169)로 나눠 출력하지만 앱과 CNN-LSTM은 모두 NO_CHORD(169) 하나로 다루므로,
                // X·N 확률을 logSumExp로 합산해 비화성 구간에서 X 확률이 소실되며 거짓 코드가 우승하는 현상을 막는다.
                val btcLpX = btcLogits[btcBase + ChordSymbol.UNKNOWN_CHORD_ID] - lseBtc
                val btcLpN = btcLogits[btcBase + ChordSymbol.NO_CHORD_ID] - lseBtc
                val maxXN = maxOf(btcLpX, btcLpN)
                val btcLpNoChord = maxXN + ln(
                    exp((btcLpX - maxXN).toDouble()) + exp((btcLpN - maxXN).toDouble()),
                ).toFloat()

                // UNKNOWN_CHORD_ID 슬롯은 항상 양수 가중치(chunkWindowWeight >= 0.1f, 이동평균 0.25/0.50/0.25)만
                // 곱해지므로 -Infinity가 NaN을 만들지 않으며 argmax 후보에서 완전히 제외된다.
                for (c in 0 until NUM_CLASSES) {
                    out[btcBase + c] = when (c) {
                        ChordSymbol.UNKNOWN_CHORD_ID -> Float.NEGATIVE_INFINITY
                        ChordSymbol.NO_CHORD_ID ->
                            BTC_ENSEMBLE_WEIGHT * btcLpNoChord + CNN_ENSEMBLE_WEIGHT * (cnnRaw[c] - lseCnn)
                        else -> {
                            val btcLp = btcLogits[btcBase + c] - lseBtc
                            BTC_ENSEMBLE_WEIGHT * btcLp + CNN_ENSEMBLE_WEIGHT * (cnnRaw[c] - lseCnn)
                        }
                    }
                }
            }
            return out
        }

        /**
         * 프레임의 기본 코드([chord])와 스무딩된 CNN-LSTM 베이스 확률(`bassProbs[offset..offset+12]`)에서
         * 신뢰도 기준을 넘는 슬래시 베이스 음정(`0..11`, 루트 제외)을 결정한다.
         */
        internal fun resolveSlashBass(
            chord: ChordSymbol,
            bassProbs: FloatArray,
            offset: Int = 0,
        ): Int? {
            var bestBass = -1
            var bestProb = -1f
            for (pc in 0 until 12) {
                val p = bassProbs[offset + 1 + pc]
                if (p > bestProb) {
                    bestProb = p
                    bestBass = pc
                }
            }
            if (bestBass !in 0..11 || bestBass == chord.root) return null
            val noBassProb = bassProbs[offset]
            if (bestProb <= noBassProb) return null
            val rootProb = bassProbs[offset + 1 + chord.root].coerceAtLeast(0f)
            val interval = PitchNames.normalize(bestBass - chord.root)
            val isChordTone = interval in chord.quality.intervals
            val minProb = if (isChordTone) CHORD_TONE_BASS_MIN_PROB else PASSING_BASS_MIN_PROB
            val minRatio = if (isChordTone) CHORD_TONE_BASS_ROOT_RATIO else PASSING_BASS_ROOT_RATIO
            return if (bestProb >= minProb && bestProb >= rootProb * minRatio) bestBass else null
        }

        private data class FrameRun(val startIdx: Int, val endIdx: Int, val chordId: Int) {
            val length: Int get() = endIdx - startIdx
        }

        /**
         * 프레임별 로짓 `[frames × 170]`을 3프레임 이동평균으로 안정화한 뒤
         * argmax → 짧은 잡음 구간 병합 → [ChordSegment] 목록으로 변환한다.
         */
        internal fun decodeSegmentsFromLogits(
            logits: FloatArray,
            frameCount: Int,
            totalAudioFrames: Long,
        ): List<ChordSegment> {
            if (frameCount <= 0 || totalAudioFrames <= 0L) return emptyList()
            val rawIds = smoothAndArgmaxBaseIds(logits, frameCount)
            val runs = absorbGlitchRuns(rawIds, 0, frameCount)
            return runsToSegments(runs, frameCount, totalAudioFrames)
        }

        /**
         * 앙상블 점수 `[frames × 170]`과 CNN-LSTM 베이스 확률 `[frames × 13]`을 함께 디코딩해
         * 슬래시 베이스가 인코딩된 [ChordSegment] 목록으로 변환한다.
         */
        internal fun decodeEnsembleSegments(
            fusedLogits: FloatArray,
            bassProbs: FloatArray,
            frameCount: Int,
            totalAudioFrames: Long,
        ): List<ChordSegment> {
            if (frameCount <= 0 || totalAudioFrames <= 0L) return emptyList()
            // 1) 본코드(170종)만으로 먼저 짧은 튐을 흡수해 기본 코드 구간을 확정한다.
            //    슬래시 베이스를 먼저 합치면 베이스가 움직이는 3~5프레임 코드가 이웃 코드에 통째로 먹힌다.
            val baseIds = smoothAndArgmaxBaseIds(fusedLogits, frameCount)
            val baseRuns = absorbGlitchRuns(baseIds, 0, frameCount)

            // 2) 확정된 각 본코드 구간 내부에서만 슬래시 베이스를 판정·정리한다.
            val smoothedBass = FloatArray(CNN_BASS_CLASSES)
            val finalRuns = ArrayList<FrameRun>(baseRuns.size)
            for (baseRun in baseRuns) {
                val sym = ChordSymbol.fromBtcId(baseRun.chordId)
                if (sym == null) {
                    appendMergedRun(finalRuns, baseRun.startIdx, baseRun.endIdx, baseRun.chordId)
                    continue
                }
                val lastInRun = baseRun.endIdx - 1
                val packed = IntArray(baseRun.length) { offset ->
                    val f = baseRun.startIdx + offset
                    val prev = (f - 1).coerceAtLeast(baseRun.startIdx)
                    val next = (f + 1).coerceAtMost(lastInRun)
                    for (b in 0 until CNN_BASS_CLASSES) {
                        smoothedBass[b] = bassProbs[prev * CNN_BASS_CLASSES + b] * 0.25f +
                            bassProbs[f * CNN_BASS_CLASSES + b] * 0.50f +
                            bassProbs[next * CNN_BASS_CLASSES + b] * 0.25f
                    }
                    val slashBass = resolveSlashBass(sym, smoothedBass)
                    ChordSymbol.encodeId(baseRun.chordId, slashBass)
                }
                val subRuns = absorbGlitchRuns(packed, 0, packed.size)
                // absorbGlitchRuns는 양옆 모두 MIN_SEGMENT_FRAMES 미만일 때 건너뛰므로,
                // 본코드 구간 안에 남은 짧은 슬래시 조각은 기본 코드(루트 베이스)로 폴백해 깜빡임을 막는다.
                for (sub in subRuns) {
                    val chordId = if (sub.length < MIN_SEGMENT_FRAMES) baseRun.chordId else sub.chordId
                    appendMergedRun(
                        finalRuns,
                        baseRun.startIdx + sub.startIdx,
                        baseRun.startIdx + sub.endIdx,
                        chordId,
                    )
                }
            }
            return runsToSegments(finalRuns, frameCount, totalAudioFrames)
        }

        private fun smoothAndArgmaxBaseIds(logits: FloatArray, frameCount: Int): IntArray =
            IntArray(frameCount) { f ->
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

        private fun appendMergedRun(target: ArrayList<FrameRun>, startIdx: Int, endIdx: Int, chordId: Int) {
            val last = target.lastOrNull()
            if (last != null && last.chordId == chordId) {
                target[target.lastIndex] = last.copy(endIdx = endIdx)
            } else {
                target.add(FrameRun(startIdx, endIdx, chordId))
            }
        }

        private fun absorbGlitchRuns(rawIds: IntArray, start: Int, end: Int): ArrayList<FrameRun> {
            var runs = ArrayList<FrameRun>()
            for (i in start until end) {
                appendMergedRun(runs, i, i + 1, rawIds[i])
            }

            // 짧은 튐(MIN_SEGMENT_FRAMES 미만)을 충분한 길이의 인접 구간으로 흡수하고,
            // 같은 코드가 맞닿은 런을 압축하는 패스를 수렴할 때까지 반복한다.
            while (runs.size >= 2) {
                val nextIds = IntArray(runs.size) { runs[it].chordId }
                var changed = false
                for (i in runs.indices) {
                    val cur = runs[i]
                    if (cur.length >= MIN_SEGMENT_FRAMES) continue
                    val left = runs.getOrNull(i - 1)
                    val right = runs.getOrNull(i + 1)
                    val leftLong = left != null && left.length >= MIN_SEGMENT_FRAMES
                    val rightLong = right != null && right.length >= MIN_SEGMENT_FRAMES
                    if (!leftLong && !rightLong) continue
                    val targetId = when {
                        left != null && right != null && left.chordId == right.chordId -> left.chordId
                        leftLong && rightLong -> if (left.length >= right.length) left.chordId else right.chordId
                        leftLong -> left.chordId
                        else -> right!!.chordId
                    }
                    if (targetId != cur.chordId) {
                        nextIds[i] = targetId
                        changed = true
                    }
                }
                if (!changed) break
                val merged = ArrayList<FrameRun>(runs.size)
                for (i in runs.indices) {
                    val run = runs[i]
                    appendMergedRun(merged, run.startIdx, run.endIdx, nextIds[i])
                }
                runs = merged
            }
            return runs
        }

        private fun runsToSegments(
            runs: List<FrameRun>,
            frameCount: Int,
            totalAudioFrames: Long,
        ): List<ChordSegment> {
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
