package com.bandmr.app.chords

import android.content.Context
import com.bandmr.app.io.FilePromote
import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.downloadPinnedModel
import com.bandmr.app.transfer.BackgroundTransfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val RELEASE_BASE = "https://github.com/hyuunnn/band-mr/releases/download/model-v4"

internal enum class ChordModel(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val approxSizeMb: Int,
) {
    BTC_LARGE(
        id = "chordmini_btc_170",
        label = "ChordMini BTC 170종 (단독)",
        shortLabel = "BTC 단독",
        description = "빠르고 가볍게 170종 코드와 원곡 키를 분석해요",
        approxSizeMb = 12,
    ),
    ENSEMBLE(
        id = "chord_ensemble_v1",
        label = "BTC + CNN-LSTM 앙상블 (슬래시 코드)",
        shortLabel = "앙상블",
        description = "BTC 170종과 CNN-LSTM 5-Fold를 함께 사용해 슬래시 코드(G/B, D/F♯ 등)와 코드 정확도를 높여요. 슬래시 코드는 베이스 추정이라 참고용으로 봐 주세요.",
        approxSizeMb = 22,
    );

    companion object {
        fun findById(id: String?) = entries.firstOrNull { it.id == id }
        fun fromId(id: String?) = findById(id) ?: BTC_LARGE
    }
}

internal data class ChordModelFiles(
    val btc: File,
    val cnnLstm: File? = null,
)

internal class ChordModelUnavailable(val model: ChordModel) :
    IllegalStateException("설정에서 '${model.label}' 코드 분석 모델을 다운로드해 주세요.")

/**
 * 코드 분석 모델(`ChordMini BTC 170종` 단독 및 `BTC + CNN-LSTM 5-Fold` 앙상블)의
 * 다운로드·SHA-256 핀 검증·삭제·상태 관리.
 *
 * `ENSEMBLE`은 `chordmini_btc_170.onnx`를 `BTC_LARGE`와 공유하고 보조 모델 `chord_cnn_lstm.onnx`를
 * 함께 내려받는다. `BTC_LARGE`가 이미 설치돼 있으면 앙상블 다운로드 시 보조 모델만 받는다.
 */
internal class ChordModelManager internal constructor(
    filesDir: File,
    private val cacheDir: File,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val downloader: suspend (File, String, String, (Float) -> Unit) -> Unit = ::downloadPinnedModel,
    private val onModelsChanged: (Set<ChordModel>) -> Unit = {},
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        onModelsChanged: (Set<ChordModel>) -> Unit = {},
    ) : this(context.filesDir, context.cacheDir, scope, onModelsChanged = onModelsChanged)

    private val folder = File(filesDir, "chord_models")
    private val lock = Mutex()
    private val activeDownloads = ConcurrentHashMap<ChordModel, Job>()
    private val _states = MutableStateFlow(ChordModel.entries.associateWith<ChordModel, ModelState> { ModelState.Checking })
    val states: StateFlow<Map<ChordModel, ModelState>> = _states.asStateFlow()
    private val _ensembleDownloadIncremental = MutableStateFlow(false)

    /** 앙상블 다운로드가 이미 설치된 BTC를 재사용해 보조 모델(약 10 MB)만 추가 수신 중인지 여부. */
    val ensembleDownloadIncremental: StateFlow<Boolean> = _ensembleDownloadIncremental.asStateFlow()

    internal val btcFile: File = File(File(folder, BTC_DIR), BTC_FILE_NAME)
    internal val btcMarker: File = File(btcFile.parentFile, ModelManager.SHA_MARKER)
    private val btcPartial: File = File(cacheDir, "chord_${BTC_DIR}.tmp")

    internal val cnnLstmFile: File = File(File(folder, CNN_LSTM_DIR), CNN_LSTM_FILE_NAME)
    internal val cnnLstmMarker: File = File(cnnLstmFile.parentFile, ModelManager.SHA_MARKER)
    private val cnnLstmPartial: File = File(cacheDir, "chord_${CNN_LSTM_DIR}.tmp")

    private fun requiredFilesExist(model: ChordModel): Boolean = when (model) {
        ChordModel.BTC_LARGE -> btcFile.isFile
        ChordModel.ENSEMBLE -> btcFile.isFile && cnnLstmFile.isFile
    }

    private val initialized = scope.async(ioDispatcher) {
        val btcResult = runCatching {
            ModelManager.retainPinnedModel(btcFile, BTC_SHA256, btcMarker)
        }
        val btcFailure = btcResult.exceptionOrNull()
        if (btcFailure is CancellationException) throw btcFailure
        val btcReady = btcResult.getOrDefault(false)

        val btcState = when {
            btcFailure != null -> ModelState.Failed(btcFailure.message ?: "코드 분석 모델 파일을 확인하지 못했어요.")
            btcReady -> ModelState.Ready
            else -> ModelState.NotDownloaded
        }
        setState(ChordModel.BTC_LARGE, btcState)

        val ensembleState = try {
            val cnnReady = ModelManager.retainPinnedModel(cnnLstmFile, CNN_LSTM_SHA256, cnnLstmMarker)
            when {
                btcFailure != null -> ModelState.Failed(btcFailure.message ?: "코드 분석 모델 파일을 확인하지 못했어요.")
                btcReady && cnnReady -> ModelState.Ready
                else -> ModelState.NotDownloaded
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ModelState.Failed(failure.message ?: "코드 분석 모델 파일을 확인하지 못했어요.")
        }
        setState(ChordModel.ENSEMBLE, ensembleState)
    }

    fun isDownloaded(model: ChordModel): Boolean =
        _states.value[model] == ModelState.Ready && requiredFilesExist(model)

    /**
     * 상태가 Ready인데 필요한 모델 파일이 사라진 경우 실제 상태(NotDownloaded)로 되돌리고
     * 대상 모델이 여전히 사용 가능(Ready)한지 반환한다.
     * update 람다 안에서 현재 Ready 상태와 파일 존재를 함께 확인해 동시 승격과의 경쟁을 막는다.
     */
    fun reconcileDownloadState(model: ChordModel): Boolean {
        var ready = false
        val invalidated = LinkedHashSet<ChordModel>()
        _states.update { states ->
            invalidated.clear()
            var next = states
            val checkBtc = states[ChordModel.BTC_LARGE] == ModelState.Ready ||
                states[ChordModel.ENSEMBLE] == ModelState.Ready
            val btcExists = if (checkBtc) btcFile.isFile else false
            if (states[ChordModel.BTC_LARGE] == ModelState.Ready && !btcExists) {
                next = next + (ChordModel.BTC_LARGE to ModelState.NotDownloaded)
                invalidated += ChordModel.BTC_LARGE
            }
            if (states[ChordModel.ENSEMBLE] == ModelState.Ready) {
                val cnnExists = if (btcExists) cnnLstmFile.isFile else false
                if (!btcExists || !cnnExists) {
                    next = next + (ChordModel.ENSEMBLE to ModelState.NotDownloaded)
                    invalidated += ChordModel.ENSEMBLE
                }
            }
            ready = next[model] == ModelState.Ready
            next
        }
        if (invalidated.isNotEmpty()) onModelsChanged(invalidated)
        return ready
    }

    suspend fun requireFiles(model: ChordModel): ChordModelFiles {
        initialized.await()
        if (!reconcileDownloadState(model)) throw ChordModelUnavailable(model)
        return when (model) {
            ChordModel.BTC_LARGE -> ChordModelFiles(btc = btcFile, cnnLstm = null)
            ChordModel.ENSEMBLE -> ChordModelFiles(btc = btcFile, cnnLstm = cnnLstmFile)
        }
    }

    fun cancelDownload(model: ChordModel) {
        activeDownloads[model]?.cancel()
    }

    suspend fun download(model: ChordModel) = lock.withLock {
        initialized.await()
        if (isDownloaded(model)) return@withLock
        val job = currentCoroutineContext()[Job]
        if (job != null) activeDownloads[model] = job
        val btcWasReady = _states.value[ChordModel.BTC_LARGE] == ModelState.Ready
        if (model == ChordModel.ENSEMBLE) {
            _ensembleDownloadIncremental.value = btcWasReady && btcFile.isFile
        }
        setState(model, ModelState.Downloading(0f))
        var btcPromoted = false
        var btcChanged = false
        var ensemblePromoted = false
        try {
            BackgroundTransfers.keepAlive {
                withContext(ioDispatcher) {
                    val btcReady = ModelManager.retainPinnedModel(btcFile, BTC_SHA256, btcMarker)
                    val needCnn = model == ChordModel.ENSEMBLE
                    if (needCnn) {
                        _ensembleDownloadIncremental.value = btcReady
                    }
                    val cnnReady = if (needCnn) {
                        ModelManager.retainPinnedModel(cnnLstmFile, CNN_LSTM_SHA256, cnnLstmMarker)
                    } else {
                        false
                    }
                    btcPromoted = btcReady
                    if (btcReady && !btcWasReady) {
                        btcChanged = true
                        setState(ChordModel.BTC_LARGE, ModelState.Ready)
                    }

                    val totalBytes = (if (btcReady) 0L else BTC_BYTES) +
                        (if (needCnn && !cnnReady) CNN_LSTM_BYTES else 0L)
                    var completedBytes = 0L

                    suspend fun fetch(partial: File, url: String, sha256: String, bytes: Long) {
                        downloader(partial, url, sha256) { progress ->
                            val overall = if (totalBytes > 0L) {
                                (completedBytes + progress * bytes) / totalBytes
                            } else {
                                progress
                            }
                            setState(model, ModelState.Downloading(overall.coerceIn(0f, 1f)))
                        }
                        completedBytes += bytes
                    }

                    if (!btcReady) {
                        fetch(btcPartial, BTC_URL, BTC_SHA256, BTC_BYTES)
                        currentCoroutineContext().ensureActive()
                        FilePromote.file(btcPartial, btcFile)
                        runCatching { btcMarker.writeText(BTC_SHA256) }
                        btcPromoted = true
                        btcChanged = true
                        setState(ChordModel.BTC_LARGE, ModelState.Ready)
                    }

                    if (needCnn) {
                        if (!cnnReady) {
                            currentCoroutineContext().ensureActive()
                            fetch(cnnLstmPartial, CNN_LSTM_URL, CNN_LSTM_SHA256, CNN_LSTM_BYTES)
                            currentCoroutineContext().ensureActive()
                            FilePromote.file(cnnLstmPartial, cnnLstmFile)
                            runCatching { cnnLstmMarker.writeText(CNN_LSTM_SHA256) }
                        }
                        ensemblePromoted = true
                    } else if (btcPromoted && cnnLstmFile.isFile) {
                        // 보조 모델이 이미 남아 있었다면 같은 IO 블록 안에서 검증해 취소 경계 누락 없이 앙상블도 복구한다.
                        val cnnValid = try {
                            ModelManager.retainPinnedModel(cnnLstmFile, CNN_LSTM_SHA256, cnnLstmMarker)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (cnnValid) ensemblePromoted = true
                    }
                }
            }
            syncStatesAfterDownload(
                model = model,
                btcPromoted = btcPromoted,
                btcChanged = btcChanged,
                ensemblePromoted = ensemblePromoted,
                failureMessage = null,
            )
        } catch (cancelled: CancellationException) {
            syncStatesAfterDownload(
                model = model,
                btcPromoted = btcPromoted,
                btcChanged = btcChanged,
                ensemblePromoted = ensemblePromoted,
                failureMessage = null,
            )
            throw cancelled
        } catch (failure: Throwable) {
            syncStatesAfterDownload(
                model = model,
                btcPromoted = btcPromoted,
                btcChanged = btcChanged,
                ensemblePromoted = ensemblePromoted,
                failureMessage = failure.message ?: "코드 분석 모델을 다운로드하지 못했어요.",
            )
            throw failure
        } finally {
            if (model == ChordModel.ENSEMBLE) _ensembleDownloadIncremental.value = false
            if (job != null) activeDownloads.remove(model, job)
        }
    }

    private fun syncStatesAfterDownload(
        model: ChordModel,
        btcPromoted: Boolean,
        btcChanged: Boolean,
        ensemblePromoted: Boolean,
        failureMessage: String?,
    ) {
        val readyModels = LinkedHashSet<ChordModel>()
        val changedModels = LinkedHashSet<ChordModel>()
        if (btcPromoted) {
            setState(ChordModel.BTC_LARGE, ModelState.Ready)
            readyModels += ChordModel.BTC_LARGE
            if (btcChanged) changedModels += ChordModel.BTC_LARGE
        } else if (!btcFile.isFile) {
            reconcileDownloadState(ChordModel.BTC_LARGE)
        }

        if (ensemblePromoted) {
            setState(ChordModel.ENSEMBLE, ModelState.Ready)
            readyModels += ChordModel.ENSEMBLE
            changedModels += ChordModel.ENSEMBLE
        } else if (model == ChordModel.BTC_LARGE && btcPromoted && !cnnLstmFile.isFile) {
            // 이전 BTC 단계 실패로 남아 있던 앙상블 Failed 상태나 손상·유실된 보조 파일의 Ready 상태를 미설치로 정리한다.
            var ensembleWasReady = false
            _states.update { states ->
                ensembleWasReady = false
                val current = states[ChordModel.ENSEMBLE]
                if ((current is ModelState.Failed || current == ModelState.Ready) && !cnnLstmFile.isFile) {
                    ensembleWasReady = current == ModelState.Ready
                    states + (ChordModel.ENSEMBLE to ModelState.NotDownloaded)
                } else {
                    states
                }
            }
            if (ensembleWasReady) changedModels += ChordModel.ENSEMBLE
        }

        if (model !in readyModels) {
            setState(
                model,
                if (failureMessage != null) ModelState.Failed(failureMessage) else ModelState.NotDownloaded,
            )
        }
        if (changedModels.isNotEmpty()) onModelsChanged(changedModels)
    }

    suspend fun delete(model: ChordModel) = lock.withLock {
        initialized.await()
        withContext(ioDispatcher) {
            when (model) {
                ChordModel.BTC_LARGE -> {
                    // BTC를 지우면 앙상블도 실행할 수 없으므로 고아 파일이 남지 않게 보조 모델도 함께 정리한다.
                    btcMarker.delete()
                    btcFile.delete()
                    btcPartial.delete()
                    cnnLstmMarker.delete()
                    cnnLstmFile.delete()
                    cnnLstmPartial.delete()
                }
                ChordModel.ENSEMBLE -> {
                    cnnLstmMarker.delete()
                    cnnLstmFile.delete()
                    cnnLstmPartial.delete()
                }
            }
        }
        when (model) {
            ChordModel.BTC_LARGE -> {
                setState(ChordModel.BTC_LARGE, ModelState.NotDownloaded)
                setState(ChordModel.ENSEMBLE, ModelState.NotDownloaded)
                onModelsChanged(setOf(ChordModel.BTC_LARGE, ChordModel.ENSEMBLE))
            }
            ChordModel.ENSEMBLE -> {
                setState(ChordModel.ENSEMBLE, ModelState.NotDownloaded)
                onModelsChanged(setOf(ChordModel.ENSEMBLE))
            }
        }
    }

    private fun setState(model: ChordModel, state: ModelState) {
        _states.update { it + (model to state) }
    }

    internal companion object {
        const val BTC_DIR = "chordmini_btc_170"
        const val BTC_FILE_NAME = "chordmini_btc_170.onnx"
        const val BTC_URL = "$RELEASE_BASE/$BTC_FILE_NAME"
        const val BTC_SHA256 = "a52b533301b5b8532e9528b88f463e3fa742b4b238e394195f55bf3a3f4b1f69"
        const val BTC_BYTES = 12_688_866L

        const val CNN_LSTM_DIR = "chord_cnn_lstm"
        const val CNN_LSTM_FILE_NAME = "chord_cnn_lstm.onnx"
        const val CNN_LSTM_URL = "$RELEASE_BASE/$CNN_LSTM_FILE_NAME"
        const val CNN_LSTM_SHA256 = "d01a626d6ed28f651e08bbc1b31a2eca18040ef2b8bf27d02e59351ceb00b66f"
        const val CNN_LSTM_BYTES = 9_861_796L
    }
}
