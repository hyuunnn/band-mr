package com.bandmr.app.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.util.Log
import com.bandmr.app.data.Stem
import java.io.File
import java.nio.FloatBuffer

/**
 * Demucs ONNX 모델로 스템 분리.
 * 입력: MixCache와 동일한 44.1kHz 스테레오 PCM16 WAV / 출력: 스템별 WAV + 오버랩 크로스페이드.
 *
 * htdemucs / htdemucs_6s / SCNet-Roformer는 모델 내부에서 STFT를 하므로
 * 파형은 raw [-1,1] 값을 그대로 넣는다. 입출력은 [1,2,seg] → [1,S,2,seg].
 * 첫 구간은 램프인, 마지막 구간은 램프아웃을 생략한다(곡 시작/끝 페이드 방지).
 *
 * ONNX 세션은 [separate] 호출마다 열고 닫는다(캐시 금지). ORT 아레나가 수 GB 네이티브 힙을
 * 잡고 OS에 반환하지 않아서, 세션을 살려두면 분리 후에도 메모리가 그대로 유지된다.
 * 세션 오픈은 1초 남짓이고 분리는 곡당 수 분이므로 재사용 이득이 없다.
 *
 * [preferGpu]=true이면 WebGPU(Vulkan) EP로만 실행한다.
 * 세션 생성·추론 오류나 출력 비정상(NaN/Inf) 시 GPU 세션을 닫고 부분 파일을 지운 뒤 [GpuSeparationException]으로 끝낸다.
 * CPU로 넘기지 않으며, CPU 실행은 [separate]의 `preferGpu`가 거짓일 때만 한다.
 *
 * GPU 드라이버가 네이티브에서 죽거나 멈추면 예외가 오지 않고 프로세스가 끝난다.
 * 그래서 GPU를 시도하는 동안 [separate]의 `gpuAttemptMarker` 파일을 두고, 앱을 다시 열 때(또는
 * 시작 저장이 실패했으면 다음 분리에서) [gpuCrashedLastTime]으로 남은 표시를 보고 GPU를 끈다.
 */
class DemucsSeparator {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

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
    ): Map<Stem, File> = runOnSelectedBackend(
        preferGpu = preferGpu,
        gpuAvailable = isWebGpuAvailable(),
        gpuAttemptMarker = gpuAttemptMarker,
        isCancelled = isCancelled,
        onGpuFailure = { error ->
            Log.w(TAG, "WebGPU 분리 실패: ${error.message}", error)
            outDir.deleteRecursively()
        },
        runOn = { backend ->
            runWithSession(backend, modelFile, config, inputWav, outDir, segmentSamples, onProgress, isCancelled)
        },
    )

    private fun runWithSession(
        backend: ExecutionBackend,
        modelFile: File,
        config: ModelConfig,
        inputWav: File,
        outDir: File,
        segmentSamples: Int,
        onProgress: (Float, String) -> Unit,
        isCancelled: () -> Boolean,
    ): Map<Stem, File> =
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(INTRA_OP_THREADS)
            if (backend == ExecutionBackend.GPU) {
                opts.addWebGPU(emptyMap())
            }
            env.createSession(modelFile.absolutePath, opts).use { session ->
                runSeparation(session, backend, config, inputWav, outDir, segmentSamples, onProgress, isCancelled)
            }
        }

    private fun runSeparation(
        session: OrtSession,
        backend: ExecutionBackend,
        config: ModelConfig,
        inputWav: File,
        outDir: File,
        seg: Int,
        onProgress: (Float, String) -> Unit,
        isCancelled: () -> Boolean,
    ): Map<Stem, File> {
        val inputName = session.inputNames.first()
        val inputShape = longArrayOf(1, 2, seg.toLong())
        return separateStemChunks(
            backend, config, inputWav, outDir, seg, onProgress, isCancelled, planar = true,
        ) { input, output ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), inputShape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { results ->
                    val floats = (results.get(0) as OnnxTensor).floatBuffer
                    floats.rewind()
                    val count = floats.remaining()
                    if (count == output.size) floats.get(output)
                    count
                }
            }
        }
    }

    internal companion object {
        private const val TAG = "DemucsSeparator"
        private const val INTRA_OP_THREADS = 4

        internal fun isWebGpuAvailable(): Boolean = runCatching {
            OrtProvider.WEBGPU in OrtEnvironment.getAvailableProviders()
        }.getOrDefault(false)
    }
}
