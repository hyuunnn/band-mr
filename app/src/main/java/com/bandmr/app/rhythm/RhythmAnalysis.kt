package com.bandmr.app.rhythm

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.MixCache
import com.bandmr.app.data.AppDatabase
import com.bandmr.app.data.SettingsStore
import com.bandmr.app.data.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface RhythmStatus {
    data class Analyzing(val model: BeatModel) : RhythmStatus
    data class ModelUnavailable(val model: BeatModel) : RhythmStatus
    data class Failed(val message: String) : RhythmStatus
}

/** 모델별로 원곡의 박을 분석한다. 실패했을 때 이전 분석 결과와 수동 BPM 설정을 보존한다. */
internal class RhythmAnalysis(
    private val context: Context,
    private val database: AppDatabase,
    private val settings: SettingsStore,
    private val models: BeatModelManager,
) {
    private val mutableStatus = MutableStateFlow<Map<Long, RhythmStatus>>(emptyMap())
    val status = mutableStatus.asStateFlow()

    /**
     * 곡별 자동 측정 성공 회수. 동일 바이트 결과로 재측정이 완료됐을 때도 UI가 취소·실패와
     * 구분해 입력창과 확정 전 수동 BPM을 동기화할 수 있게 한다.
     */
    private val mutableCompletedEpoch = MutableStateFlow<Map<Long, Long>>(emptyMap())
    val completedEpoch = mutableCompletedEpoch.asStateFlow()

    // 자동 측정 저장(manualBpm = NULL)과 수동 BPM 저장을 직렬화해 커밋 순서와 완료 에포크를 일치시킨다.
    private val writeMutex = Mutex()

    suspend fun saveManualTempo(songId: Long, bpm: Double?, anchor: Long?): Long = writeMutex.withLock {
        val dao = database.songRhythmDao()
        dao.ensureSong(songId)
        dao.setManualTempo(songId, bpm, anchor)
        mutableCompletedEpoch.value[songId] ?: 0L
    }

    fun reportFailure(songId: Long, message: String) {
        mutableStatus.update { it + (songId to RhythmStatus.Failed(message)) }
    }

    fun reportUnavailable(songId: Long, model: BeatModel) {
        mutableStatus.update { it + (songId to RhythmStatus.ModelUnavailable(model)) }
    }

    /** 진행 중인 분석 상태는 보존하고 이전 오류·모델 미설치 상태만 지운다. */
    fun clearError(songId: Long) {
        mutableStatus.update { current ->
            val existing = current[songId]
            if (existing == null || existing is RhythmStatus.Analyzing) current else current - songId
        }
    }

    suspend fun measure(song: Song) {
        val songId = song.id
        val dao = database.songRhythmDao()
        var failure: RhythmStatus? = null
        var model: BeatModel? = null
        try {
            val selectedModel = settings.beatModel.first()
            model = selectedModel
            mutableStatus.update { it + (songId to RhythmStatus.Analyzing(selectedModel)) }
            val files = models.requireFiles(selectedModel)
            val beats = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val wav = MixCache.prepare(context, songId, song.uri.toUri()) { job.ensureActive() }
                if (!models.isDownloaded(selectedModel)) throw BeatModelUnavailable(selectedModel)
                BeatAnalyzer(files.frontend, files.detector).analyze(wav) { job.ensureActive() }
            }
            if (beats == null) {
                failure = RhythmStatus.Failed("자동 측정이 어려워요. BPM을 직접 설정할 수 있어요.")
            } else {
                writeMutex.withLock {
                    dao.ensureSong(songId)
                    dao.saveAnalysis(songId, beats.positions, beats.downbeats, selectedModel.id)
                    mutableCompletedEpoch.update { it + (songId to ((it[songId] ?: 0L) + 1L)) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (missing: BeatModelUnavailable) {
            failure = RhythmStatus.ModelUnavailable(missing.model)
        } catch (invalid: InvalidInputWavException) {
            // 손상·0프레임 캐시는 버려 다음 측정에서 원본을 다시 디코딩하게 한다.
            MixCache.delete(context, songId)
            failure = RhythmStatus.Failed("오디오 캐시가 손상되어 정리했어요. 다시 측정해 주세요.")
            Log.w("RhythmAnalysis", "손상된 입력 WAV 정리", invalid)
        } catch (error: Exception) {
            val activeModel = model
            if (activeModel != null && !models.isDownloaded(activeModel)) {
                failure = RhythmStatus.ModelUnavailable(activeModel)
            } else {
                failure = RhythmStatus.Failed("BPM 측정에 실패했어요. 다시 측정하거나 직접 설정할 수 있어요.")
                Log.w("RhythmAnalysis", "자동 BPM 측정 실패", error)
            }
        } finally {
            mutableStatus.update {
                failure?.let { failed -> it + (songId to failed) } ?: (it - songId)
            }
        }
    }

}
