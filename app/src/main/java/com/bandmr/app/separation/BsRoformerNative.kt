package com.bandmr.app.separation

/**
 * `BSRoformer.cpp` + `ggml` (Vulkan / CPU) JNI 브리지.
 *
 * 네이티브 라이브러리(`libbsroformer_jni.so`)는 Android `arm64-v8a` 빌드에서만 존재하므로
 * JVM 단위 테스트에서도 안전하게 참조할 수 있도록 로딩 실패를 지연 보고한다.
 */
internal object BsRoformerNative {
    private val loadError: Throwable? = try {
        System.loadLibrary("bsroformer_jni")
        null
    } catch (t: Throwable) {
        t
    }

    fun isVulkanAvailable(): Boolean {
        if (loadError != null) return false
        return runCatching { nativeIsVulkanAvailable() }.getOrDefault(false)
    }

    fun open(modelPath: String, useGpu: Boolean, numThreads: Int): Long {
        loadError?.let { throw UnsatisfiedLinkError("libbsroformer_jni 로드 실패: ${it.message}") }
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
