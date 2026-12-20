package com.bandmr.app.rhythm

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

internal enum class BeatModel(
    val id: String,
    val label: String,
    val description: String,
    val url: String,
    val sha256: String,
    val fileName: String,
    val sizeBytes: Long,
    /** 공용 logmel 전처리(~4.5 MB)를 포함한 최초 다운로드 기준 대략 용량(MB). */
    val approxSizeMb: Int,
) {
    SMALL(
        id = "small0",
        label = "소형 (small0)",
        description = "빠르고 가볍게 BPM과 박 위치를 측정해요",
        url = "$RELEASE_BASE/beat_this_small0.onnx",
        sha256 = "53fda6e96afae7f44d898fa5f020272eda967a92839306bf7a3d0898fb8a0d9a",
        fileName = "beat_this_small0.onnx",
        sizeBytes = 10_555_642L,
        approxSizeMb = 15,
    ),
    FINAL(
        id = "final0",
        label = "일반 (final0)",
        description = "소형 모델보다 더 정밀하게 BPM과 박 위치를 측정해요. 분석에 시간이 조금 더 걸릴 수 있어요",
        url = "$RELEASE_BASE/beat_this_final0.onnx",
        sha256 = "a7e2c68b27f9db6a73416017f784ea8551a01373f4955a98db018827760c4a14",
        fileName = "beat_this_final0.onnx",
        sizeBytes = 83_162_700L,
        approxSizeMb = 88,
    );

    companion object {
        fun findById(id: String?) = entries.firstOrNull { it.id == id }
        fun fromId(id: String?) = findById(id) ?: SMALL
    }
}

internal data class BeatModelFiles(val frontend: File, val detector: File)

internal class BeatModelUnavailable(val model: BeatModel) :
    IllegalStateException("설정에서 '${model.label}' 모델을 다운로드해 주세요.")

/** Beat This! 모델(`small0`, `final0`)과 공용 `logmel.onnx`의 다운로드·삭제·상태 관리. */
internal class BeatModelManager internal constructor(
    filesDir: File,
    private val cacheDir: File,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val downloader: suspend (File, String, String, (Float) -> Unit) -> Unit = ::downloadPinnedModel,
) {
    constructor(context: Context, scope: CoroutineScope) :
        this(context.filesDir, context.cacheDir, scope)

    private val folder = File(filesDir, "rhythm_models")
    internal val logmelFile = File(File(folder, "logmel"), LOGMEL_FILE_NAME)
    internal val logmelMarker = File(logmelFile.parentFile, ModelManager.SHA_MARKER)
    private val logmelPartial = File(cacheDir, "rhythm_logmel.tmp")

    private val lock = Mutex()
    private val activeDownloads = ConcurrentHashMap<BeatModel, Job>()
    private val _states = MutableStateFlow(BeatModel.entries.associateWith<BeatModel, ModelState> { ModelState.Checking })
    val states: StateFlow<Map<BeatModel, ModelState>> = _states.asStateFlow()

    internal fun modelFile(model: BeatModel): File = File(File(folder, model.id), model.fileName)
    internal fun shaMarker(model: BeatModel): File = File(File(folder, model.id), ModelManager.SHA_MARKER)
    private fun partialFile(model: BeatModel): File = File(cacheDir, "rhythm_${model.id}.tmp")

    private val initialized = scope.async(ioDispatcher) {
        val frontendResult = runCatching {
            ModelManager.retainPinnedModel(logmelFile, LOGMEL_SHA256, logmelMarker)
        }
        val frontendFailure = frontendResult.exceptionOrNull()
        if (frontendFailure is CancellationException) throw frontendFailure
        val frontendReady = frontendResult.getOrDefault(false)

        BeatModel.entries.forEach { model ->
            val state = try {
                val detectorReady = ModelManager.retainPinnedModel(modelFile(model), model.sha256, shaMarker(model))
                when {
                    frontendFailure != null -> ModelState.Failed(frontendFailure.message ?: "BPM 모델 파일을 확인하지 못했어요.")
                    frontendReady && detectorReady -> ModelState.Ready
                    else -> ModelState.NotDownloaded
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ModelState.Failed(failure.message ?: "BPM 모델 파일을 확인하지 못했어요.")
            }
            setState(model, state)
        }
    }

    fun isDownloaded(model: BeatModel): Boolean =
        _states.value[model] == ModelState.Ready && logmelFile.isFile && modelFile(model).isFile

    /** 시작 검증을 기다린 뒤에만 추론 입력으로 모델을 공개한다. */
    suspend fun requireFiles(model: BeatModel): BeatModelFiles {
        initialized.await()
        if (!isDownloaded(model)) throw BeatModelUnavailable(model)
        return BeatModelFiles(logmelFile, modelFile(model))
    }

    fun cancelDownload(model: BeatModel) {
        activeDownloads[model]?.cancel()
    }

    /** 앱 밖으로 나가도 이어지도록 [BackgroundTransfers]로 FGS를 유지한다. */
    suspend fun download(model: BeatModel) = lock.withLock {
        initialized.await()
        if (isDownloaded(model)) return@withLock
        val job = currentCoroutineContext()[Job]
        if (job != null) activeDownloads[model] = job
        setState(model, ModelState.Downloading(0f))
        var promoted = false
        try {
            BackgroundTransfers.keepAlive {
                withContext(ioDispatcher) {
                    val frontendReady = ModelManager.retainPinnedModel(logmelFile, LOGMEL_SHA256, logmelMarker)
                    val detectorReady = ModelManager.retainPinnedModel(modelFile(model), model.sha256, shaMarker(model))
                    val totalBytes = (if (frontendReady) 0L else LOGMEL_BYTES) +
                        (if (detectorReady) 0L else model.sizeBytes)
                    var completedBytes = 0L
                    suspend fun fetch(partial: File, url: String, sha256: String, bytes: Long) {
                        downloader(partial, url, sha256) { progress ->
                            val overall = (completedBytes + progress * bytes) / totalBytes
                            setState(model, ModelState.Downloading(overall.coerceIn(0f, 1f)))
                        }
                        completedBytes += bytes
                    }

                    if (!frontendReady) {
                        fetch(logmelPartial, LOGMEL_URL, LOGMEL_SHA256, LOGMEL_BYTES)
                        currentCoroutineContext().ensureActive()
                        FilePromote.file(logmelPartial, logmelFile)
                        logmelMarker.writeText(LOGMEL_SHA256)
                    }

                    if (!detectorReady) {
                        currentCoroutineContext().ensureActive()
                        val partial = partialFile(model)
                        fetch(partial, model.url, model.sha256, model.sizeBytes)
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
            setState(model, ModelState.Failed(failure.message ?: "BPM 모델을 다운로드하지 못했어요."))
            throw failure
        } finally {
            if (job != null) activeDownloads.remove(model, job)
        }
    }

    suspend fun delete(model: BeatModel) = lock.withLock {
        initialized.await()
        withContext(ioDispatcher) {
            shaMarker(model).delete()
            modelFile(model).delete()
            partialFile(model).delete()
            if (BeatModel.entries.none { modelFile(it).isFile }) {
                logmelMarker.delete()
                logmelFile.delete()
                logmelPartial.delete()
            }
        }
        setState(model, ModelState.NotDownloaded)
    }

    private fun setState(model: BeatModel, state: ModelState) {
        _states.update { it + (model to state) }
    }

    internal companion object {
        const val LOGMEL_FILE_NAME = "logmel.onnx"
        const val LOGMEL_URL = "$RELEASE_BASE/$LOGMEL_FILE_NAME"
        const val LOGMEL_SHA256 = "f5afa499f5a42b05ea89a214561170cd4b76f92d67d3227f7c9833e8d79bbb43"
        const val LOGMEL_BYTES = 4_468_830L
    }
}
