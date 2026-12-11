package com.bandmr.app.separation

import android.util.Log
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.Closeable
import java.io.File

/**
 * GGUF 스템 분리기의 청크 처리와 WAV 기록. Vulkan 오류 시 엔진을 닫고 CPU로 재시도한다.
 * [ChunkEngine.planar]가 거짓이면 BS-Roformer의 스테레오 인터리브 레이아웃을 사용한다.
 */
internal class GgufSeparator(
    private val openEngine: (File, ExecutionBackend) -> ChunkEngine,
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
        // Vulkan 열기 자체를 마커 안에서 시도한다. 사전 조회도 드라이버를 초기화한다.
        gpuAvailable = true,
        gpuAttemptMarker = gpuAttemptMarker,
        isCancelled = isCancelled,
        onFallback = { error ->
            runCatching { Log.w(TAG, "Vulkan 분리 실패, CPU로 폴백합니다: ${error.message}", error) }
            outDir.deleteRecursively()
            onProgress(0f, "CPU로 전환 중…")
        },
        runOn = { backend ->
            openEngine(modelFile, backend).use { engine ->
                require(engine.numStems == config.stemOrder.size) {
                    "모델 스템 수(${engine.numStems})가 설정(${config.stemOrder.size})과 다릅니다"
                }
                require(engine.sampleRate == config.sampleRate) {
                    "모델 샘플레이트(${engine.sampleRate}Hz)가 파이프라인(${config.sampleRate}Hz)과 다릅니다"
                }
                separateStemChunks(
                    backend, config, inputWav, outDir, segmentSamples, onProgress, isCancelled,
                    planar = engine.planar, infer = engine::processChunk,
                )
            }
        },
    )

    internal companion object {
        private const val TAG = "GgufSeparator"
        fun create(tier: Tier): GgufSeparator = when (tier.runtime) {
            ModelRuntime.GGML_BS_ROFORMER -> GgufSeparator(BsRoformerNative::openEngine)
            ModelRuntime.GGML_DEMUCS -> GgufSeparator({ file, backend ->
                DemucsGgufNative.openEngine(file, backend, tier.segmentSamples)
            })
            ModelRuntime.ONNX -> error("ONNX 모델은 GGUF 엔진으로 실행할 수 없습니다")
        }
    }
}
