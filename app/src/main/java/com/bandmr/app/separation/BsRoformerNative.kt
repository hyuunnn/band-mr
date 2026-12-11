package com.bandmr.app.separation

import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.File

/**
 * `BSRoformer.cpp` + `ggml` (Vulkan / CPU) JNI 브리지.
 *
 * 네이티브 라이브러리(`libbsroformer_jni.so`)는 Android `arm64-v8a` 빌드에서만 존재하므로
 * JVM 단위 테스트에서도 안전하게 참조할 수 있도록 로딩 실패를 지연 보고한다.
 */
internal object BsRoformerNative {
    private const val CPU_THREADS = 4

    fun openEngine(file: File, backend: ExecutionBackend): GgufSeparator.ChunkEngine {
        val handle = open(file.absolutePath, backend == ExecutionBackend.GPU, CPU_THREADS)
        return Engine(handle)
    }

    private class Engine(private var handle: Long) : GgufSeparator.ChunkEngine {
        override val numStems = getNumStems(handle)
        override val sampleRate = getSampleRate(handle)

        override fun processChunk(input: FloatArray, output: FloatArray): Int {
            check(handle != 0L) { "BS-Roformer 엔진이 이미 닫혔습니다" }
            return BsRoformerNative.processChunk(handle, input, output)
        }

        override fun close() {
            val owned = handle
            handle = 0L
            close(owned)
        }
    }

    fun isVulkanAvailable(): Boolean {
        return runCatching {
            GgufNativeLibrary.ensureLoaded()
            nativeIsVulkanAvailable()
        }.getOrDefault(false)
    }

    fun open(modelPath: String, useGpu: Boolean, numThreads: Int): Long {
        GgufNativeLibrary.ensureLoaded()
        val handle = nativeOpen(modelPath, useGpu, numThreads)
        check(handle != 0L) { "BS-Roformer 네이티브 엔진을 열지 못했습니다" }
        return handle
    }

    fun getNumStems(handle: Long): Int = nativeGetNumStems(handle)

    fun getSampleRate(handle: Long): Int = nativeGetSampleRate(handle)

    fun processChunk(handle: Long, inputInterleaved: FloatArray, outputStems: FloatArray): Int =
        nativeProcessChunk(handle, inputInterleaved, outputStems)

    fun close(handle: Long) {
        if (handle != 0L) nativeClose(handle)
    }

    @JvmStatic
    private external fun nativeIsVulkanAvailable(): Boolean

    @JvmStatic
    private external fun nativeOpen(modelPath: String, useGpu: Boolean, numThreads: Int): Long

    @JvmStatic
    private external fun nativeGetNumStems(handle: Long): Int

    @JvmStatic
    private external fun nativeGetSampleRate(handle: Long): Int

    @JvmStatic
    private external fun nativeProcessChunk(
        handle: Long,
        inputInterleaved: FloatArray,
        outputStems: FloatArray,
    ): Int

    @JvmStatic
    private external fun nativeClose(handle: Long)
}

/** Both backends share the same native library and Vulkan shader binaries. */
internal object GgufNativeLibrary {
    private val loadResult = runCatching { System.loadLibrary("bsroformer_jni") }

    fun ensureLoaded() {
        loadResult.getOrThrow()
    }
}
