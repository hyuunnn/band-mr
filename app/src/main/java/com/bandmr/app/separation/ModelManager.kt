package com.bandmr.app.separation

import android.content.Context
import com.bandmr.app.io.FilePromote
import com.bandmr.app.transfer.BackgroundTransfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

sealed interface ModelState {
    data object Checking : ModelState
    data object NotDownloaded : ModelState
    data class Downloading(val progress: Float) : ModelState
    data object Ready : ModelState
    data class Failed(val message: String) : ModelState
}

/** 다운받은 파일 자체가 손상된 경우(부분 파일을 남기면 안 됨) */
private class IntegrityException(message: String) : IOException(message)

/** 카탈로그 [Tier] 모델의 다운로드·삭제·상태 관리 */
class ModelManager internal constructor(
    private val filesDir: File,
    private val cacheDir: File,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onLegacyTierMigrated: suspend (oldId: String, newId: String) -> Unit = { _, _ -> },
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        onLegacyTierMigrated: suspend (oldId: String, newId: String) -> Unit = { _, _ -> },
    ) : this(context.filesDir, context.cacheDir, scope, onLegacyTierMigrated = onLegacyTierMigrated)

    private val _states = MutableStateFlow(Tier.entries.associateWith<Tier, ModelState> { ModelState.Checking })
    val states: StateFlow<Map<Tier, ModelState>> = _states

    private val initialization = scope.async(ioDispatcher) {
        cleanupLegacyModels()
        // 다운로드 직후 SHA는 이미 본다. 여기 검사는 디스크에 남은 파일을 카탈로그 핀과
        // 다시 맞추는 것. 핀이 바뀌었거나 같은 경로에 옛 파일이 있으면 지운다.
        Tier.entries.forEach { tier ->
            val state = try {
                if (retainPinnedModel(modelFile(tier), tier.sha256, shaMarker(tier))) {
                    ModelState.Ready
                } else {
                    ModelState.NotDownloaded
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ModelState.Failed(failure.message ?: "모델 파일 확인 실패")
            }
            setState(tier, state)
        }
    }

    fun modelFile(tier: Tier): File = File(File(filesDir, "models/${tier.id}"), tier.fileName)

    private fun shaMarker(tier: Tier): File = File(File(filesDir, "models/${tier.id}"), SHA_MARKER)

    fun isDownloaded(tier: Tier): Boolean = _states.value[tier] == ModelState.Ready && modelFile(tier).exists()

    /** 시작 검증을 기다린 뒤에만 분리 입력으로 모델을 공개한다. */
    suspend fun requireModel(tier: Tier): File {
        initialization.await()
        check(isDownloaded(tier)) { "먼저 설정에서 '${tier.label}' 모델을 다운로드하세요" }
        return modelFile(tier)
    }

    /** 앱 밖으로 나가도 이어지도록 [BackgroundTransfers]로 FGS를 유지한다. */
    suspend fun download(tier: Tier) {
        if (isDownloaded(tier)) return
        BackgroundTransfers.keepAlive { downloadInBackground(tier) }
    }

    private suspend fun downloadInBackground(tier: Tier) {
        initialization.await()
        if (isDownloaded(tier)) return
        withContext(ioDispatcher) {
            setState(tier, ModelState.Downloading(0f))
            val tmp = File(cacheDir, "$TMP_PREFIX${tier.id}$TMP_SUFFIX")
            try {
                // 이어받기 준비: 기존 부분 파일의 프리픽스 해시 선계산
                val digest = MessageDigest.getInstance("SHA-256")
                var offset = if (tmp.exists()) tmp.length() else 0L
                if (offset > 0L) {
                    tmp.inputStream().use { input ->
                        val buf = ByteArray(DEFAULT_BUF)
                        var r: Int
                        while (input.read(buf).also { r = it } >= 0) digest.update(buf, 0, r)
                    }
                }

                val url = URL(tier.url)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                }
                try {
                    if (offset > 0L) conn.setRequestProperty("Range", "bytes=$offset-")
                    val code = conn.responseCode
                    if (code == 416) {
                        // 부분 파일이 이미 전체 크기 — 해시가 맞으면 그대로 승격, 아니면 폐기
                        // (그냥 던지면 완전한 tmp가 계속 남아 영원히 416으로 실패한다)
                        if (hex(digest.digest()).equals(tier.sha256, ignoreCase = true)) {
                            promoteTmp(tmp, tier)
                            return@withContext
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
                    val totalBytes = if (resuming) offset + remaining else remaining

                    conn.inputStream.use { input ->
                        val output = if (resuming) {
                            FileOutputStream(tmp, true)
                        } else {
                            tmp.outputStream()
                        }
                        output.use { out ->
                            val buf = ByteArray(DEFAULT_BUF)
                            var read: Int
                            var done = offset
                            var lastPct = if (totalBytes > 0) ((done * 100) / totalBytes).toInt() else -1
                            while (input.read(buf).also { read = it } >= 0) {
                                if (read > 0) {
                                    out.write(buf, 0, read)
                                    digest.update(buf, 0, read)
                                    done += read
                                    if (totalBytes > 0) {
                                        // % 단위로만 갱신해 StateFlow 업데이트 빈도를 줄인다
                                        val pct = ((done * 100) / totalBytes).toInt()
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            setState(tier, ModelState.Downloading(done.toFloat() / totalBytes))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 무결성 검증: SHA-256 불일치면 부분 파일까지 폐기
                    if (!hex(digest.digest()).equals(tier.sha256, ignoreCase = true)) {
                        throw IntegrityException("모델 파일 무결성 오류 (해시 불일치)")
                    }
                } finally {
                    conn.disconnect()
                }
                promoteTmp(tmp, tier)
            } catch (e: CancellationException) {
                // 취소는 실패가 아니다. 부분 파일은 남겨 이어받기 유도
                setState(tier, ModelState.NotDownloaded)
                throw e
            } catch (t: Throwable) {
                // 손상된 파일은 삭제, 네트워크 실패는 부분 파일을 남겨 이어받기 유도
                if (t is IntegrityException) tmp.delete()
                setState(tier, ModelState.Failed(t.message ?: "알 수 없는 오류"))
                throw t
            }
        }
    }

    /** 검증 끝난 임시 파일을 정식 모델 파일로 승격하고 Ready 상태로 전환 */
    private fun promoteTmp(tmp: File, tier: Tier) {
        val dest = modelFile(tier)
        FilePromote.file(tmp, dest)
        shaMarker(tier).writeText(tier.sha256)
        setState(tier, ModelState.Ready)
    }

    fun delete(tier: Tier) {
        shaMarker(tier).delete()
        modelFile(tier).delete()
        setState(tier, ModelState.NotDownloaded)
    }

    /**
     * 카탈로그에서 빠졌거나 ID가 바뀐 구 모델 디렉터리·임시 파일을 정리한다.
     * 구 디렉터리의 SHA 마커가 현재 [Tier] 핀과 같으면 파일을 새 경로로 옮기거나(유효한 파일이 이미 있으면 유지)
     * 구 선택값을 새 ID로 이어 준다.
     */
    private suspend fun cleanupLegacyModels() {
        val currentIds = Tier.entries.map { it.id }.toSet()
        File(filesDir, "models").listFiles().orEmpty().forEach { entry ->
            if (entry.name in currentIds) return@forEach
            when (val result = if (entry.isDirectory) migrateVerifiedLegacyModel(entry) else LegacyMigration.Delete) {
                LegacyMigration.KeepForRetry -> Unit
                LegacyMigration.Delete -> runCatching { entry.deleteRecursively() }
                is LegacyMigration.Migrated -> {
                    runCatching { entry.deleteRecursively() }
                    try {
                        onLegacyTierMigrated(entry.name, result.target.id)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
            }
        }
        cacheDir.listFiles().orEmpty().forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (!name.startsWith(TMP_PREFIX) || !name.endsWith(TMP_SUFFIX)) return@forEach
            val id = name.removePrefix(TMP_PREFIX).removeSuffix(TMP_SUFFIX)
            if (id !in currentIds) runCatching { file.delete() }
        }
    }

    private fun migrateVerifiedLegacyModel(oldDir: File): LegacyMigration {
        val oldMarker = File(oldDir, SHA_MARKER)
        val pin = runCatching { if (oldMarker.isFile) oldMarker.readText().trim() else null }.getOrNull()
        if (pin.isNullOrEmpty()) return LegacyMigration.Delete
        val target = Tier.entries.firstOrNull { it.sha256.equals(pin, ignoreCase = true) }
            ?: return LegacyMigration.Delete
        val oldModel = File(oldDir, target.fileName)
        val dest = modelFile(target)
        if (dest.exists()) {
            val destValid = runCatching { retainPinnedModel(dest, target.sha256, shaMarker(target)) }
                .getOrElse { return LegacyMigration.KeepForRetry }
            if (destValid) return LegacyMigration.Migrated(target)
        }
        if (!oldModel.isFile || oldModel.length() <= 0L) return LegacyMigration.Delete
        return runCatching {
            FilePromote.file(oldModel, dest)
            shaMarker(target).writeText(target.sha256)
            LegacyMigration.Migrated(target)
        }.getOrElse {
            // 파일은 새 경로로 옮겨졌고 마커 쓰기만 실패했다면 이후 핀 검증이 복구한다.
            if (dest.exists()) LegacyMigration.Migrated(target) else LegacyMigration.KeepForRetry
        }
    }

    private sealed interface LegacyMigration {
        data object Delete : LegacyMigration
        data class Migrated(val target: Tier) : LegacyMigration
        data object KeepForRetry : LegacyMigration
    }

    private fun setState(tier: Tier, state: ModelState) {
        _states.update { it + (tier to state) }
    }

    companion object {
        private const val DEFAULT_BUF = 128 * 1024
        private const val TMP_PREFIX = "model_"
        private const val TMP_SUFFIX = ".tmp"
        internal const val SHA_MARKER = "sha256"

        /**
         * [file]이 [pin]과 같으면 남기고 true. 마커가 핀과 같으면 본문을 다시 해시하지 않는다
         * (콜드스타트에서 수백 MB를 읽지 않기 위함). 불일치면 파일·마커를 지운다.
         */
        internal fun retainPinnedModel(file: File, pin: String, marker: File): Boolean {
            if (!file.exists()) {
                marker.delete()
                return false
            }
            if (marker.exists() && marker.readText().trim().equals(pin, ignoreCase = true)) return true
            if (sha256Hex(file).equals(pin, ignoreCase = true)) {
                marker.writeText(pin)
                return true
            }
            file.delete()
            marker.delete()
            return false
        }

        internal fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(DEFAULT_BUF)
                var n: Int
                while (input.read(buf).also { n = it } >= 0) {
                    if (n > 0) digest.update(buf, 0, n)
                }
            }
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}
