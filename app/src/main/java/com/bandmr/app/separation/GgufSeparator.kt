package com.bandmr.app.separation

import android.util.Log
import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException

/**
 * GGUF 스템 분리기의 청크 처리와 WAV 기록. Vulkan 오류 시 엔진을 닫고 CPU로 재시도한다.
 * [ChunkEngine.planar]가 거짓이면 BS-Roformer의 스테레오 인터리브 레이아웃을 사용한다.
 */
internal class GgufSeparator(
    private val openEngine: (File, ExecutionBackend) -> ChunkEngine,
    private val gpuAvailable: () -> Boolean = BsRoformerNative::isVulkanAvailable,
) {
    internal interface ChunkEngine : Closeable {
        val numStems: Int
        val sampleRate: Int
        val planar: Boolean get() = false
        fun processChunk(input: FloatArray, output: FloatArray): Int
    }

    fun separate(
        modelFile: File,
        config: ModelConfig,
        inputWav: File,
        outDir: File,
        segmentSamples: Int,
        preferGpu: Boolean = true,
        gpuAttemptMarker: File? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Map<Stem, File> = DemucsSeparator.runWithGpuFallback(
        preferGpu = preferGpu,
        gpuAvailable = gpuAvailable(),
        gpuAttemptMarker = gpuAttemptMarker,
        isCancelled = isCancelled,
        onFallback = { error ->
            runCatching { Log.w(TAG, "Vulkan 분리 실패, CPU로 폴백합니다: ${error.message}", error) }
            outDir.deleteRecursively()
            onProgress(0f, "CPU로 전환 중…")
        },
        runOn = { backend ->
            openEngine(modelFile, backend).use { engine ->
                runSeparation(engine, backend, config, inputWav, outDir, segmentSamples, onProgress, isCancelled)
            }
        },
    )

    private fun runSeparation(
        engine: ChunkEngine,
        backend: ExecutionBackend,
        config: ModelConfig,
        inputWav: File,
        outDir: File,
        seg: Int,
        onProgress: (Float, String) -> Unit,
        isCancelled: () -> Boolean,
    ): Map<Stem, File> {
        val sr = config.sampleRate
        val nStems = config.stemOrder.size
        require(engine.numStems == nStems) {
            "모델 스템 수(${engine.numStems})가 설정($nStems)과 다릅니다"
        }
        require(engine.sampleRate == sr) {
            "모델 샘플레이트(${engine.sampleRate}Hz)가 파이프라인(${sr}Hz)과 다릅니다"
        }

        val fade = seg / DemucsSeparator.FADE_DIVISOR
        val hop = seg - fade

        val planar = engine.planar
        val stride = if (planar) 1 else 2
        val rightOffset = if (planar) seg else 1

        outDir.mkdirs()
        val stemIndex = HashMap<Stem, Int>()
        config.stemOrder.forEachIndexed { idx, name ->
            Stem.fromFileName(name)?.let { stemIndex[it] = idx }
        }
        require(stemIndex.isNotEmpty()) { "모델 출력에 유효한 스템이 없습니다" }

        val writers = LinkedHashMap<Stem, WavWriter>()
        var completed = false
        try {
            Stem.entries.forEach { stem ->
                if (stem !in stemIndex) return@forEach
                writers[stem] = WavWriter.create(File(outDir, "${stem.fileName}.wav"), sr)
            }

            // 이전 구간 꼬리(fade 샘플) 보관용: [stem][L/R][fade]
            val carry = FloatArray(nStems * 2 * fade)
            val input = FloatArray(2 * seg)
            val outArr = FloatArray(nStems * 2 * seg)
            val readShorts = ShortArray(seg * 2)
            val tmpL = FloatArray(seg)
            val tmpR = FloatArray(seg)
            val shortBuf = ShortArray(seg * 2)
            var chunkIdx = 0

            WavReader(inputWav).use { reader ->
                require(reader.sampleRate == sr && reader.channels == 2) {
                    "분리 입력은 ${sr}Hz 스테레오 WAV여야 합니다 (got ${reader.sampleRate}Hz/${reader.channels}ch)"
                }
                val totalFrames = reader.totalFrames
                var written = 0L
                for (chunk in DemucsSeparator.chunkPlan(totalFrames, seg)) {
                    if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                    val len = reader.read(chunk.pos, readShorts, chunk.len)
                    if (len == 0) break
                    val truncated = len < chunk.len
                    val isLast = chunk.isLast || truncated
                    if (planar) {
                        DemucsSeparator.interleavedS16ToPlanar(readShorts, len, seg, input)
                    } else {
                        interleavedS16ToFloat(readShorts, len, seg, input)
                    }

                    val outCount = engine.processChunk(input, outArr)

                    if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                    if (outCount != outArr.size || !DemucsSeparator.isAllFinite(outArr)) {
                        throw IllegalStateException("${backend.name} 추론 출력이 비정상입니다 (count=$outCount/${outArr.size})")
                    }

                    val writable = if (isLast) len else chunk.writable
                    for ((stem, writer) in writers) {
                        val si = stemIndex.getValue(stem)
                        val base = si * 2 * seg
                        val co = si * 2 * fade
                        for (j in 0 until writable) {
                            var vl = 0f
                            var vr = 0f
                            if (j < len) {
                                val w = DemucsSeparator.weightAt(j, len, chunkIdx == 0, isLast, fade)
                                vl = outArr[base + j * stride] * w
                                vr = outArr[base + j * stride + rightOffset] * w
                            }
                            if (chunkIdx > 0 && j < fade) {
                                vl += carry[co + j]
                                vr += carry[co + fade + j]
                            }
                            tmpL[j] = vl
                            tmpR[j] = vr
                        }
                        if (!isLast && len > hop) {
                            for (j in hop until len) {
                                val w = DemucsSeparator.weightAt(j, len, chunkIdx == 0, false, fade)
                                carry[co + (j - hop)] = outArr[base + j * stride] * w
                                carry[co + fade + (j - hop)] = outArr[base + j * stride + rightOffset] * w
                            }
                        }
                        var f = 0
                        while (f < writable) {
                            shortBuf[f * 2] = DspChain.clampShort(tmpL[f])
                            shortBuf[f * 2 + 1] = DspChain.clampShort(tmpR[f])
                            f++
                        }
                        writer.writeShorts(shortBuf, writable * 2)
                    }

                    written += writable
                    chunkIdx++
                    onProgress((written.toFloat() / totalFrames).coerceIn(0f, 1f), "분리 중${backend.stageSuffix}… ${chunkIdx}구간")
                    if (truncated) break
                }
            }
            completed = true
        } finally {
            DemucsSeparator.closeWriters(writers.values, rethrow = completed)
        }
        if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
        return writers.keys.associateWith { File(outDir, "${it.fileName}.wav") }
    }

    internal companion object {
        private const val TAG = "GgufSeparator"
        fun create(tier: Tier): GgufSeparator = when (tier.runtime) {
            ModelRuntime.GGML_BS_ROFORMER -> GgufSeparator(BsRoformerNative::openEngine)
            ModelRuntime.GGML_DEMUCS -> GgufSeparator({ file, backend ->
                DemucsGgufNative.openEngine(file, backend, tier.segmentSamples)
            })
            ModelRuntime.ONNX -> error("ONNX 모델은 GGUF 엔진으로 실행할 수 없습니다")
        }

        /**
         * interleaved stereo s16 → interleaved stereo float [L0, R0, ...].
         * [frames] 이후는 0 패딩(마지막 청크).
         */
        internal fun interleavedS16ToFloat(
            src: ShortArray,
            frames: Int,
            seg: Int,
            dst: FloatArray,
        ) {
            java.util.Arrays.fill(dst, 0f)
            val samples = minOf(frames, seg) * 2
            var i = 0
            while (i < samples) {
                dst[i] = src[i] / 32768f
                i++
            }
        }
    }
}
