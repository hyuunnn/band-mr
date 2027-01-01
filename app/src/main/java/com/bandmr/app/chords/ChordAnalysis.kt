package com.bandmr.app.chords

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.MixCache
import com.bandmr.app.data.AppDatabase
import com.bandmr.app.data.ChordSegmentsCodec
import com.bandmr.app.data.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface ChordStatus {
    data class Analyzing(val model: ChordModel, val progress: Float = 0f) : ChordStatus
    data class ModelUnavailable(val model: ChordModel) : ChordStatus
    data class Failed(val message: String) : ChordStatus
}

/** 곡별 원곡 코드·조성을 사전 1회 분석해 Room DB(`song_chords`)에 캐싱한다. */
internal class ChordAnalysis(
    private val context: Context,
    private val database: AppDatabase,
    private val models: ChordModelManager,
) {
    private val mutableStatus = MutableStateFlow<Map<Long, ChordStatus>>(emptyMap())
    val status = mutableStatus.asStateFlow()

    /**
     * 곡별 분석 저장 성공 회수. DB 커밋 직후 상태만 먼저 지워지고 Room 방출이 늦게 와도
     * 화면이 완료 전환을 구분해 중복 분석 시작을 막을 수 있게 한다.
     */
    private val mutableCompletedEpoch = MutableStateFlow<Map<Long, Long>>(emptyMap())
    val completedEpoch = mutableCompletedEpoch.asStateFlow()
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

    suspend fun saveCapo(songId: Long, capo: Int) = writeMutex.withLock {
        database.songChordsDao().setCapo(songId, capo.coerceIn(0, 11))
    }

    suspend fun analyze(song: Song, onProgress: (Float) -> Unit = {}) {
        val songId = song.id
        val dao = database.songChordsDao()
        var failure: ChordStatus? = null
        val model = ChordModel.BTC_LARGE
        try {
            mutableStatus.update { it + (songId to ChordStatus.Analyzing(model, 0f)) }
            val modelFile = models.requireFile(model)
            val result = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val wav = MixCache.prepare(context, songId, song.uri.toUri()) { job.ensureActive() }
                if (!models.reconcileDownloadState(model)) throw ChordModelUnavailable(model)
                ChordAnalyzer(modelFile).analyze(
                    file = wav,
                    onProgress = { p ->
                        mutableStatus.update { it + (songId to ChordStatus.Analyzing(model, p)) }
                        onProgress(p)
                    },
                    checkCancelled = { job.ensureActive() },
                )
            }
            if (result == null) {
                failure = ChordStatus.Failed("곡에서 코드를 추출하지 못했어요.")
            } else {
                val blob = ChordSegmentsCodec.encode(result.segments)
                writeMutex.withLock {
                    dao.upsertAnalysis(
                        songId = songId,
                        segmentsBlob = blob,
                        keyTonic = result.key?.tonic,
                        keyIsMinor = result.key?.isMinor ?: false,
                        analyzedModel = model.id,
                    )
                    mutableCompletedEpoch.update { it + (songId to ((it[songId] ?: 0L) + 1L)) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (missing: ChordModelUnavailable) {
            failure = ChordStatus.ModelUnavailable(missing.model)
        } catch (invalid: InvalidInputWavException) {
            MixCache.delete(context, songId)
            failure = ChordStatus.Failed("오디오 캐시가 손상되어 정리했어요. 다시 분석해 주세요.")
            Log.w("ChordAnalysis", "손상된 입력 WAV 정리", invalid)
        } catch (error: Exception) {
            if (!models.reconcileDownloadState(model)) {
                failure = ChordStatus.ModelUnavailable(model)
            } else {
                failure = ChordStatus.Failed("코드 분석에 실패했어요. 다시 시도해 주세요.")
                Log.w("ChordAnalysis", "코드 분석 실패", error)
            }
        } finally {
            mutableStatus.update {
                failure?.let { failed -> it + (songId to failed) } ?: (it - songId)
            }
        }
    }
}
