package com.bandmr.app.separation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.EmptyCoroutineContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal const val MODEL_DOWNLOAD_BUFFER = 128 * 1024
internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** 검증된 파일만 호출자가 승격한다. 네트워크 오류의 부분 파일은 다음 요청에서 이어받는다. */
internal suspend fun downloadPinnedModel(
    tmp: File,
    sourceUrl: String,
    sha256: String,
    onProgress: (Float) -> Unit,
) {
    val context = currentCoroutineContext()
    // 이어받기 준비: 기존 부분 파일의 프리픽스 해시 선계산
    val digest = MessageDigest.getInstance("SHA-256")
    var offset = if (tmp.exists()) tmp.length() else 0L
    if (offset > 0L) {
        tmp.inputStream().use { input ->
            val buf = ByteArray(MODEL_DOWNLOAD_BUFFER)
            var r: Int
            while (input.read(buf).also { r = it } >= 0) {
                context.ensureActive()
                digest.update(buf, 0, r)
            }
        }
    }

    val url = URL(sourceUrl)
    val conn = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 60_000
        instanceFollowRedirects = true
        setRequestProperty("Accept-Encoding", "identity")
    }
    val cancelHandle = context[Job]?.invokeOnCompletion { cause ->
        if (cause is CancellationException) {
            runCatching {
                Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { conn.disconnect() } }
            }
        }
    }
    try {
        context.ensureActive()
        if (offset > 0L) conn.setRequestProperty("Range", "bytes=$offset-")
        val code = conn.responseCode
        if (code == 416) {
            // 부분 파일이 이미 전체 크기 — 해시가 맞으면 그대로 승격, 아니면 폐기
            // (그냥 던지면 완전한 tmp가 계속 남아 영원히 416으로 실패한다)
            if (hex(digest.digest()).equals(sha256, ignoreCase = true)) {
                onProgress(1f)
                return
            }
            tmp.delete()
            throw IOException("손상된 임시 파일을 정리했습니다. 다시 시도해 주세요")
        }
        if (code !in 200..299) {
            throw IOException("다운로드 실패: HTTP $code")
        }
        // 서버가 이어받기를 지원하지 않으면(200 응답) 처음부터 다시
        val resuming = code == HttpURLConnection.HTTP_PARTIAL && offset > 0L
        if (!resuming) {
            offset = 0L
            digest.reset()
            if (tmp.exists()) tmp.delete()
        }
        val remaining = conn.contentLengthLong
        val totalBytes = when {
            remaining < 0L -> -1L
            resuming -> offset + remaining
            else -> remaining
        }

        var done = offset
        var lastPct = if (totalBytes > 0) ((done * 100) / totalBytes).toInt() else -1
        if (resuming && totalBytes > 0) {
            onProgress((done.toFloat() / totalBytes).coerceIn(0f, 1f))
        }
        conn.inputStream.use { input ->
            val output = if (resuming) {
                FileOutputStream(tmp, true)
            } else {
                tmp.outputStream()
            }
            output.use { out ->
                val buf = ByteArray(MODEL_DOWNLOAD_BUFFER)
                var read: Int
                while (input.read(buf).also { read = it } >= 0) {
                    context.ensureActive()
                    if (read > 0) {
                        out.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        done += read
                        if (totalBytes > 0) {
                            // % 단위로만 갱신해 StateFlow 업데이트 빈도를 줄인다
                            val pct = ((done * 100) / totalBytes).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress((done.toFloat() / totalBytes).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
        }
        context.ensureActive()
        if (totalBytes > 0L && done != totalBytes) {
            throw IOException("다운로드가 중간에 끊겼습니다. 다시 시도하면 이어받습니다")
        }
        // 무결성 검증: SHA-256 불일치면 부분 파일까지 폐기
        if (!hex(digest.digest()).equals(sha256, ignoreCase = true)) {
            tmp.delete()
            throw IOException("모델 파일 무결성 오류 (해시 불일치)")
        }
    } catch (failure: Exception) {
        context.ensureActive()
        throw failure
    } finally {
        cancelHandle?.dispose()
        conn.disconnect()
    }
}
