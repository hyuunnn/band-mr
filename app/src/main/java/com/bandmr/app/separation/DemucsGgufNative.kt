package com.bandmr.app.separation

import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.File

/** Fixed-shape HTDemucs GGUF session with planar stereo input and output. */
internal object DemucsGgufNative {
    private const val CPU_THREADS = 4

    fun openEngine(file: File, backend: ExecutionBackend, segmentSamples: Int): GgufSeparator.ChunkEngine {
        GgufNativeLibrary.ensureLoaded()
        val handle = nativeOpen(file.absolutePath, segmentSamples, backend == ExecutionBackend.GPU, CPU_THREADS)
        check(handle != 0L) { "Demucs 네이티브 엔진을 열지 못했습니다" }
        return Engine(handle)
    }

    private class Engine(private var handle: Long) : GgufSeparator.ChunkEngine {
        override val numStems = nativeGetNumStems(handle)
        override val sampleRate = nativeGetSampleRate(handle)
        override val planar = true

        override fun processChunk(input: FloatArray, output: FloatArray): Int {
            check(handle != 0L) { "Demucs 엔진이 이미 닫혔습니다" }
            return nativeProcessChunk(handle, input, output)
        }

        override fun close() {
            val owned = handle
            handle = 0L
            if (owned != 0L) nativeClose(owned)
        }
    }

    @JvmStatic
    private external fun nativeOpen(path: String, segmentSamples: Int, useGpu: Boolean, threads: Int): Long

    @JvmStatic
    private external fun nativeGetNumStems(handle: Long): Int

    @JvmStatic
    private external fun nativeGetSampleRate(handle: Long): Int

    @JvmStatic
    private external fun nativeProcessChunk(handle: Long, input: FloatArray, output: FloatArray): Int

    @JvmStatic
    private external fun nativeClose(handle: Long)
}
