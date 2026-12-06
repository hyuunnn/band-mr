package com.bandmr.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.withTransaction
import com.bandmr.app.audio.MixCache
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.io.FilePromote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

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
