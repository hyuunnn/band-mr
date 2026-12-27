package com.bandmr.app.separation

import com.bandmr.app.data.GpuMethod
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * GPU 가속 설정에 따른 실행 규칙 검증.
 * - 켜져 있으면 GPU로만 실행하고, 실패해도 CPU로 넘기지 않고 [GpuSeparationException]으로 끝낸다.
 * - 꺼져 있으면 CPU로만 실행한다.
 * - 사용자 취소([CancellationException])와 WAV 입출력 오류는 GPU 실패로 바꾸지 않고 그대로 전파한다.
 * - GPU 시도 표시는 GPU 실행 동안만 남기고, 남은 표시를 본 앱 시작 정리(또는 다음 분리)는 GPU 설정을 끈다.
 * - 고른 GPU 방식으로 분리할 수 없는 모델은 다른 방식으로 돌리지 않고 이유를 알린다.
 */
class GpuExecutionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun <T> run(
        preferGpu: Boolean = true,
        gpuAvailable: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onGpuFailure: (Throwable) -> Unit = { fail("GPU 실패 정리가 호출되면 안 된다") },
        marker: File? = null,
        runOn: (ExecutionBackend) -> T,
    ): T = runOnSelectedBackend(preferGpu, gpuAvailable, isCancelled, onGpuFailure, marker, runOn)

    @Test
    fun `GPU 가속이 꺼져 있으면 CPU로만 실행하고 표시를 만들지 않는다`() {
        val marker = File(tmp.root, "gpu")
        val tried = mutableListOf<String>()
        val result = run(preferGpu = false, marker = marker) { backend ->
            tried += "$backend:${marker.exists()}"
            "ok-$backend"
        }
        assertEquals(listOf("CPU:false"), tried)
        assertEquals("ok-CPU", result)
    }

    @Test
    fun `GPU 가속이 켜져 있는데 기기가 지원하지 않으면 CPU로 넘기지 않고 실패한다`() {
        val error = assertThrows(GpuSeparationException::class.java) {
            run(gpuAvailable = false) { fail("어떤 백엔드도 실행하면 안 된다") }
        }
        assertEquals(GpuSeparationException.MESSAGE, error.message)
    }

    @Test
    fun `GPU가 성공하면 CPU를 호출하지 않는다`() {
        val tried = mutableListOf<ExecutionBackend>()
        val result = run { backend ->
            tried += backend
            "ok-$backend"
        }
        assertEquals(listOf(ExecutionBackend.GPU), tried)
        assertEquals("ok-GPU", result)
    }

    @Test
    fun `GPU 실행 중 오류가 나면 부분 결과를 정리하고 CPU로 넘기지 않고 실패한다`() {
        val events = mutableListOf<String>()
        val cause = IllegalStateException("vulkan lost")
        val error = assertThrows(GpuSeparationException::class.java) {
            run(onGpuFailure = { events += "cleanup:${it.message}" }) { backend ->
                events += "run:$backend"
                throw cause
            }
        }
        assertEquals(listOf("run:GPU", "cleanup:vulkan lost"), events)
        assertEquals(GpuSeparationException.MESSAGE, error.message)
        assertSame(cause, error.cause)
    }

    @Test
    fun `네이티브 라이브러리를 열지 못한 것도 GPU 실패로 끝낸다`() {
        var cleaned = false
        assertThrows(GpuSeparationException::class.java) {
            run(onGpuFailure = { cleaned = true }) { throw UnsatisfiedLinkError("libbsroformer_jni.so") }
        }
        assertTrue(cleaned)
    }

    @Test
    fun `GPU 실행 중 사용자 취소는 GPU 실패로 바꾸지 않고 그대로 전파한다`() {
        val tried = mutableListOf<ExecutionBackend>()
        assertThrows(CancellationException::class.java) {
            run(isCancelled = { true }) { backend ->
                tried += backend
                throw CancellationException("취소")
            }
        }
        assertEquals(listOf(ExecutionBackend.GPU), tried)
    }

    @Test
    fun `GPU 오류 직전에 취소되었으면 실패가 아니라 취소로 끝낸다`() {
        var cancelled = false
        assertThrows(CancellationException::class.java) {
            run(isCancelled = { cancelled }) {
                cancelled = true
                throw RuntimeException("gpu err after cancel")
            }
        }
    }

    @Test
    fun `WAV 입출력 오류는 GPU 실패로 바꾸지 않고 그대로 전파한다`() {
        val cause = IOException("disk full")
        val error = assertThrows(IOException::class.java) { run { throw cause } }
        assertSame(cause, error)
    }

    @Test
    fun `치명적 Error는 그대로 전파한다`() {
        assertThrows(OutOfMemoryError::class.java) { run { throw OutOfMemoryError("oom") } }
    }

    @Test
    fun `isAllFinite는 NaN과 무한대를 감지한다`() {
        assertTrue(isAllFinite(floatArrayOf(0f, -1f, 0.5f)))
        assertFalse(isAllFinite(floatArrayOf(0f, Float.NaN, 0.5f)))
        assertFalse(isAllFinite(floatArrayOf(0f, Float.POSITIVE_INFINITY)))
        assertFalse(isAllFinite(floatArrayOf(Float.NEGATIVE_INFINITY, 0f)))
    }

    @Test
    fun `GPU 시도 표시를 만들 수 없으면 GPU를 열지 않고 실패한다`() {
        val error = assertThrows(GpuSeparationException::class.java) {
            run(marker = File(tmp.root, "missing/gpu")) { fail("GPU를 열면 안 된다") }
        }
        assertTrue(error.cause is IOException)
    }

    @Test
    fun `GPU 시도 표시는 GPU 실행 동안만 있고 성공하면 지운다`() {
        val marker = File(tmp.root, "gpu")
        var seenDuringGpu = false
        run(marker = marker) { seenDuringGpu = marker.exists() }
        assertTrue(seenDuringGpu)
        assertFalse(marker.exists())
    }

    @Test
    fun `GPU가 실패하거나 취소돼도 표시를 지운다`() {
        val marker = File(tmp.root, "gpu")
        val seen = mutableListOf<String>()
        assertThrows(GpuSeparationException::class.java) {
            run(onGpuFailure = { seen += "cleanup:${marker.exists()}" }, marker = marker) { backend ->
                seen += "$backend:${marker.exists()}"
                throw IllegalStateException("vulkan lost")
            }
        }
        assertEquals(listOf("GPU:true", "cleanup:true"), seen)
        assertFalse(marker.exists())

        assertThrows(CancellationException::class.java) {
            run(isCancelled = { true }, marker = marker) { throw CancellationException("취소") }
        }
        assertFalse(marker.exists())
    }

    @Test
    fun `지난 GPU 분리의 표시가 남아 있으면 GPU 설정을 끄고 표시를 지운다`() = runTest {
        val marker = tmp.newFile("gpu")
        var disabled = 0
        assertTrue(gpuCrashedLastTime(marker) { disabled++ })
        assertEquals(1, disabled)
        assertFalse(marker.exists())

        assertFalse(gpuCrashedLastTime(marker) { disabled++ })
        assertEquals(1, disabled)
    }

    @Test
    fun `GPU 설정 저장이 실패해도 이번 분리는 CPU로 가고 표시를 남겨 다음에 다시 끈다`() = runTest {
        val marker = tmp.newFile("gpu")
        assertTrue(gpuCrashedLastTime(marker) { throw IOException("disk full") })
        assertTrue(marker.exists())

        assertTrue(gpuCrashedLastTime(marker) {})
        assertFalse(marker.exists())
    }

    @Test
    fun `앱 시작 때 크래시 표시를 소비하면 사용자가 다시 켠 GPU 설정이 다음 분리에서 유지된다`() = runTest {
        val marker = gpuAttemptMarkerFile(tmp.root)
        marker.createNewFile()
        var gpuEnabled = true

        assertTrue(gpuCrashedLastTime(marker) { gpuEnabled = false })
        assertFalse(gpuEnabled)
        assertFalse(marker.exists())

        // 사용자가 설정에서 GPU 가속을 다시 켜거나 방식을 바꾼 뒤 분리한다.
        gpuEnabled = true
        assertFalse(gpuCrashedLastTime(marker) { gpuEnabled = false })
        assertTrue(gpuEnabled)
    }

    @Test
    fun `Vulkan 방식은 모든 모델을 분리할 수 있다`() {
        for (tier in Tier.entries) assertNull(gpuMethodBlocker(tier, GpuMethod.VULKAN))
    }

    @Test
    fun `OpenCL 방식은 BS-Roformer만 분리하고 다른 모델은 Vulkan으로 바꾸라고 알린다`() {
        assertNull(gpuMethodBlocker(Tier.BS_ROFORMER_6, GpuMethod.OPENCL))
        for (tier in Tier.entries - Tier.BS_ROFORMER_6) {
            val reason = gpuMethodBlocker(tier, GpuMethod.OPENCL)!!
            assertTrue(reason, tier.label in reason && "Vulkan으로 바꿔" in reason)
        }
    }

    @Test
    fun `퀄컴 칩셋만 OpenCL 대상으로 본다`() {
        assertTrue(isAdrenoSoc("QTI"))
        assertTrue(isAdrenoSoc("Qualcomm"))
        assertTrue(isAdrenoSoc("Qualcomm Technologies, Inc"))
        assertFalse(isAdrenoSoc("Samsung"))
        assertFalse(isAdrenoSoc("Google"))
        assertFalse(isAdrenoSoc("Mediatek"))
        assertFalse(isAdrenoSoc("unknown"))
    }

    @Test
    fun `Hexagon NPU 방식은 BS-Roformer만 분리하고 다른 모델은 Vulkan으로 바꾸라고 알린다`() {
        assertNull(gpuMethodBlocker(Tier.BS_ROFORMER_6, GpuMethod.HEXAGON))
        for (tier in Tier.entries - Tier.BS_ROFORMER_6) {
            val reason = gpuMethodBlocker(tier, GpuMethod.HEXAGON)!!
            assertTrue(reason, tier.label in reason && "Hexagon NPU" in reason && "Vulkan으로 바꿔" in reason)
        }
    }

    @Test
    fun `OpenCL·Hexagon 사용 가능 확인은 퀄컴이 아니거나 네이티브 라이브러리를 못 열면 거짓이다`() {
        assertFalse(GgufNativeLibrary.openClAvailable("Samsung"))
        assertFalse(GgufNativeLibrary.hexagonAvailable(socManufacturer = "Samsung"))
        // JVM 테스트에는 arm64 네이티브 라이브러리가 없다.
        assertFalse(GgufNativeLibrary.openClAvailable("QTI"))
        assertFalse(GgufNativeLibrary.hexagonAvailable(socManufacturer = "QTI"))
    }

    @Test
    fun `HexagonRuntime은 libggml-htp-v 스켈레톤 파일명과 존재 여부를 판별한다`() {
        assertTrue(HexagonRuntime.isSkelFileName("libggml-htp-v79.so"))
        assertTrue(HexagonRuntime.isSkelFileName("libggml-htp-v73.so"))
        assertFalse(HexagonRuntime.isSkelFileName("libggml-htp-v79.so.part"))
        assertFalse(HexagonRuntime.isSkelFileName("libbsroformer_jni.so"))

        val dir = tmp.newFolder("htp")
        assertFalse(HexagonRuntime.hasSkelFiles(dir))
        val emptySkel = java.io.File(dir, "libggml-htp-v79.so").apply { createNewFile() }
        assertFalse(HexagonRuntime.hasSkelFiles(dir))
        emptySkel.writeBytes(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        assertTrue(HexagonRuntime.hasSkelFiles(dir))
    }
}
