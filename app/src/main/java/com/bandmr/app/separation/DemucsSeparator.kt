package com.bandmr.app.separation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtProvider
import ai.onnxruntime.OrtSession
import android.util.Log
import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.Stem
import java.io.Closeable
import java.io.File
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
        val sr = config.sampleRate
        val nStems = config.stemOrder.size
        val fade = seg / FADE_DIVISOR
        val hop = seg - fade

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
            val inPlanar = FloatArray(2 * seg)
            val outArr = FloatArray(nStems * 2 * seg)
            val readShorts = ShortArray(seg * 2)
            val tmpL = FloatArray(seg)
            val tmpR = FloatArray(seg)
            val shortBuf = ShortArray(seg * 2)
            var chunkIdx = 0
            val inputName = session.inputNames.iterator().next()

            WavReader(inputWav).use { reader ->
                require(reader.sampleRate == sr && reader.channels == 2) {
                    "분리 입력은 ${sr}Hz 스테레오 WAV여야 합니다 (got ${reader.sampleRate}Hz/${reader.channels}ch)"
                }
                val totalFrames = reader.totalFrames
                var written = 0L
                for (chunk in chunkPlan(totalFrames, seg)) {
                    // 취소는 오류가 아니므로 CancellationException으로 전파한다
                    // (SeparationService가 Idle 상태로 정리하고 UI에 오류를 띄우지 않음)
                    if (isCancelled()) throw java.util.concurrent.CancellationException("사용자가 취소했습니다")
                    val len = reader.read(chunk.pos, readShorts, chunk.len)
                    if (len == 0) break
                    // 헤더가 알리는 길이보다 파일이 짧으면(잘린 WAV) 읽힌 만큼만 기록하고 끝낸다
                    val truncated = len < chunk.len
                    val isLast = chunk.isLast || truncated
                    interleavedS16ToPlanar(readShorts, len, seg, inPlanar)

                    // ---- 추론 ----
                    var outCount = 0
                    OnnxTensor.createTensor(
                        env, FloatBuffer.wrap(inPlanar), longArrayOf(1, 2, seg.toLong())
                    ).use { tensor ->
                        session.run(mapOf(inputName to tensor)).use { results ->
                            val outTensor = results.get(0) as OnnxTensor
                            val fb = outTensor.floatBuffer
                            fb.rewind()
                            outCount = minOf(outArr.size, fb.remaining())
                            fb.get(outArr, 0, outCount)
                        }
                    }

                    // 마지막 추론 중 취소되면 다음 청크의 시작 검사가 없다.
                    if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                    if (backend == ExecutionBackend.GPU && (outCount < outArr.size || !isAllFinite(outArr, outCount))) {
                        throw IllegalStateException("GPU 추론 출력이 비정상입니다 (count=$outCount/${outArr.size})")
                    }

                    // ---- 오버랩-애드 기록 ----
                    // 출력 텐서 레이아웃은 [stem][channel][seg] 이므로 stride는 len이 아니라 seg.
                    val writable = if (isLast) len else chunk.writable
                    for ((stem, writer) in writers) {
                        val si = stemIndex.getValue(stem)
                        val baseL = si * 2 * seg
                        val baseR = baseL + seg
                        val co = si * 2 * fade
                        for (j in 0 until writable) {
                            var vl = 0f
                            var vr = 0f
                            if (j < len) {
                                val w = weightAt(j, len, chunkIdx == 0, isLast, fade)
                                vl = outArr[baseL + j] * w
                                vr = outArr[baseR + j] * w
                            }
                            if (chunkIdx > 0 && j < fade) {
                                vl += carry[co + j]
                                vr += carry[co + fade + j]
                            }
                            tmpL[j] = vl
                            tmpR[j] = vr
                        }
                        if (!isLast && len > hop) {
                            // 다음 구간과 겹치는 영역은 가중치 적용 후 캐리로 보관
                            for (j in hop until len) {
                                val w = weightAt(j, len, chunkIdx == 0, false, fade)
                                carry[co + (j - hop)] = outArr[baseL + j] * w
                                carry[co + fade + (j - hop)] = outArr[baseR + j] * w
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
            closeWriters(writers.values, rethrow = completed)
        }
        if (isCancelled()) throw java.util.concurrent.CancellationException("사용자가 취소했습니다")
        return writers.keys.associateWith { File(outDir, "${it.fileName}.wav") }
    }

    internal companion object {
        private const val TAG = "DemucsSeparator"
        internal const val FADE_DIVISOR = 4
        private const val INTRA_OP_THREADS = 4

        internal fun isWebGpuAvailable(): Boolean = runCatching {
            OrtProvider.WEBGPU in OrtEnvironment.getAvailableProviders()
        }.getOrDefault(false)

        /**
         * GPU 실행이 가능하면 먼저 시도하고, 취소 외의 오류가 나면 GPU 리소스가 닫힌 뒤 CPU로 재실행한다.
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
            return try {
                runCatching { gpuAttemptMarker?.createNewFile() }
                try {
                    runOn(ExecutionBackend.GPU)
                } finally {
                    gpuAttemptMarker?.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (t !is Exception && t !is UnsatisfiedLinkError) throw t
                if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                onFallback(t)
                runOn(ExecutionBackend.CPU)
            }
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

        internal fun isAllFinite(values: FloatArray, count: Int = values.size): Boolean {
            var i = 0
            while (i < count) {
                if (!values[i].isFinite()) return false
                i++
            }
            return true
        }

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
