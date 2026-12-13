package com.bandmr.app.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.util.Log
import com.bandmr.app.data.Stem
import java.io.Closeable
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
        internal const val FADE_DIVISOR = 4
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

        internal fun isAllFinite(values: FloatArray): Boolean = values.all { it.isFinite() }

        /**
         * 전부 닫은 뒤 첫 닫기 실패를 던진다. 닫기 실패(남은 버퍼 flush·헤더 패치)를 삼키면
         * 잘린 스템이 분리 완료로 확정된다. 앞선 예외가 있으면([rethrow]=false) 그 예외를 가리지 않는다.
         */
        internal fun closeWriters(writers: Collection<Closeable>, rethrow: Boolean) {
            val failure = writers.mapNotNull { runCatching { it.close() }.exceptionOrNull() }.firstOrNull()
            if (rethrow && failure != null) throw failure
        }

        /** [chunkPlan]의 한 걸음. [pos]에서 [len]프레임을 읽어 [writable]프레임을 기록한다 */
        internal data class Chunk(
            val pos: Long,
            val len: Int,
            val writable: Int,
            val isLast: Boolean,
        )

        /**
         * 오버랩-애드 루프가 밟을 청크 순서. 루프와 테스트가 **같은 표**를 보게 하려고 분리했다.
         *
         * **기록 길이(writable)의 합은 [totalFrames]와 정확히 같아야 한다.** 어긋나면 스템이
         * 원본보다 길어져 AI ON 재생 길이가 AI OFF와 달라지고(StemWavSet이 가장 긴 스템을
         * 길이로 쓴다) 내보낸 파일도 함께 늘어난다.
         *
         * 예전 구현은 두 곳에서 초과 기록을 했다.
         *  - 남은 전체를 읽은 청크(`pos + len >= totalFrames`) 뒤에도 `pos += hop`이 아직
         *    끝보다 앞이면 루프가 한 바퀴 더 돌아 꼬리를 fade만큼 **다시 썼다**. 실기기 실측:
         *    3분35초 곡(9,486,336프레임)을 262144프레임 구간으로 분리하면 9,551,872프레임(+1.49초)이
         *    나오고 마지막 약 1.1초가 중복 재생됐다. 길이·세그먼트 조합에 따라 약 1/3의 곡에서 발생
         *  - 마지막 청크를 `maxOf(len, fade)`로 기록해 남은 프레임이 fade보다 적으면 곡 끝을
         *    넘겼다. 그 구간의 캐리는 0 패딩된 입력에서 나온 것이라 버려야 한다
         *
         * 그래서 마지막 청크는 읽은 만큼만 기록하고 거기서 멈춘다.
         */
        internal fun chunkPlan(totalFrames: Long, seg: Int): List<Chunk> {
            val fade = seg / FADE_DIVISOR
            val hop = seg - fade
            val plan = ArrayList<Chunk>()
            var pos = 0L
            while (pos < totalFrames) {
                val len = minOf(seg.toLong(), totalFrames - pos).toInt()
                val isLast = pos + len >= totalFrames
                plan += Chunk(pos, len, if (isLast) len else hop, isLast)
                if (isLast) break
                pos += hop
            }
            return plan
        }

        /**
         * interleaved stereo s16 → 모델 입력 planar float [L(seg) | R(seg)].
         * [frames] 이후는 0 패딩(마지막 청크).
         */
        internal fun interleavedS16ToPlanar(
            src: ShortArray,
            frames: Int,
            seg: Int,
            dst: FloatArray,
        ) {
            java.util.Arrays.fill(dst, 0f)
            var i = 0
            while (i < frames) {
                dst[i] = src[i * 2] / 32768f
                dst[seg + i] = src[i * 2 + 1] / 32768f
                i++
            }
        }

        /**
         * 크로스페이드 가중치.
         *  - 첫 구간: 램프인 없음(1로 시작)
         *  - 마지막 구간: 램프아웃 없음(1로 끝남)
         *  - 중간 구간: 앞뒤 [fade] 샘플씩 선형 램프 — 인접 구간 가중치 합 = 1
         */
        internal fun weightAt(j: Int, len: Int, isFirst: Boolean, isLast: Boolean, fade: Int): Float {
            if (fade == 0) return 1f
            var w = 1f
            if (!isFirst && j < fade) w *= j.toFloat() / fade
            if (!isLast) {
                val dEnd = len - 1 - j
                if (dEnd < fade) w *= dEnd.toFloat() / fade
            }
            return w.coerceIn(0f, 1f)
        }
    }
}
