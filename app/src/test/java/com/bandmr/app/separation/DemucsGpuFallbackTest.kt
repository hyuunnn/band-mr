package com.bandmr.app.separation

import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.concurrent.CancellationException

/**
 * WebGPU 분리 시도와 CPU 자동 폴백 규칙 검증.
 * - GPU 비활성화 또는 미지원 기기에서는 GPU를 시도하지 않고 바로 CPU로 실행한다.
 * - GPU 세션·추론 오류 시에만 정리 콜백 후 CPU로 재시도한다.
 * - 사용자 취소([CancellationException])는 폴백으로 삼키지 않고 즉시 전파한다.
 * - 출력 NaN/Inf 감지로 깨진 GPU 결과가 스템으로 저장되는 것을 막는다.
 * - GPU 시도 표시는 GPU 실행 동안만 남기고, 남은 표시를 본 다음 분리는 GPU 설정을 끈다.
 */
class DemucsGpuFallbackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `GPU 가속이 꺼져 있으면 바로 CPU로 실행한다`() {
        val tried = mutableListOf<ExecutionBackend>()
        val result = DemucsSeparator.runWithGpuFallback(
            preferGpu = false,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { fail("폴백이 호출되면 안 된다") },
            runOn = { backend ->
                tried += backend
                "ok-$backend"
            },
        )
        assertEquals(listOf(ExecutionBackend.CPU), tried)
        assertEquals("ok-CPU", result)
    }

    @Test
    fun `기기가 WebGPU를 지원하지 않으면 바로 CPU로 실행한다`() {
        val tried = mutableListOf<ExecutionBackend>()
        val result = DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = false,
            isCancelled = { false },
            onFallback = { fail("폴백이 호출되면 안 된다") },
            runOn = { backend ->
                tried += backend
                "ok-$backend"
            },
        )
        assertEquals(listOf(ExecutionBackend.CPU), tried)
        assertEquals("ok-CPU", result)
    }

    @Test
    fun `GPU가 성공하면 CPU를 호출하지 않는다`() {
        val tried = mutableListOf<ExecutionBackend>()
        val result = DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { fail("성공 시 폴백이 호출되면 안 된다") },
            runOn = { backend ->
                tried += backend
                "ok-$backend"
            },
        )
        assertEquals(listOf(ExecutionBackend.GPU), tried)
        assertEquals("ok-GPU", result)
    }

    @Test
    fun `GPU 실행 중 오류가 나면 정리 후 CPU로 폴백한다`() {
        val events = mutableListOf<String>()
        val result = DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { err -> events += "fallback:${err.message}" },
            runOn = { backend ->
                events += "run:$backend"
                if (backend == ExecutionBackend.GPU) throw IllegalStateException("vulkan lost")
                "cpu-ok"
            },
        )
        assertEquals(listOf("run:GPU", "fallback:vulkan lost", "run:CPU"), events)
        assertEquals("cpu-ok", result)
    }

    @Test
    fun `GPU 실행 중 사용자 취소는 CPU로 폴백하지 않고 즉시 전파한다`() {
        val tried = mutableListOf<ExecutionBackend>()
        try {
            DemucsSeparator.runWithGpuFallback(
                preferGpu = true,
                gpuAvailable = true,
                isCancelled = { true },
                onFallback = { fail("취소 시 폴백하면 안 된다") },
                runOn = { backend ->
                    tried += backend
                    throw CancellationException("취소")
                },
            )
            fail("CancellationException이 전파되어야 한다")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(listOf(ExecutionBackend.GPU), tried)
    }

    @Test
    fun `GPU 오류 직전에 취소되었으면 CPU로 재실행하지 않는다`() {
        val tried = mutableListOf<ExecutionBackend>()
        var cancelled = false
        try {
            DemucsSeparator.runWithGpuFallback(
                preferGpu = true,
                gpuAvailable = true,
                isCancelled = { cancelled },
                onFallback = { fail("취소 상태에서 폴백하면 안 된다") },
                runOn = { backend ->
                    tried += backend
                    cancelled = true
                    throw RuntimeException("gpu err after cancel")
                },
            )
            fail("취소 예외가 던져져야 한다")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(listOf(ExecutionBackend.GPU), tried)
    }

    @Test
    fun `GPU 실패 후 정리 중 취소하면 CPU 엔진을 열지 않는다`() {
        var cancelled = false
        assertThrows(CancellationException::class.java) {
            DemucsSeparator.runWithGpuFallback(
                preferGpu = true,
                gpuAvailable = true,
                isCancelled = { cancelled },
                onFallback = { cancelled = true },
                runOn = { backend ->
                    assertEquals(ExecutionBackend.GPU, backend)
                    error("GPU 추론 실패")
                },
            )
        }
    }

    @Test
    fun `치명적 Error는 폴백하지 않고 그대로 전파한다`() {
        try {
            DemucsSeparator.runWithGpuFallback(
                preferGpu = true,
                gpuAvailable = true,
                isCancelled = { false },
                onFallback = { fail("OutOfMemoryError에서 폴백하면 안 된다") },
                runOn = { throw OutOfMemoryError("oom") },
            )
            fail("Error가 전파되어야 한다")
        } catch (_: OutOfMemoryError) {
            // expected
        }
    }

    @Test
    fun `isAllFinite는 NaN과 무한대를 감지한다`() {
        assertTrue(DemucsSeparator.isAllFinite(floatArrayOf(0f, -1f, 0.5f)))
        assertFalse(DemucsSeparator.isAllFinite(floatArrayOf(0f, Float.NaN, 0.5f)))
        assertFalse(DemucsSeparator.isAllFinite(floatArrayOf(0f, Float.POSITIVE_INFINITY)))
        assertFalse(DemucsSeparator.isAllFinite(floatArrayOf(Float.NEGATIVE_INFINITY, 0f)))
    }

    @Test
    fun `GPU 시도 표시를 만들 수 없으면 GPU를 열지 않고 CPU로 전환한다`() {
        val tried = mutableListOf<ExecutionBackend>()
        DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { assertTrue(it is java.io.IOException) },
            gpuAttemptMarker = File(tmp.root, "missing/gpu"),
            runOn = { tried += it },
        )
        assertEquals(listOf(ExecutionBackend.CPU), tried)
    }

    @Test
    fun `GPU 시도 표시는 GPU 실행 동안만 있고 성공하면 지운다`() {
        val marker = File(tmp.root, "gpu")
        var seenDuringGpu = false
        DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { fail("성공 시 폴백이 호출되면 안 된다") },
            gpuAttemptMarker = marker,
            runOn = { seenDuringGpu = marker.exists() },
        )
        assertTrue(seenDuringGpu)
        assertFalse(marker.exists())
    }

    @Test
    fun `GPU가 실패해 폴백하거나 취소돼도 표시를 지우고 CPU 실행에는 표시가 없다`() {
        val marker = File(tmp.root, "gpu")
        val seen = mutableListOf<String>()
        DemucsSeparator.runWithGpuFallback(
            preferGpu = true,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { seen += "fallback:${marker.exists()}" },
            gpuAttemptMarker = marker,
            runOn = { backend ->
                seen += "$backend:${marker.exists()}"
                if (backend == ExecutionBackend.GPU) throw IllegalStateException("vulkan lost")
            },
        )
        assertEquals(listOf("GPU:true", "fallback:false", "CPU:false"), seen)

        try {
            DemucsSeparator.runWithGpuFallback(
                preferGpu = true,
                gpuAvailable = true,
                isCancelled = { true },
                onFallback = { fail("취소 시 폴백하면 안 된다") },
                gpuAttemptMarker = marker,
                runOn = { throw CancellationException("취소") },
            )
            fail("CancellationException이 전파되어야 한다")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse(marker.exists())
    }

    @Test
    fun `GPU를 시도하지 않으면 표시를 만들지 않는다`() {
        val marker = File(tmp.root, "gpu")
        var seenDuringCpu = true
        DemucsSeparator.runWithGpuFallback(
            preferGpu = false,
            gpuAvailable = true,
            isCancelled = { false },
            onFallback = { fail("폴백이 호출되면 안 된다") },
            gpuAttemptMarker = marker,
            runOn = { seenDuringCpu = marker.exists() },
        )
        assertFalse(seenDuringCpu)
    }

    @Test
    fun `지난 GPU 분리의 표시가 남아 있으면 GPU 설정을 끄고 표시를 지운다`() = runTest {
        val marker = tmp.newFile("gpu")
        var disabled = 0
        assertTrue(DemucsSeparator.gpuCrashedLastTime(marker) { disabled++ })
        assertEquals(1, disabled)
        assertFalse(marker.exists())

        assertFalse(DemucsSeparator.gpuCrashedLastTime(marker) { disabled++ })
        assertEquals(1, disabled)
    }

    @Test
    fun `GPU 설정 저장이 실패해도 이번 분리는 CPU로 가고 표시를 남겨 다음에 다시 끈다`() = runTest {
        val marker = tmp.newFile("gpu")
        assertTrue(DemucsSeparator.gpuCrashedLastTime(marker) { throw java.io.IOException("disk full") })
        assertTrue(marker.exists())

        assertTrue(DemucsSeparator.gpuCrashedLastTime(marker) {})
        assertFalse(marker.exists())
    }
}
