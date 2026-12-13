package com.bandmr.app.separation

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

internal enum class ExecutionBackend(val stageSuffix: String) {
    CPU(""),
    GPU(" (GPU)"),
}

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
