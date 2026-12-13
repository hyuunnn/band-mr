package com.bandmr.app.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.util.Log
import com.bandmr.app.data.Stem
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.util.concurrent.CancellationException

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
 * [preferGpu]=true이고 기기에서 WebGPU(Vulkan) EP가 지원되면 GPU를 먼저 시도한다.
 * 세션 생성·추론 오류나 출력 비정상(NaN/Inf) 시 GPU 세션을 닫고 부분 파일을 지운 뒤 CPU로 폴백한다.
 *
 * GPU 드라이버가 네이티브에서 죽거나 멈추면 예외가 오지 않고 프로세스가 끝나 폴백할 기회가 없다.
 * 그래서 GPU를 시도하는 동안 [separate]의 `gpuAttemptMarker` 파일을 두고, 다음 분리가
 * [gpuCrashedLastTime]으로 남은 표시를 보고 GPU를 끈다.
 */
class DemucsSeparator {

    internal enum class ExecutionBackend(val stageSuffix: String) {
        CPU(""),
        GPU(" (GPU)"),
    }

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
    ): Map<Stem, File> = runWithGpuFallback(
        preferGpu = preferGpu,
        gpuAvailable = isWebGpuAvailable(),
        gpuAttemptMarker = gpuAttemptMarker,
        isCancelled = isCancelled,
        onFallback = { error ->
            Log.w(TAG, "WebGPU 분리 실패, CPU로 폴백합니다: ${error.message}", error)
            outDir.deleteRecursively()
            onProgress(0f, "CPU로 전환 중…")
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

        /**
         * GPU 실행 실패 시 리소스를 닫고 CPU로 재시도한다. 사용자 취소와 WAV 입출력 오류는 그대로 전파한다.
         * GPU·CPU 세션을 동시에 열지 않기 위해 [runOn]은 호출이 끝날 때 자체 세션을 닫아야 한다.
         * [gpuAttemptMarker]는 GPU 실행 동안만 존재한다. 성공·폴백·취소 어느 쪽이든 지운다.
         */
        internal fun <T> runWithGpuFallback(
            preferGpu: Boolean,
            gpuAvailable: Boolean,
            isCancelled: () -> Boolean,
            onFallback: (Throwable) -> Unit,
            gpuAttemptMarker: File? = null,
            runOn: (ExecutionBackend) -> T,
        ): T {
            if (!preferGpu || !gpuAvailable) return runOn(ExecutionBackend.CPU)

            fun retryOnCpu(error: Throwable): T {
                if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                onFallback(error)
                // 부분 파일을 정리하는 동안 취소됐다면 새 엔진을 열지 않는다.
                if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                return runOn(ExecutionBackend.CPU)
            }

            // 표시를 남기지 못하면 드라이버 충돌을 감지할 수 없으므로 CPU로 전환한다.
            try {
                gpuAttemptMarker?.createNewFile()
            } catch (e: IOException) {
                return retryOnCpu(e)
            } catch (e: SecurityException) {
                return retryOnCpu(e)
            }

            val failure = try {
                return runOn(ExecutionBackend.GPU)
            } catch (t: Throwable) {
                if (t is CancellationException || t is IOException) throw t
                if (t !is Exception && t !is UnsatisfiedLinkError) throw t
                t
            } finally {
                gpuAttemptMarker?.delete()
            }
            return retryOnCpu(failure)
        }

        /**
         * 지난 GPU 분리가 [marker]를 지우지 못하고 끝났으면(프로세스가 죽었으면) GPU 설정을 끄고
         * true를 반환한다. 사용자가 설정에서 다시 켜면 다음 분리에서 GPU를 한 번 더 시도한다.
         * 설정 저장이 실패해도 이번 분리는 CPU로 진행하고, 표시를 남겨 다음 분리에서 다시 끈다.
         */
        internal suspend fun gpuCrashedLastTime(marker: File, disableGpu: suspend () -> Unit): Boolean {
            if (!marker.exists()) return false
            try {
                disableGpu()
                marker.delete()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
            return true
        }
    }
}
