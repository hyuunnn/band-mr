package com.bandmr.app.separation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.core.app.ServiceCompat
import com.bandmr.app.Locator
import com.bandmr.app.MainActivity
import com.bandmr.app.R
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.MixCache
import com.bandmr.app.data.GpuMethod
import com.bandmr.app.io.FilePromote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SeparationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // onStartCommand·mainHandler 완료 콜백·onDestroy 등 메인 스레드에서만 읽고 쓴다
    private var job: Job? = null

    // stopSelf(startId)는 "가장 최근 시작 요청"과 일치할 때만 서비스를 멈춘다
    private var lastStartId = 0
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val wakeLockLock = Any()
    private val notificationLock = Any()
    private val notificationThrottle = NotificationThrottle(NOTIFY_MIN_INTERVAL_MS)
    private var destroyed = false
    private var notificationsStopped = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                val running = job
                running?.cancel()
                // 돌고 있는 작업이 없으면 완료 콜백이 멈춰 줄 수 없다 — 여기서 정리한다
                if (running == null || running.isCompleted) stopSelf(startId)
            }
            else -> {
                val songId = intent?.getLongExtra(EXTRA_SONG_ID, -1L) ?: -1L
                val task = when (intent?.action) {
                    ACTION_MEASURE_TEMPO -> SepTask.TEMPO
                    ACTION_ANALYZE_CHORDS -> SepTask.CHORDS
                    else -> SepTask.SEPARATION
                }
                val notifTitle = when (task) {
                    SepTask.TEMPO -> TEMPO_TITLE
                    SepTask.CHORDS -> CHORDS_TITLE
                    SepTask.SEPARATION -> SEPARATION_TITLE
                }
                // startForegroundService로 들어오므로 바로 종료할 때도 먼저 startForeground를 호출한다.
                if (songId <= 0) {
                    if (job?.isActive != true) {
                        createChannel()
                        startInForeground(notifTitle, "준비 중…")
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }
                // 이미 돌고 있으면 무시한다(그 작업이 끝날 때 서비스를 멈춘다)
                if (job?.isActive == true) return START_NOT_STICKY

                createChannel()
                startInForeground(notifTitle, "준비 중…")
                // 취소된 이전 작업이 아직 ONNX 추론 중일 수 있다. 세션이 수 GB를 쓰므로
                // 겹쳐 돌면 안 된다 — 이전 작업을 끝까지 기다린 뒤 시작한다.
                // LAZY로 만들어 job 대입을 먼저 끝내야 run()이 자기 Job을 확실히 본다.
                val previous = job
                val next = scope.launch(start = CoroutineStart.LAZY) {
                    previous?.let {
                        it.cancel()
                        it.join()
                    }
                    when (task) {
                        SepTask.TEMPO -> measureTempo(songId)
                        SepTask.CHORDS -> analyzeChords(songId)
                        SepTask.SEPARATION -> run(songId)
                    }
                }
                job = next
                // 시작 전·previous.join() 대기 중·완료/취소 어느 지점에서 끝나도 Main 스레드에서
                // onStartCommand와 직렬화해 최신 startId로 서비스를 종료한다.
                next.invokeOnCompletion {
                    mainHandler.post {
                        if (job === next) {
                            job = null
                            stopSelf(lastStartId)
                        }
                    }
                }
                next.start()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ dataSync 일일 한도 소진. 진행 중인 작업을 취소하고 서비스를 즉시 내린다. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        val running = job
        job = null
        running?.cancel()
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(notificationLock) {
            notificationsStopped = true
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
        synchronized(wakeLockLock) {
            destroyed = true
            runCatching { wakeLock?.release() }
            wakeLock = null
        }
        super.onDestroy()
    }

    private suspend fun run(songId: Long) {
        val dao = Locator.songDao
        // 취소 판정은 자기 자신의 Job으로 한다. 서비스 필드(job)를 읽으면 (a) 대입 전에는 null이라
        // 즉시 취소로 오판하고, (b) 취소 직후 새 작업이 필드를 덮어쓰면 이 작업이 영원히 취소되지 않는다
        val self = currentCoroutineContext()[Job]
        val partDir = StemFiles.partDir(this, songId)
        try {
            acquireWakeLock()
            setState(SepState.Running(songId, "준비 중…", 0f))
            // 시작 정리의 GPU 크래시 마커 소비와 고아 정리가 끝난 뒤에 설정을 읽고 새 마커를 만든다.
            Locator.startupCleanup.await()
            val song = dao.get(songId) ?: error("곡을 찾을 수 없습니다")
            val tier = Tier.fromId(Locator.settings.modelTier.first())
            val gpuMarker = gpuAttemptMarkerFile(filesDir)
            val gpuCrashed = gpuCrashedLastTime(gpuMarker) {
                Locator.settings.setGpuAcceleration(false)
            }
            val preferGpu = !gpuCrashed && Locator.settings.gpuAcceleration.first()
            val gpuMethod = Locator.settings.gpuMethod.first()
            val modelFile = try {
                Locator.modelManager.requireModel(tier)
            } catch (e: SeparationModelUnavailable) {
                self?.ensureActive()
                setState(
                    SepState.Error(
                        songId,
                        missingSeparationModelMessage(e.tier),
                        missingModelTier = e.tier,
                    ),
                )
                return
            }
            if (preferGpu) gpuMethodBlocker(tier, gpuMethod)?.let { error(it) }

            setState(SepState.Running(songId, "입력 준비 중…", 0f))
            // MixCache.prepare와 모델 추론은 둘 다 블로킹이라 IO 디스패처에서 돌린다
            withContext(Dispatchers.IO) {
                val decodeContext = currentCoroutineContext()
                val wav = MixCache.prepare(
                    this@SeparationService, songId, song.uri.toUri(),
                    checkCancelled = { decodeContext.ensureActive() },
                )
                decodeContext.ensureActive()
                if (!Locator.modelManager.isDownloaded(tier)) throw SeparationModelUnavailable(tier)

                partDir.deleteRecursively()
                val onProgress: (Float, String) -> Unit = { p, stage ->
                    // 추론 후 취소 확인과 이 콜백 사이에 취소돼도 상태를 되살리지 않는다.
                    if (self?.isActive == true) {
                        // 긴 곡의 CPU 분리는 한 시간을 넘긴다. 구간마다 만료 시각을 뒤로 민다.
                        acquireWakeLock()
                        setState(SepState.Running(songId, stage, p))
                    }
                }
                val isCancelled: () -> Boolean = { self?.isActive != true }
                val config = ModelConfig(stemOrder = tier.stemOrder)
                val stems = when (tier.runtime) {
                    ModelRuntime.ONNX -> DemucsSeparator().separate(
                        modelFile, config, wav, partDir,
                        segmentSamples = tier.segmentSamples,
                        preferGpu = preferGpu,
                        gpuAttemptMarker = gpuMarker,
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                    ModelRuntime.GGML_BS_ROFORMER, ModelRuntime.GGML_DEMUCS -> GgufSeparator.create(tier, gpuMethod).separate(
                        modelFile, config, wav, partDir,
                        segmentSamples = tier.segmentSamples,
                        preferGpu = preferGpu,
                        gpuAttemptMarker = gpuMarker,
                        prepareGpu = {
                            if (gpuMethod == GpuMethod.HEXAGON) {
                                val arch = GgufNativeLibrary.hexagonArch()
                                check(arch > 0 && HexagonRuntime.ensureExtracted(this@SeparationService, arch)) {
                                    "Hexagon HTP 런타임 파일이 없습니다 (arch=$arch)"
                                }
                            }
                        },
                        onProgress = onProgress,
                        isCancelled = isCancelled,
                    )
                }
                check(stems.isNotEmpty()) { "분리 결과가 없습니다" }
                // 취소를 확인한 뒤 파일·DB를 함께 확정한다. DB 갱신을 IO 밖에 두면 복귀 시
                // 취소가 전달되어 파일만 새 결과로 바뀔 수 있다.
                commitSeparation(
                    promote = {
                        val dest = StemFiles.songDir(this@SeparationService, songId)
                        FilePromote.directory(partDir, dest)
                        dest
                    },
                    record = { dir -> dao.updateSeparation(songId, tier.id, dir.absolutePath) },
                )
            }
            // 완료 여부는 Song.isSeparated가 갖는다 — 버스는 진행/오류 표시 전용이라 Idle로 되돌린다
            setState(SepState.Idle)
        } catch (t: Throwable) {
            partDir.deleteRecursively()
            // 취소와 파일 오류가 겹쳐도 취소한 작업의 오류를 표시하지 않는다.
            if (t is CancellationException || self?.isCancelled == true) {
                setState(SepState.Idle)
                self?.ensureActive()
                throw t
            }
            if (t is SeparationModelUnavailable) {
                setState(
                    SepState.Error(
                        songId,
                        missingSeparationModelMessage(t.tier),
                        missingModelTier = t.tier,
                    ),
                )
                return
            }
            // prepare는 기존 파일을 재사용한다. 입력이 손상된 경우에만 다음 시도에서 다시 디코딩한다.
            if (t is InvalidInputWavException) MixCache.delete(this, songId)
            setState(SepState.Error(songId, t.message ?: "분리 중 오류가 발생했습니다"))
        } finally {
            releaseWakeLock()
        }
    }

    private suspend fun measureTempo(songId: Long) {
        // 측정은 분리 시도가 아니다. 끝나면 직전 분리의 오류 표시를 되돌려 놓는다.
        val separationError = SepBus.state.value as? SepState.Error
        try {
            acquireWakeLock()
            setState(SepState.Running(songId, "BPM 측정 중…", 0f, SepTask.TEMPO), TEMPO_TITLE, indeterminate = true)
            Locator.startupCleanup.await()
            val song = Locator.songDao.get(songId) ?: error("곡을 찾을 수 없습니다")
            Locator.rhythmAnalysis.measure(song)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Locator.rhythmAnalysis.reportFailure(songId, t.message ?: "BPM 측정 중 오류가 발생했습니다")
        } finally {
            val restoredError = separationError?.takeUnless { err ->
                err.missingModelTier?.let { Locator.modelManager.isDownloaded(it) } == true
            }
            setState(restoredError ?: SepState.Idle)
            releaseWakeLock()
        }
    }

    private suspend fun analyzeChords(songId: Long) {
        // 코드 분석은 분리 시도가 아니다. 끝나면 직전 분리의 오류 표시를 되돌려 놓는다.
        val separationError = SepBus.state.value as? SepState.Error
        val self = currentCoroutineContext()[Job]
        try {
            acquireWakeLock()
            setState(SepState.Running(songId, "코드 분석 중…", 0f, SepTask.CHORDS), CHORDS_TITLE, indeterminate = true)
            Locator.startupCleanup.await()
            val song = Locator.songDao.get(songId) ?: error("곡을 찾을 수 없습니다")
            Locator.chordAnalysis.analyze(song) { progress ->
                if (self?.isActive == true) {
                    acquireWakeLock()
                    setState(
                        SepState.Running(songId, "코드 분석 중… ${(progress * 100).toInt()}%", progress, SepTask.CHORDS),
                        CHORDS_TITLE,
                        indeterminate = false,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Locator.chordAnalysis.reportFailure(songId, t.message ?: "코드 분석 중 오류가 발생했습니다")
        } finally {
            val restoredError = separationError?.takeUnless { err ->
                err.missingModelTier?.let { Locator.modelManager.isDownloaded(it) } == true
            }
            setState(restoredError ?: SepState.Idle)
            releaseWakeLock()
        }
    }

    private fun setState(
        s: SepState,
        title: String = SEPARATION_TITLE,
        indeterminate: Boolean = false,
    ) {
        SepBus.state.value = s
        if (s is SepState.Running) {
            updateNotification(title, s.stage, (s.progress * 100).toInt(), indeterminate)
        }
    }

    // ---------- 알림 ----------

    private fun buildNotification(
        title: String,
        text: String,
        progressPct: Int,
        indeterminate: Boolean = false,
    ): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(if (indeterminate) 0 else 100, if (indeterminate) 0 else progressPct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun startInForeground(title: String, text: String) {
        synchronized(notificationLock) {
            // 서비스 인스턴스가 재사용돼도 새 작업의 첫 진행 알림이 이전 작업 시각에 막히지 않게 한다.
            notificationThrottle.reset()
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(title, text, 0, indeterminate = true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }
    }

    private fun updateNotification(title: String, text: String, pct: Int, indeterminate: Boolean = false) {
        synchronized(notificationLock) {
            if (notificationsStopped) return
            if (!notificationThrottle.shouldEmit(title, text, pct, SystemClock.elapsedRealtime())) return
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(title, text, pct, indeterminate))
        }
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "스템 분리", NotificationManager.IMPORTANCE_LOW)
        )
    }

    // ---------- WakeLock ----------

    private fun acquireWakeLock() {
        synchronized(wakeLockLock) {
            if (destroyed) return
            val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BandMR:separation")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            // 참조 카운트를 쓰지 않으므로 다시 잡으면 만료 시각만 뒤로 밀린다.
            lock.acquire(WAKELOCK_MS)
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            runCatching { wakeLock?.release() }
            wakeLock = null
        }
    }

    companion object {
        private const val CHANNEL_ID = "separation"
        private const val NOTIF_ID = 1001
        private const val EXTRA_SONG_ID = "song_id"
        private const val ACTION_CANCEL = "cancel"
        private const val ACTION_MEASURE_TEMPO = "measure_tempo"
        private const val ACTION_ANALYZE_CHORDS = "analyze_chords"
        private const val SEPARATION_TITLE = "스템 분리 중"
        private const val TEMPO_TITLE = "BPM 측정 중"
        private const val CHORDS_TITLE = "코드 분석 중"
        private const val WAKELOCK_MS = 60 * 60 * 1000L
        /** 패키지 알림 한도(5회/초) 아래로 충분한 여유를 두면서 진행률은 부드럽게 보이는 간격. */
        private const val NOTIFY_MIN_INTERVAL_MS = 500L

        fun start(context: Context, songId: Long) {
            val intent = Intent(context, SeparationService::class.java)
                .putExtra(EXTRA_SONG_ID, songId)
            context.startForegroundService(intent)
        }

        fun measureTempo(context: Context, songId: Long) {
            val intent = Intent(context, SeparationService::class.java).setAction(ACTION_MEASURE_TEMPO)
                .putExtra(EXTRA_SONG_ID, songId)
            context.startForegroundService(intent)
        }

        fun analyzeChords(context: Context, songId: Long) {
            val intent = Intent(context, SeparationService::class.java).setAction(ACTION_ANALYZE_CHORDS)
                .putExtra(EXTRA_SONG_ID, songId)
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, SeparationService::class.java).setAction(ACTION_CANCEL)
            )
        }
    }
}
