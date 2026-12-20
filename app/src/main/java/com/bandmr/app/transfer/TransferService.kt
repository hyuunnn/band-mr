package com.bandmr.app.transfer

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.bandmr.app.Locator
import com.bandmr.app.MainActivity
import com.bandmr.app.R
import com.bandmr.app.data.LocalImportState
import com.bandmr.app.youtube.YouTubeImport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * [BackgroundTransfers] 작업이 있는 동안만 유지되는 dataSync FGS. 작업을 직접 실행하지 않고
 * 프로세스 동결을 막아 진행 상태를 알림으로 보여 준다. 작업 수가 0이 되면 스스로 멈춘다.
 */
class TransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "다운로드", NotificationManager.IMPORTANCE_LOW)
        )
        scope.launch {
            combine(
                YouTubeImport.state,
                Locator.modelManager.states,
                Locator.beatModels.states,
                Locator.exportTasks.states.map { states -> states.values.any { it.running } }.distinctUntilChanged(),
                Locator.localImports.state.map { it == LocalImportState.Running }.distinctUntilChanged(),
                ::transferNotice,
            )
                .distinctUntilChanged()
                .collect {
                    if (BackgroundTransfers.active.value > 0) {
                        notificationManager().notify(NOTIF_ID, buildNotification(it))
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // startForegroundService로 왔으므로 작업이 이미 끝났어도 먼저 승격한다
        val notice = transferNotice(
            YouTubeImport.state.value,
            Locator.modelManager.states.value,
            Locator.beatModels.states.value,
            exporting = Locator.exportTasks.states.value.values.any { it.running },
            localImporting = Locator.localImports.state.value == LocalImportState.Running,
        )
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(notice),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "FGS 승격 실패", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        // 0을 본 뒤 재개되기 전에 새 작업이 시작됐을 수 있어 멈추기 직전에 다시 확인한다.
        // 그 사이 새 시작 요청이 있으면 stopSelf(이전 ID)가 무시되고 새 onStartCommand가 감시를 다시 건다.
        if (watcher?.isActive != true) {
            watcher = scope.launch {
                while (true) {
                    BackgroundTransfers.active.first { it <= 0 }
                    if (BackgroundTransfers.active.value <= 0) break
                }
                stopSelf(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ dataSync 일일 한도 소진. 작업은 appScope에서 계속하되 서비스는 즉시 내린다. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // 시스템의 FGS 알림 제거가 마지막 notify보다 먼저 처리되면 지울 수 없는 알림이 남는다.
        // 같은 스레드에서 갱신을 끊은 뒤 직접 지워 순서를 보장한다.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager().cancel(NOTIF_ID)
        runCatching { wakeLock?.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun buildNotification(notice: TransferNotice): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setProgress(100, notice.percent ?: 0, notice.percent == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    // 화면이 꺼져도 CPU가 잠들어 수신이 멈추지 않게 한다. 시작 요청마다 시한을 갱신한다.
    private fun acquireWakeLock() {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BandMR:transfer")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        lock.acquire(WAKELOCK_MS)
    }

    private fun notificationManager() =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        private const val TAG = "TransferService"
        private const val CHANNEL_ID = "transfer"
        private const val NOTIF_ID = 1003
        private const val WAKELOCK_MS = 2 * 60 * 60 * 1000L

        /** 화면에서 시작한 작업에서 호출된다. 백그라운드 시작 거부는 작업을 막지 않는다. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, TransferService::class.java))
            } catch (e: RuntimeException) {
                Log.w(TAG, "다운로드 FGS 시작 실패", e)
            }
        }
    }
}
