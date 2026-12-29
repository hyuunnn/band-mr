package com.bandmr.app.separation

import android.util.Log
import com.bandmr.app.data.GpuMethod
import com.bandmr.app.data.Stem
import java.io.Closeable
import java.io.File

/** ggml 실행 백엔드. [nativeId]는 네이티브 `GgufBackendKind`와 같은 값이다. */
internal enum class GgufBackend(val nativeId: Int) {
    CPU(0),
    VULKAN(1),
    OPENCL(2),
    HEXAGON(3),
}

/**
 * GGUF 스템 분리기의 청크 처리와 WAV 기록. GPU 가속이 켜져 있으면 [gpuBackend]로만 실행하고,
 * 실패하면 엔진을 닫고 부분 파일을 지운 뒤 [GpuSeparationException]으로 끝낸다.
 * [ChunkEngine.planar]가 거짓이면 BS-Roformer의 스테레오 인터리브 레이아웃을 사용한다.
 */
internal class GgufSeparator(
    internal val gpuBackend: GgufBackend = GgufBackend.VULKAN,
    private val openEngine: (File, GgufBackend) -> ChunkEngine,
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
        prepareGpu: () -> Unit = {},
        onProgress: (Float, String) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Map<Stem, File> = runOnSelectedBackend(
        preferGpu = preferGpu,
        // GPU 열기 자체를 마커 안에서 시도한다. 사전 조회도 드라이버를 초기화한다.
        gpuAvailable = true,
        gpuAttemptMarker = gpuAttemptMarker,
        isCancelled = isCancelled,
        onGpuFailure = { error ->
            runCatching { Log.w(TAG, "$gpuBackend 분리 실패: ${error.message}", error) }
            outDir.deleteRecursively()
        },
        runOn = { backend ->
            val engineBackend = if (backend == ExecutionBackend.GPU) gpuBackend else GgufBackend.CPU
            val displayBackend = if (backend == ExecutionBackend.GPU && gpuBackend == GgufBackend.HEXAGON) {
                ExecutionBackend.NPU
            } else {
                backend
            }
            if (backend == ExecutionBackend.GPU) prepareGpu()
            openEngine(modelFile, engineBackend).use { engine ->
                require(engine.numStems == config.stemOrder.size) {
                    "모델 스템 수(${engine.numStems})가 설정(${config.stemOrder.size})과 다릅니다"
                }
                require(engine.sampleRate == config.sampleRate) {
                    "모델 샘플레이트(${engine.sampleRate}Hz)가 파이프라인(${config.sampleRate}Hz)과 다릅니다"
                }
                separateStemChunks(
                    displayBackend, config, inputWav, outDir, segmentSamples, onProgress, isCancelled,
                    planar = engine.planar, infer = engine::processChunk,
                )
            }
        },
    )

    internal companion object {
        private const val TAG = "GgufSeparator"

        /**
         * [method]를 그대로 가속 백엔드로 쓴다. 모델에 맞춰 다른 방식으로 바꾸지 않는다.
         * OpenCL·Hexagon NPU로 실행할 수 없는 모델은 호출 전에 [gpuMethodBlocker]로 걸러 낸다.
         */
        fun create(tier: Tier, method: GpuMethod): GgufSeparator {
            val gpuBackend = when (method) {
                GpuMethod.VULKAN -> GgufBackend.VULKAN
                GpuMethod.OPENCL -> GgufBackend.OPENCL
                GpuMethod.HEXAGON -> GgufBackend.HEXAGON
            }
            return when (tier.runtime) {
                ModelRuntime.GGML_BS_ROFORMER -> GgufSeparator(gpuBackend, BsRoformerNative::openEngine)
                ModelRuntime.GGML_DEMUCS -> GgufSeparator(gpuBackend) { file, backend ->
                    DemucsGgufNative.openEngine(file, backend, tier.segmentSamples)
                }
                ModelRuntime.ONNX -> error("ONNX 모델은 GGUF 엔진으로 실행할 수 없습니다")
            }
        }
    }
}
