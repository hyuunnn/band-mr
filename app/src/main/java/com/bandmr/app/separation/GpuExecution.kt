package com.bandmr.app.separation

import com.bandmr.app.data.GpuMethod
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

internal enum class ExecutionBackend(val stageSuffix: String) {
    CPU(""),
    GPU(" (GPU)"),
    NPU(" (NPU)"),
}

/** 하드웨어 가속(GPU·NPU)을 켠 분리가 실패했다. [message]를 그대로 사용자에게 보인다. */
internal class GpuSeparationException(cause: Throwable?) : IllegalStateException(MESSAGE, cause) {
    companion object {
        const val MESSAGE = "하드웨어 가속으로 분리하지 못했습니다. 설정에서 하드웨어 가속을 끄면 CPU로 분리할 수 있습니다"
    }
}

/**
 * [preferGpu]면 GPU로만, 아니면 CPU로만 실행한다. GPU가 실패해도 CPU로 넘기지 않는다:
 * [onGpuFailure]로 부분 결과를 정리하고 [GpuSeparationException]으로 끝내며, CPU 실행은 사용자가 GPU 가속을 꺼서 고른다.
 * 사용자 취소와 WAV 입출력 오류는 그대로 전파한다.
 * [gpuAttemptMarker]는 GPU 실행 동안만 존재한다. 성공·실패·취소 어느 쪽이든 지운다.
 */
internal fun <T> runOnSelectedBackend(
    preferGpu: Boolean,
    gpuAvailable: Boolean,
    isCancelled: () -> Boolean,
    onGpuFailure: (Throwable) -> Unit,
    gpuAttemptMarker: File? = null,
    runOn: (ExecutionBackend) -> T,
): T {
    if (!preferGpu) return runOn(ExecutionBackend.CPU)
    if (!gpuAvailable) throw GpuSeparationException(null)

    // 표시를 남기지 못하면 드라이버 충돌을 감지할 수 없으므로 GPU를 열지 않는다.
    try {
        gpuAttemptMarker?.createNewFile()
    } catch (e: IOException) {
        throw GpuSeparationException(e)
    } catch (e: SecurityException) {
        throw GpuSeparationException(e)
    }

    try {
        return runOn(ExecutionBackend.GPU)
    } catch (t: Throwable) {
        if (!isBackendFailure(t)) throw t
        if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
        onGpuFailure(t)
        throw GpuSeparationException(t)
    } finally {
        gpuAttemptMarker?.delete()
    }
}

/** GPU 실패로 볼 오류인지. 사용자 취소와 WAV 입출력 오류는 GPU와 무관하므로 제외한다. */
internal fun isBackendFailure(t: Throwable): Boolean =
    t !is CancellationException && t !is IOException && (t is Exception || t is UnsatisfiedLinkError)

/**
 * 고른 GPU 방식으로 [tier]를 분리할 수 없는 이유. 분리할 수 있으면 null.
 * 다른 방식으로 바꿔 실행하지 않고 사용자에게 알린다.
 */
internal fun gpuMethodBlocker(tier: Tier, method: GpuMethod): String? = when {
    method == GpuMethod.OPENCL && !tier.runtime.openCl ->
        "'${tier.label}' 모델은 OpenCL로 분리할 수 없습니다. 설정에서 가속 방식을 Vulkan으로 바꿔 주세요"
    method == GpuMethod.HEXAGON && !tier.runtime.hexagon ->
        "'${tier.label}' 모델은 Hexagon NPU로 분리할 수 없습니다. 설정에서 가속 방식을 Vulkan으로 바꿔 주세요"
    else -> null
}

/**
 * ggml OpenCL(Adreno GPU)과 Hexagon NPU(FastRPC)는 퀄컴 칩셋만 지원한다.
 * 다른 칩셋에서는 기기의 OpenCL·FastRPC 드라이버를 열어 보지 않는다.
 * [socManufacturer]는 `Build.SOC_MANUFACTURER` 값이다(퀄컴 기기는 `QTI` 또는 `Qualcomm`).
 */
internal fun isAdrenoSoc(socManufacturer: String): Boolean =
    socManufacturer.equals("QTI", ignoreCase = true) || socManufacturer.contains("Qualcomm", ignoreCase = true)

internal const val GPU_ATTEMPT_MARKER_NAME = "gpu_separation_in_progress"

internal fun gpuAttemptMarkerFile(filesDir: File): File = File(filesDir, GPU_ATTEMPT_MARKER_NAME)

/**
 * 지난 GPU 분리가 [marker]를 지우지 못하고 끝났으면(프로세스가 죽었으면) GPU 설정을 끄고
 * true를 반환한다. 앱 시작 정리에서 먼저 소비해 재시작 직후 설정 화면에 OFF를 반영하고,
 * 사용자가 설정에서 다시 켜거나 방식을 바꾼 뒤 분리할 때 낡은 표시가 새 설정을 덮지 않게 한다.
 * 설정 저장이 실패하면 표시를 남겨 다음 분리 시작 시 한 번 더 끄고 그 분리는 CPU로 진행한다.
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
