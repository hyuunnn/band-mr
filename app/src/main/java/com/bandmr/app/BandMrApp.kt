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
import com.bandmr.app.export.cleanUpStaleExports
import com.bandmr.app.io.CacheStorage
import com.bandmr.app.io.SourceFiles
import com.bandmr.app.chords.ChordAnalysis
import com.bandmr.app.chords.ChordModelManager
import com.bandmr.app.rhythm.BeatModelManager
import com.bandmr.app.rhythm.RhythmAnalysis
import com.bandmr.app.separation.HexagonRuntime
import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.gpuAttemptMarkerFile
import com.bandmr.app.separation.gpuCrashedLastTime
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
        // ggml-vulkan이 한 번에 제출하는 노드 수를 기본 100에서 20으로 줄인다. ggml은 엔진을 연 뒤 첫 추론에서는
        // 연산량 기준으로 나누지 않고 이 개수로만 끊는데, BS-Roformer는 100노드 한 묶음이 Adreno 830의 워치독(TDR)에
        // 걸려 DeviceLost로 끝난다. 분리마다 엔진을 새로 열기 때문에 매번 첫 구간이 해당한다.
        // setenv는 다른 스레드의 getenv와 겹치면 안 되므로 스레드가 생기기 전인 여기서 한다.
        runCatching { Os.setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "20", false) }
        // ggml-opencl이 컴파일한 커널을 다음 실행에서 다시 쓰게 한다. 없으면 분리를 열 때마다 수십 초씩 다시 컴파일한다.
        runCatching { Os.setenv("GGML_OPENCL_KERNEL_CACHE_DIR", File(codeCacheDir, "opencl-kernels").path, false) }
        // ggml-hexagon은 기본적으로 내부 F32 텐서를 F16으로 하향(OPLOWER=1)해 실제 곡에서 드럼 등 일부 스템 SNR이
        // 27 dB대까지 떨어진다. OPLOWER=0으로 두면 구간당 +0.35초만으로 전 스템 46~59 dB 정밀도를 유지한다.
        runCatching { Os.setenv("GGML_HEXAGON_OPLOWER", "0", false) }
        // FastRPC(cdsprpcd)가 APK assets에서 추출한 libggml-htp-v*.so를 읽을 디렉터리를 지정한다.
        runCatching { Os.setenv("GGML_HEXAGON_LIBHTP_DIR", HexagonRuntime.dir(this).path, false) }
        Locator.init(this)
        BackgroundTransfers.onTaskStarted = { TransferService.start(this) }
        cleanUpStaleFiles(System.currentTimeMillis())
    }

    /**
     * 시작할 때 잔여 파일만 정리한다. 재생 캐시는 곡 추가 때 만들고, 없으면 재생·분리·내보내기가
     * 그 자리에서 만든다 — 여기서 전 곡을 다시 변환하면 사용자가 비운 캐시가 다음 실행에 되살아난다.
     */
    private fun cleanUpStaleFiles(processStartMs: Long) {
        Locator.appScope.launch(Dispatchers.IO) {
            try {
                // 이전 프로세스가 GPU 분리 중 죽었으면 시작 즉시 GPU 설정을 꺼 화면과 일치시키고,
                // 이후 사용자가 설정에서 다시 켜거나 GPU 방식을 바꾼 선택을 낡은 마커가 덮지 않게 한다.
                gpuCrashedLastTime(gpuAttemptMarkerFile(this@BandMrApp.filesDir)) {
                    Locator.settings.setGpuAcceleration(false)
                }
                // 구 모델 정리·이전과 BPM·코드 모델 핀 검증을 화면 진입 여부와 무관하게 시작 IO에서 기동한다.
                Locator.modelManager
                Locator.beatModels
                Locator.chordModels
                cleanUpInterruptedLocalImports(this@BandMrApp)
                cleanUpStaleExports(cacheDir, processStartMs)
                val songs = Locator.songDao.getAllOnce()
                cleanUpOrphans(songs.mapTo(HashSet()) { it.id }, processStartMs)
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
    private fun cleanUpOrphans(validIds: Set<Long>, processStartMs: Long) {
        MixCache.dir(this).listFiles()?.forEach { f ->
            val id = f.name.substringBefore('.').toLongOrNull()
            val staleInFlight = CacheStorage.isInFlight(f) &&
                CacheStorage.isStaleTempFile(f.lastModified(), processStartMs)
            if (id == null || id !in validIds || staleInFlight) f.delete()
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
    val songChordsDao get() = database.songChordsDao()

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

    /** AI 모드 여부도 첫 프레임부터 저장값으로 읽어 진입 직후 엔진이 잠시 AI OFF로 내려가지 않게 한다. */
    val aiEnabledState: StateFlow<Boolean> by lazy {
        settings.aiEnabled.stateIn(
            appScope,
            SharingStarted.Eagerly,
            runBlocking { settings.aiEnabled.first() },
        )
    }
    val settings: SettingsStore by lazy { SettingsStore(appContext) }
    val modelManager: ModelManager by lazy {
        ModelManager(
            appContext,
            appScope,
            onLegacyTierMigrated = { oldId, newId -> settings.migrateModelTier(oldId, newId) },
            onModelReady = SepBus::clearMissingModelError,
        )
    }
    val playerController: PlayerController by lazy { PlayerController(appContext) }
    internal val beatModels by lazy { BeatModelManager(appContext, appScope) }
    internal val rhythmAnalysis by lazy { RhythmAnalysis(appContext, database, settings, beatModels) }
    internal val chordModels: ChordModelManager by lazy {
        ChordModelManager(appContext, appScope) { changed ->
            chordAnalysis.clearModelErrors(changed)
        }
    }
    internal val chordAnalysis: ChordAnalysis by lazy { ChordAnalysis(appContext, database, settings, chordModels) }
    val exporter: Exporter by lazy { Exporter(appContext) }
    val exportTasks by lazy { ExportTasks(appScope) }
    val localImports by lazy {
        LocalImportTasks(appScope) { Log.w(TAG, "곡 추가 실패", it) }
    }
}
