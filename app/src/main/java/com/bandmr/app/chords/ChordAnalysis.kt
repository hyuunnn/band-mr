package com.bandmr.app.chords

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.MixCache
import com.bandmr.app.data.AppDatabase
import com.bandmr.app.data.ChordSegmentsCodec
import com.bandmr.app.data.SettingsStore
import com.bandmr.app.data.Song
import com.bandmr.app.data.SongChords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface ChordStatus {
    data class Analyzing(val model: ChordModel, val progress: Float = 0f) : ChordStatus
    data class ModelUnavailable(val model: ChordModel) : ChordStatus
    data class Failed(val message: String, val model: ChordModel? = null) : ChordStatus
}

internal fun pruneModelErrors(
    statuses: Map<Long, ChordStatus>,
    models: Set<ChordModel>,
): Map<Long, ChordStatus> {
    if (models.isEmpty() || statuses.isEmpty()) return statuses
    val staleIds = statuses.entries.mapNotNull { (songId, status) ->
        val clear = when (status) {
            is ChordStatus.Failed -> status.model != null && status.model in models
            is ChordStatus.ModelUnavailable -> status.model in models
            is ChordStatus.Analyzing -> false
        }
        if (clear) songId else null
    }
    return if (staleIds.isEmpty()) statuses else statuses - staleIds.toSet()
}

/** 마지막으로 DB에 저장한 코드 분석 결과. Room이 새 행을 방출하기 전 중복 분석을 막는 데 쓴다. */
internal class ChordCommit(
    val segmentsBlob: ByteArray,
    val keyTonic: Int?,
    val keyIsMinor: Boolean,
    val analyzedModel: String,
) {
    fun matches(saved: SongChords?): Boolean =
        saved != null &&
            saved.analyzedModel == analyzedModel &&
            saved.keyTonic == keyTonic &&
            saved.keyIsMinor == keyIsMinor &&
            saved.segmentsBlob.contentEquals(segmentsBlob)
}

/** 곡별 원곡 코드·조성을 사전 1회 분석해 Room DB(`song_chords`)에 캐싱한다. */
internal class ChordAnalysis(
    private val context: Context,
    private val database: AppDatabase,
    private val settings: SettingsStore,
    private val models: ChordModelManager,
) {
    private val mutableStatus = MutableStateFlow<Map<Long, ChordStatus>>(emptyMap())
    val status = mutableStatus.asStateFlow()

    /**
     * 곡별 마지막 커밋 결과. Room의 새 행이 도착하기 전에도 화면이 저장 완료 전환을 구분해
     * 중복 분석 시작을 막을 수 있게 한다.
     */
    private val mutableLastCommit = MutableStateFlow<Map<Long, ChordCommit>>(emptyMap())
    val lastCommit = mutableLastCommit.asStateFlow()
    private val writeMutex = Mutex()

    fun reportFailure(songId: Long, message: String) {
        mutableStatus.update { it + (songId to ChordStatus.Failed(message)) }
    }

    fun reportUnavailable(songId: Long, model: ChordModel) {
        mutableStatus.update { it + (songId to ChordStatus.ModelUnavailable(model)) }
    }

    fun clearError(songId: Long) {
        mutableStatus.update { current ->
            val existing = current[songId]
            if (existing == null || existing is ChordStatus.Analyzing) current else current - songId
        }
    }

    /** 모델이 삭제·재설치되었을 때 해당 모델의 이전 실패·미설치 상태를 모든 곡에서 정리한다. */
    fun clearModelErrors(models: Set<ChordModel>) {
        if (models.isEmpty()) return
        mutableStatus.update { current -> pruneModelErrors(current, models) }
    }

    suspend fun saveCapo(songId: Long, capo: Int) = writeMutex.withLock {
        database.songChordsDao().setCapo(songId, capo.coerceIn(0, 11))
    }

    suspend fun analyze(song: Song, onProgress: (Float) -> Unit = {}) {
        val songId = song.id
        val dao = database.songChordsDao()
        var failure: ChordStatus? = null
        var model: ChordModel? = null
        try {
            val selectedModel = settings.chordModel.first()
            model = selectedModel
            mutableStatus.update { it + (songId to ChordStatus.Analyzing(selectedModel, 0f)) }
            val files = models.requireFiles(selectedModel)
            val result = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val wav = MixCache.prepare(context, songId, song.uri.toUri()) { job.ensureActive() }
                if (!models.reconcileDownloadState(selectedModel)) throw ChordModelUnavailable(selectedModel)
                ChordAnalyzer(files.btc, files.cnnLstm).analyze(
                    file = wav,
                    onProgress = { p ->
                        mutableStatus.update { it + (songId to ChordStatus.Analyzing(selectedModel, p)) }
                        onProgress(p)
                    },
                    checkCancelled = { job.ensureActive() },
                )
            }
            if (result == null) {
                failure = ChordStatus.Failed("곡에서 코드를 추출하지 못했어요.", selectedModel)
            } else {
                val keyTonic = result.key?.tonic
                val keyIsMinor = result.key?.isMinor ?: false
                val blob = ChordSegmentsCodec.encode(result.segments)
                writeMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    // DB 행과 마지막 커밋 표시가 취소로 갈라지지 않게 짧은 확정 구간만 보호한다.
                    withContext(NonCancellable) {
                        dao.upsertAnalysis(
                            songId = songId,
                            segmentsBlob = blob,
                            keyTonic = keyTonic,
                            keyIsMinor = keyIsMinor,
                            analyzedModel = selectedModel.id,
                        )
                        val commit = ChordCommit(blob, keyTonic, keyIsMinor, selectedModel.id)
                        mutableLastCommit.update { it + (songId to commit) }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (missing: ChordModelUnavailable) {
            failure = ChordStatus.ModelUnavailable(missing.model)
        } catch (invalid: InvalidInputWavException) {
            MixCache.delete(context, songId)
            failure = ChordStatus.Failed("오디오 캐시가 손상되어 정리했어요. 다시 분석해 주세요.", model)
            Log.w("ChordAnalysis", "손상된 입력 WAV 정리", invalid)
        } catch (error: Exception) {
            val activeModel = model
            if (activeModel != null && !models.reconcileDownloadState(activeModel)) {
                failure = ChordStatus.ModelUnavailable(activeModel)
            } else {
                failure = ChordStatus.Failed("코드 분석에 실패했어요. 다시 시도해 주세요.", activeModel)
                Log.w("ChordAnalysis", "코드 분석 실패", error)
            }
        } finally {
            mutableStatus.update {
                failure?.let { failed -> it + (songId to failed) } ?: (it - songId)
            }
        }
    }
}
