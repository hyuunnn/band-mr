package com.bandmr.app

import android.app.Application
import android.system.Os
import android.util.Log
import androidx.core.net.toUri
import com.bandmr.app.audio.MixCache
import com.bandmr.app.audio.PlayerController
import com.bandmr.app.data.AppDatabase
import com.bandmr.app.data.LibrarySort
import com.bandmr.app.data.LocalImportTasks
import com.bandmr.app.data.cleanUpInterruptedLocalImports
import com.bandmr.app.data.SettingsStore
import com.bandmr.app.data.Song
import com.bandmr.app.export.Exporter
import com.bandmr.app.export.ExportTasks
import com.bandmr.app.io.SourceFiles
import com.bandmr.app.rhythm.BeatModelManager
import com.bandmr.app.rhythm.RhythmAnalysis
import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.transfer.BackgroundTransfers
import com.bandmr.app.transfer.TransferService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

private const val TAG = "BandMrApp"

class BandMrApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // ggml-vulkan 첫 구간 배치 크기를 단일 스레드 시작 시점에 제한해 Adreno TDR과 setenv 경합을 막는다.
        runCatching { Os.setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "20", false) }
        // ggml-opencl이 컴파일한 커널을 다음 실행에서 다시 쓰게 한다. 없으면 분리를 열 때마다 20초 넘게 다시 컴파일한다.
        runCatching { Os.setenv("GGML_OPENCL_KERNEL_CACHE_DIR", File(codeCacheDir, "opencl-kernels").path, false) }
        Locator.init(this)
        BackgroundTransfers.onTaskStarted = { TransferService.start(this) }
        cleanUpStaleFiles()
    }

    /**
     * 시작할 때 잔여 파일만 정리한다. 재생 캐시는 곡 추가 때 만들고, 없으면 재생·분리·내보내기가
     * 그 자리에서 만든다 — 여기서 전 곡을 다시 변환하면 사용자가 비운 캐시가 다음 실행에 되살아난다.
     */
    private fun cleanUpStaleFiles() {
        Locator.appScope.launch(Dispatchers.IO) {
            try {
                // 구 모델 정리·이전과 BPM 모델 핀 검증을 화면 진입 여부와 무관하게 시작 IO에서 기동한다.
                Locator.modelManager
                Locator.beatModels
                cleanUpInterruptedLocalImports(this@BandMrApp)
                val songs = Locator.songDao.getAllOnce()
                cleanUpOrphans(songs.mapTo(HashSet()) { it.id })
                cleanUpSourceFiles(songs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Log.w(TAG, "시작 정리 실패", failure)
            } finally {
                Locator.startupCleanup.complete(Unit)
            }
        }
    }

    /**
     * DB에 없는 곡의 잔여 파일 정리.
     * 곡 삭제와 백그라운드 작업(분리/캐시 준비)이 경쟁하면 스템·캐시가 고아로 남을 수 있다.
     */
    private fun cleanUpOrphans(validIds: Set<Long>) {
        MixCache.dir(this).listFiles()?.forEach { f ->
            val id = f.name.substringBefore('.').toLongOrNull()
            if (id == null || id !in validIds) f.delete()
        }
        StemFiles.dir(this).listFiles()?.forEach { d ->
            val id = d.name.toLongOrNull()
            if (id == null || id !in validIds) d.deleteRecursively()
        }
    }

    /**
     * 참조가 끊긴 다운로드 원본(filesDir/sources, 유튜브 임포트) 정리.
     * 곡 삭제와 DB 쓰기 경쟁으로 남은 고아 .part·원본을 제거한다.
     */
    private fun cleanUpSourceFiles(songs: List<Song>) {
        val referenced = songs.mapNotNullTo(HashSet()) { s ->
            s.uri.takeIf { it.startsWith("file://") }?.toUri()?.path
        }
        SourceFiles.dir(this).listFiles()?.forEach { f ->
            if (f.absolutePath !in referenced) f.delete()
        }
    }
}

/** 간단한 수동 DI 컨테이너 */
object Locator {
    private lateinit var appContext: Application

    /** 화면 수명과 무관하게 끝까지 실행되어야 하는 작업용 (모델 다운로드, 유튜브 임포트 등) */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 삭제된 곡의 캐시·원본 정리가 끝나야 새 임포트로 같은 경로를 사용할 수 있다. */
    internal val startupCleanup = CompletableDeferred<Unit>()

    fun init(app: Application) {
        appContext = app
    }

    val context: Application get() = appContext

    val database: AppDatabase by lazy { AppDatabase.build(appContext) }
    val songDao get() = database.songDao()

    /**
     * 첫 목록은 화면을 그리기 전에 읽고, 이후에는 화면 수명과 무관하게 Room 변경을 반영한다.
     * 같은 StateFlow를 화면에서도 사용해 재진입 때 시작 시점의 목록이 다시 표시되지 않게 한다.
     */
    val librarySongState: StateFlow<List<Song>> by lazy {
        songDao.observeAll().stateIn(
            appScope,
            SharingStarted.Eagerly,
            runBlocking { songDao.getAllOnce() },
        )
    }

    fun librarySongs(): List<Song> = librarySongState.value

    /** 저장된 정렬도 화면을 그리기 전에 읽는다. 기본값으로 먼저 그리면 목록 순서가 바뀌며 튄다. */
    val librarySortState: StateFlow<LibrarySort> by lazy {
        settings.librarySort.stateIn(
            appScope,
            SharingStarted.Eagerly,
            runBlocking { settings.librarySort.first() },
        )
    }
    val settings: SettingsStore by lazy { SettingsStore(appContext) }
    val modelManager: ModelManager by lazy {
        ModelManager(appContext, appScope) { oldId, newId ->
            settings.migrateModelTier(oldId, newId)
        }
    }
    val playerController: PlayerController by lazy { PlayerController(appContext) }
    internal val beatModels by lazy { BeatModelManager(appContext, appScope) }
    internal val rhythmAnalysis by lazy { RhythmAnalysis(appContext, database, settings, beatModels) }
    val exporter: Exporter by lazy { Exporter(appContext) }
    val exportTasks by lazy { ExportTasks(appScope) }
    val localImports by lazy {
        LocalImportTasks(appScope) { Log.w(TAG, "곡 추가 실패", it) }
    }
}
