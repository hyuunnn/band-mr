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
    val description: String,
    val url: String,
    val sha256: String,
    val fileName: String,
    val approxSizeMb: Int,
) {
    BTC_LARGE(
        id = "chordmini_btc_170",
        label = "ChordMini BTC 170종 (2026)",
        description = "메이저·마이너·7th·maj7·sus·dim 등 170종 코드를 분석해요",
        url = "$RELEASE_BASE/chordmini_btc_170.onnx",
        sha256 = "a52b533301b5b8532e9528b88f463e3fa742b4b238e394195f55bf3a3f4b1f69",
        fileName = "chordmini_btc_170.onnx",
        approxSizeMb = 12,
    );
}

internal class ChordModelUnavailable(val model: ChordModel) :
    IllegalStateException("설정에서 '${model.label}' 코드 분석 모델을 다운로드해 주세요.")

/** BTC 코드 분석 모델의 다운로드·SHA-256 핀 검증·삭제·상태 관리. */
internal class ChordModelManager internal constructor(
    filesDir: File,
    private val cacheDir: File,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val downloader: suspend (File, String, String, (Float) -> Unit) -> Unit = ::downloadPinnedModel,
) {
    constructor(context: Context, scope: CoroutineScope) :
        this(context.filesDir, context.cacheDir, scope)

    private val folder = File(filesDir, "chord_models")
    private val lock = Mutex()
    private val activeDownloads = ConcurrentHashMap<ChordModel, Job>()
    private val _states = MutableStateFlow(ChordModel.entries.associateWith<ChordModel, ModelState> { ModelState.Checking })
    val states: StateFlow<Map<ChordModel, ModelState>> = _states.asStateFlow()

    internal fun modelFile(model: ChordModel): File = File(File(folder, model.id), model.fileName)
    internal fun shaMarker(model: ChordModel): File = File(File(folder, model.id), ModelManager.SHA_MARKER)
    private fun partialFile(model: ChordModel): File = File(cacheDir, "chord_${model.id}.tmp")

    private val initialized = scope.async(ioDispatcher) {
        ChordModel.entries.forEach { model ->
            val state = try {
                val ready = ModelManager.retainPinnedModel(modelFile(model), model.sha256, shaMarker(model))
                if (ready) ModelState.Ready else ModelState.NotDownloaded
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ModelState.Failed(failure.message ?: "코드 분석 모델 파일을 확인하지 못했어요.")
            }
            setState(model, state)
        }
    }

    fun isDownloaded(model: ChordModel = ChordModel.BTC_LARGE): Boolean =
        _states.value[model] == ModelState.Ready && modelFile(model).isFile

    /**
     * 상태가 Ready인데 모델 파일이 사라진 경우 실제 상태(NotDownloaded)로 되돌리고 다운로드 가능 여부를 반환한다.
     * 다른 작업이 상태를 바꾼 뒤에는 덮어쓰지 않도록 현재 상태가 여전히 Ready일 때만 전이한다.
     */
    fun reconcileDownloadState(model: ChordModel = ChordModel.BTC_LARGE): Boolean {
        _states.update { states ->
            if (states[model] == ModelState.Ready && !modelFile(model).isFile) {
                states + (model to ModelState.NotDownloaded)
            } else {
                states
            }
        }
        return isDownloaded(model)
    }

    suspend fun requireFile(model: ChordModel = ChordModel.BTC_LARGE): File {
        initialized.await()
        if (!reconcileDownloadState(model)) throw ChordModelUnavailable(model)
        return modelFile(model)
    }

    fun cancelDownload(model: ChordModel) {
        activeDownloads[model]?.cancel()
    }

    suspend fun download(model: ChordModel) = lock.withLock {
        initialized.await()
        if (isDownloaded(model)) return@withLock
        val job = currentCoroutineContext()[Job]
        if (job != null) activeDownloads[model] = job
        setState(model, ModelState.Downloading(0f))
        var promoted = false
        try {
            BackgroundTransfers.keepAlive {
                withContext(ioDispatcher) {
                    val ready = ModelManager.retainPinnedModel(modelFile(model), model.sha256, shaMarker(model))
                    if (!ready) {
                        val partial = partialFile(model)
                        downloader(partial, model.url, model.sha256) { progress ->
                            setState(model, ModelState.Downloading(progress.coerceIn(0f, 1f)))
                        }
                        currentCoroutineContext().ensureActive()
                        FilePromote.file(partial, modelFile(model))
                        shaMarker(model).writeText(model.sha256)
                    }
                    promoted = true
                }
            }
            setState(model, ModelState.Ready)
        } catch (cancelled: CancellationException) {
            setState(model, if (promoted) ModelState.Ready else ModelState.NotDownloaded)
            throw cancelled
        } catch (failure: Throwable) {
            setState(model, ModelState.Failed(failure.message ?: "코드 분석 모델을 다운로드하지 못했어요."))
            throw failure
        } finally {
            if (job != null) activeDownloads.remove(model, job)
        }
    }

    suspend fun delete(model: ChordModel) = lock.withLock {
        initialized.await()
        withContext(ioDispatcher) {
            shaMarker(model).delete()
            modelFile(model).delete()
            partialFile(model).delete()
        }
        setState(model, ModelState.NotDownloaded)
    }

    private fun setState(model: ChordModel, state: ModelState) {
        _states.update { it + (model to state) }
    }
}
