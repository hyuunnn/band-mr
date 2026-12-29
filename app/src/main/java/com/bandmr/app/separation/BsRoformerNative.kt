package com.bandmr.app.separation

import android.content.Context
import android.os.Build
import java.io.File

/**
 * `BSRoformer.cpp` + `ggml` (Hexagon NPU / OpenCL / Vulkan / CPU) JNI 브리지.
 *
 * 네이티브 라이브러리(`libbsroformer_jni.so`)는 Android `arm64-v8a` 빌드에서만 존재하므로
 * JVM 단위 테스트에서도 안전하게 참조할 수 있도록 로딩 실패를 지연 보고한다.
 */
internal object BsRoformerNative {
    private const val CPU_THREADS = 4

    fun openEngine(file: File, backend: GgufBackend): GgufSeparator.ChunkEngine {
        GgufNativeLibrary.ensureLoaded()
        val handle = nativeOpen(file.absolutePath, backend.nativeId, CPU_THREADS)
        check(handle != 0L) { "BS-Roformer 네이티브 엔진을 열지 못했습니다" }
        return Engine(handle)
    }

    private class Engine(private var handle: Long) : GgufSeparator.ChunkEngine {
        override val numStems = nativeGetNumStems(handle)
        override val sampleRate = nativeGetSampleRate(handle)

        override fun processChunk(input: FloatArray, output: FloatArray): Int {
            check(handle != 0L) { "BS-Roformer 엔진이 이미 닫혔습니다" }
            return nativeProcessChunk(handle, input, output)
        }

        override fun close() {
            val owned = handle
            handle = 0L
            if (owned != 0L) nativeClose(owned)
        }
    }

    @JvmStatic
    private external fun nativeOpen(modelPath: String, backend: Int, numThreads: Int): Long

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

/** Both GGUF engines (BS-Roformer, Demucs) share the same native library. */
internal object GgufNativeLibrary {
    private val loadResult = runCatching { System.loadLibrary("bsroformer_jni") }

    fun ensureLoaded() {
        loadResult.getOrThrow()
    }

    /**
     * 이 기기에서 ggml OpenCL 백엔드를 쓸 수 있는지. 퀄컴 칩셋이 아니면 드라이버를 열지 않는다.
     * 장치 조회만 하므로 커널 컴파일 같은 실행 중 실패는 분리를 시작해야 드러난다.
     */
    fun openClAvailable(socManufacturer: String = Build.SOC_MANUFACTURER): Boolean =
        isAdrenoSoc(socManufacturer) && runCatching {
            ensureLoaded()
            nativeOpenClAvailable()
        }.getOrDefault(false)

    /**
     * 이 기기의 Hexagon NPU 아키텍처 번호(73~85)를 조회한다. 퀄컴 칩셋이 아니거나
     * FastRPC 드라이버·v73 이상 HTP를 지원하지 않으면 0을 반환한다(DSP 세션은 열지 않는다).
     */
    fun hexagonArch(socManufacturer: String = Build.SOC_MANUFACTURER): Int =
        if (!isAdrenoSoc(socManufacturer)) {
            0
        } else {
            runCatching {
                ensureLoaded()
                nativeHexagonArch().coerceAtLeast(0)
            }.getOrDefault(0)
        }

    /**
     * 이 기기에서 ggml Hexagon NPU 백엔드를 쓸 수 있는지 확인한다.
     * 파일 추출 없이 실제 HTP 아키텍처 번호를 조회하고 APK `assets/htp/`에 일치하는 스켈레톤이 있는지 확인한다.
     */
    fun hexagonAvailable(
        context: Context,
        socManufacturer: String = Build.SOC_MANUFACTURER,
    ): Boolean {
        val arch = hexagonArch(socManufacturer)
        return arch > 0 && HexagonRuntime.hasBundledSkel(context, arch)
    }

    @JvmStatic
    private external fun nativeOpenClAvailable(): Boolean

    @JvmStatic
    private external fun nativeHexagonArch(): Int
}
