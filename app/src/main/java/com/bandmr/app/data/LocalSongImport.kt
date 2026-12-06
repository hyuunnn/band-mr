package com.bandmr.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.withTransaction
import com.bandmr.app.audio.MixCache
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.io.FilePromote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

sealed interface LocalImportState {
    data object Idle : LocalImportState
    data object Running : LocalImportState
    data object Done : LocalImportState
    data object Failed : LocalImportState
}

/**
 * 로컬 곡 추가를 앱 수명에 둔다. 디코딩 중 화면 이동·구성 변경으로 화면 스코프가 취소돼도
 * 추가를 끝까지 마치고, 재진입 시 진행 상태와 결과를 이어서 반영한다.
 */
class LocalImportTasks(
    private val scope: CoroutineScope,
    private val onError: (Exception) -> Unit = {},
) {
    private val mutableState = MutableStateFlow<LocalImportState>(LocalImportState.Idle)
    val state: StateFlow<LocalImportState> = mutableState.asStateFlow()

    @Synchronized
    fun start(import: suspend () -> Unit): Boolean {
        if (mutableState.value == LocalImportState.Running) return false
        mutableState.value = LocalImportState.Running
        scope.launch {
            try {
                import()
                mutableState.value = LocalImportState.Done
            } catch (cancelled: CancellationException) {
                mutableState.value = LocalImportState.Idle
                throw cancelled
            } catch (failure: Exception) {
                onError(failure)
                mutableState.value = LocalImportState.Failed
            }
        }
        return true
    }

    /** 완료·실패 결과를 화면에서 소비한 뒤 비운다. 진행 중에는 건드리지 않는다. */
    @Synchronized
    fun consume(expected: LocalImportState) {
        if (mutableState.value == expected && expected != LocalImportState.Running) {
            mutableState.value = LocalImportState.Idle
        }
    }
}

/** 곡 ID 배정과 캐시 승격·실패 정리를 직렬화한다. */
internal val songRegistrationMutex = Mutex()

private const val LOCAL_MIX_PREFIX = "local-mix-"
private val processTempPrefix = LOCAL_MIX_PREFIX + UUID.randomUUID() + "-"

internal fun cleanUpInterruptedLocalImports(context: Context) {
    context.cacheDir.listFiles { file ->
        file.name.startsWith(LOCAL_MIX_PREFIX) && file.extension == "part" &&
            !file.name.startsWith(processTempPrefix)
    }?.forEach { it.delete() }
}

/** 디코딩에 성공한 곡만, 완성된 캐시와 함께 라이브러리에 공개한다. */
internal suspend fun importLocalSong(
    context: Context,
    database: AppDatabase,
    uri: Uri,
    title: String,
    durationMs: Long,
) = withContext(Dispatchers.IO) {
    // 시작 고아 정리는 mixcache를 훑으므로, 아직 곡 ID가 없는 임시 파일은 cacheDir에 둔다.
    val part = File.createTempFile(processTempPrefix, ".part", context.cacheDir)
    try {
        val frames = MixCache.decodeToWav(context, uri, part) { ensureActive() }
        songRegistrationMutex.withLock {
            ensureActive()
            withContext(NonCancellable) {
                var id: Long? = null
                var granted = false
                val resolver = context.contentResolver
                val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
                try {
                    if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
                        resolver.takePersistableUriPermission(uri, read)
                        granted = true
                    }
                    database.withTransaction {
                        val song = Song(
                            title = title,
                            uri = uri.toString(),
                            durationMs = if (durationMs > 0) durationMs else frames * 1000 / PIPELINE_SAMPLE_RATE,
                        )
                        val songId = database.songDao().insert(song)
                        id = songId
                        FilePromote.file(part, MixCache.cacheFile(context, songId))
                    }
                } catch (failure: Throwable) {
                    id?.let { MixCache.delete(context, it) }
                    if (granted) {
                        runCatching { resolver.releasePersistableUriPermission(uri, read) }
                            .onFailure { failure.addSuppressed(it) }
                    }
                    throw failure
                }
            }
        }
    } finally {
        part.delete()
    }
}
