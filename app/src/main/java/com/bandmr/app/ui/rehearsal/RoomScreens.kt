package com.bandmr.app.ui.rehearsal

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.bandmr.app.Locator
import com.bandmr.app.data.Song
import com.bandmr.app.rehearsal.RoomAccess
import com.bandmr.app.rehearsal.RoomClient
import com.bandmr.app.rehearsal.RoomCommand
import com.bandmr.app.rehearsal.RoomHostPhase
import com.bandmr.app.rehearsal.RoomHostStatus
import com.bandmr.app.rehearsal.RoomIdentity
import com.bandmr.app.rehearsal.RoomInvitation
import com.bandmr.app.rehearsal.RoomNetworkException
import com.bandmr.app.rehearsal.RoomPlayback
import com.bandmr.app.rehearsal.RoomPlaybackHost
import com.bandmr.app.rehearsal.RoomServer
import com.bandmr.app.rehearsal.asRoomPlayer
import com.bandmr.app.rehearsal.roomHostSlot
import com.bandmr.app.rehearsal.roomWifiAddress
import com.bandmr.app.rehearsal.withRoomHotspot
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.Tier
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.PlayerHeading
import com.bandmr.app.ui.components.StudioPanel
import com.bandmr.app.ui.player.rememberPlayerWaveform
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "RehearsalRoom"

private enum class HostMode { WIFI, HOTSPOT }

private data class OpenRoom(
    val invite: RoomInvitation,
    val playback: RoomPlaybackHost,
    val server: RoomServer,
    val song: Song,
)

@Composable
internal fun RoomHostScreen(songId: Long, isCurrent: () -> Boolean, onLeave: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val hosting by roomHostSlot.status.collectAsState()
    var mode by remember { mutableStateOf<HostMode?>(null) }
    var open by remember { mutableStateOf<OpenRoom?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showQr by remember { mutableStateOf(true) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) mode = HostMode.HOTSPOT else error = "핫스팟을 열려면 주변 Wi-Fi 기기 권한이 필요해요."
    }

    LaunchedEffect(songId, mode) {
        val selected = mode ?: return@LaunchedEffect
        error = null
        showQr = true
        try {
            val song = Locator.songDao.get(songId) ?: throw RoomNetworkException("곡을 찾을 수 없어요.")
            if (!isCurrent()) return@LaunchedEffect
            roomHostSlot.withRoom(song.title) { updatePhase ->
                val onOpen: (OpenRoom) -> Unit = {
                    updatePhase(RoomHostPhase.OPEN)
                    open = it
                }
                val onClosing: () -> Unit = {
                    updatePhase(RoomHostPhase.CLOSING)
                    open = null
                }
                when (selected) {
                    HostMode.WIFI -> {
                        val address = roomWifiAddress(context)
                            ?: throw RoomNetworkException("메인폰을 Wi-Fi에 연결하거나 전용 핫스팟으로 열어 주세요.")
                        hostRoom(context, song, RoomAccess.Wifi(address), lifecycle, isCurrent, onClosing, onOpen)
                    }
                    HostMode.HOTSPOT -> withRoomHotspot(context, onClosing) { access ->
                        hostRoom(context, song, access, lifecycle, isCurrent, onClosing, onOpen)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.roomMessage("합주방을 열지 못했어요. Wi-Fi 상태를 확인해 주세요.")
        } finally {
            open = null
        }
        mode = null
    }

    val room = open
    KeepRoomScreenOn(room != null)
    RoomPage(seed = room?.song?.id) {
        if (room == null) {
            StudioPanel {
                Text("연결 방식", style = MaterialTheme.typography.titleMedium)
                if (mode != null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(if (hosting?.phase == RoomHostPhase.CLOSING) "합주방을 닫는 중…" else "합주방을 여는 중…")
                } else {
                    hosting?.let { RoomHostStatusText(it) }
                }
                error?.let { RoomError(it) }
                Button(
                    onClick = { mode = HostMode.WIFI },
                    enabled = mode == null && hosting == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("같은 Wi-Fi로 열기") }
                OutlinedButton(
                    onClick = {
                        error = null
                        if (context.hasPermission(Manifest.permission.NEARBY_WIFI_DEVICES)) mode = HostMode.HOTSPOT
                        else permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                    },
                    enabled = mode == null && hosting == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("전용 핫스팟으로 열기") }
            }
        } else {
            val playback by room.playback.playback.collectAsState()
            val participants by room.server.participants.collectAsState()
            val prepareFailedSongId by Locator.playerController.prepareFailedSongId.collectAsState()
            val peaks = rememberPlayerWaveform(room.song.id, room.song.uri, prepareFailedSongId)
            PlayerHeading(room.song.id, playback.title, "메인폰에서 재생 · 참가자 ${participants}명")
            StudioPanel {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (room.invite.access is RoomAccess.Hotspot) "전용 핫스팟" else "같은 Wi-Fi",
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(onClick = { showQr = !showQr }) { Text(if (showQr) "QR 접기" else "초대 QR") }
                }
                if (showQr) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { RoomQr(room.invite) }
                    Text("멤버의 밴드 MR에서 ‘합주방 참가’를 누르고 이 QR을 찍어 주세요.", style = MaterialTheme.typography.bodySmall)
                }
            }
            RoomControls(playback, waveformPeaks = peaks, send = room.playback::apply)
            OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("합주방 닫기") }
        }
    }
}

private suspend fun hostRoom(
    context: Context,
    song: Song,
    access: RoomAccess,
    lifecycle: Lifecycle,
    isCurrent: () -> Boolean,
    onClosing: () -> Unit,
    onOpen: (OpenRoom) -> Unit,
): Unit = coroutineScope {
    val player = Locator.playerController
    val playback = RoomPlaybackHost(player.asRoomPlayer(), song, isCurrent) {
        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }
    var identity: RoomIdentity? = null
    var server: RoomServer? = null
    var accepting = false
    val token = RoomInvitation.newToken()
    val bindAddress = (access as? RoomAccess.Wifi)?.address
    try {
        withContext(Dispatchers.IO) {
            val certificate = RoomIdentity.create().also { identity = it }
            server = RoomServer(certificate.context, bindAddress, token, playback.playback) { command ->
                withContext(Dispatchers.Main.immediate) {
                    if (accepting) playback.apply(command)
                }
            }
        }
        val listener = checkNotNull(server)
        val invitation = RoomInvitation(access, listener.port, checkNotNull(identity).fingerprint, token)
        val aiOn = Locator.settings.aiEnabled.first()
        val initialLayout = song.roomLayout(aiOn)
        val vocalStrength = Locator.settings.vocalStrength.first()
        if (!isCurrent()) return@coroutineScope
        player.setVocalStrength(vocalStrength)
        playback.load(song, initialLayout)
        accepting = true
        onOpen(OpenRoom(invitation, playback, listener, song))

        launch {
            var loaded = Triple(song.separatedTier, song.stemsDir, player.releaseEpoch.value)
            combine(Locator.songDao.observe(song.id), player.releaseEpoch) { current, epoch -> current to epoch }
                .collectLatest { (current, epoch) ->
                    if (current == null) throw RoomNetworkException("곡이 삭제되어 합주방이 닫혔어요.")
                    val version = Triple(current.separatedTier, current.stemsDir, epoch)
                    if (version != loaded) {
                        val layout = current.roomLayout(aiOn)
                        playback.load(current, layout)
                        loaded = version
                    }
                }
        }
        launch {
            listener.failed.first { it }
            throw RoomNetworkException("합주방 연결을 유지할 수 없어요.")
        }
        if (bindAddress != null) {
            launch {
                while (true) {
                    delay(2_000)
                    if (roomWifiAddress(context) != bindAddress) {
                        throw RoomNetworkException("메인폰의 Wi-Fi 연결이 바뀌었어요. 합주방을 다시 열어 주세요.")
                    }
                }
            }
        }
        launch {
            combine<Any?, Boolean>(
                player.isPlaying, player.pendingPlayback, player.seekEpoch,
                player.preparingSongId, player.prepareFailedSongId, player.durationMs,
                lifecycle.currentStateFlow,
            ) { player.isPlaying.value }.collectLatest { playing ->
                playback.refresh()
                while (playing) {
                    delay(180)
                    playback.refresh()
                }
            }
        }
        awaitCancellation()
    } finally {
        onClosing()
        if (accepting) {
            accepting = false
            playback.pause()
        }
        withContext(NonCancellable + Dispatchers.IO) {
            server?.close()
            runCatching { identity?.close() }.onFailure { Log.w(TAG, "합주방 키 정리 실패", it) }
        }
    }
}

private suspend fun Song.roomLayout(aiOn: Boolean) =
    if (aiOn && isSeparated) {
        Tier.findById(separatedTier)?.layout ?: withContext(Dispatchers.IO) {
            stemsDir?.let { StemFiles.detectLayout(File(it)) }
        }
    } else null

@Composable
internal fun RoomJoinScreen(onLeave: () -> Unit) {
    val context = LocalContext.current
    var cameraGranted by remember { mutableStateOf(context.hasPermission(Manifest.permission.CAMERA)) }
    var invitation by remember { mutableStateOf<RoomInvitation?>(null) }
    var invalidQr by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }

    LaunchedEffect(Unit) {
        if (!cameraGranted) cameraPermission.launch(Manifest.permission.CAMERA)
    }
    val invite = invitation
    if (invite == null) {
        RoomPage {
            Text("메인폰에 표시된 합주방 초대 QR을 찍어 주세요.", style = MaterialTheme.typography.titleMedium)
            when {
                !cameraGranted -> {
                    Text("초대 QR을 스캔하려면 카메라 권한이 필요해요.")
                    Button(onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }) { Text("카메라 권한 요청") }
                }
                cameraError -> {
                    RoomError("카메라를 열 수 없어요.")
                    OutlinedButton(onClick = { cameraError = false }) { Text("다시 열기") }
                }
                else -> RoomQrScanner(
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.large),
                    onScan = { invitation = it },
                    onInvalid = { invalidQr = true },
                    onError = { cameraError = true },
                )
            }
            if (invalidQr) RoomError("밴드 MR의 합주방 QR인지, 두 폰의 앱 버전이 같은지 확인해 주세요.")
        }
    } else {
        RoomParticipant(
            invitation = invite,
            attempt = attempt,
            onRetry = { attempt++ },
            onScanAgain = {
                invalidQr = false
                invitation = null
            },
            onLeave = onLeave,
        )
    }
}

@Composable
private fun RoomParticipant(
    invitation: RoomInvitation,
    attempt: Int,
    onRetry: () -> Unit,
    onScanAgain: () -> Unit,
    onLeave: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val client = remember(invitation, attempt) { RoomClient(context.applicationContext, invitation) }
    val commands = remember(client) { Channel<RoomCommand>(capacity = 64) }
    val frames = remember(client) { MutableStateFlow<RoomPlayback?>(null) }
    var error by remember(client) { mutableStateOf<String?>(null) }
    var status by remember(client) { mutableStateOf("합주방에 연결하는 중…") }
    var wifiRequest by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var wifiPanelClosed by remember { mutableStateOf<CompletableDeferred<Unit>?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        wifiRequest?.complete(it)
    }
    val wifiPanel = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        wifiPanelClosed?.complete(Unit)
    }

    DisposableEffect(client) {
        onDispose {
            client.close()
            commands.close()
        }
    }
    LaunchedEffect(client) {
        try {
            client.run(
                commands,
                approveHotspot = {
                    val granted = if (context.hasPermission(Manifest.permission.NEARBY_WIFI_DEVICES)) {
                        true
                    } else {
                        val pending = CompletableDeferred<Boolean>()
                        wifiRequest = pending
                        try {
                            permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                            pending.await()
                        } finally {
                            wifiRequest = null
                        }
                    }
                    if (granted) {
                        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                        if (wifi.wifiState == WifiManager.WIFI_STATE_DISABLED) {
                            status = "Wi-Fi를 켜고 이 화면으로 돌아와 주세요."
                            val closed = CompletableDeferred<Unit>()
                            wifiPanelClosed = closed
                            try {
                                try {
                                    wifiPanel.launch(Intent(Settings.Panel.ACTION_WIFI))
                                } catch (_: ActivityNotFoundException) {
                                    wifiPanel.launch(Intent(Settings.ACTION_WIFI_SETTINGS))
                                }
                                closed.await()
                            } finally {
                                wifiPanelClosed = null
                            }
                        }
                        withTimeoutOrNull(5_000) {
                            while (wifi.wifiState == WifiManager.WIFI_STATE_ENABLING) delay(100)
                        }
                        if (!wifi.isWifiEnabled) throw RoomNetworkException("핫스팟에 연결하려면 Wi-Fi를 켜 주세요.")
                        lifecycle.withResumed { }
                        status = "안드로이드 연결 화면에서 메인폰의 핫스팟 연결을 승인해 주세요."
                    }
                    granted
                },
                onState = { state ->
                    if (frames.value == null) {
                        withContext(Dispatchers.Main.immediate) { Locator.playerController.release() }
                    }
                    frames.value = state
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val fallback = if (frames.value != null) "메인폰과 연결이 끊겼어요." else "합주방에 연결할 수 없어요."
            error = failure.roomMessage(fallback)
        } finally {
            client.close()
        }
    }
    val current by frames.collectAsState()
    val playback = current
    KeepRoomScreenOn(playback != null && error == null)
    val artworkSeed = playback?.title?.hashCode()?.toLong() ?: 0L
    RoomPage(seed = artworkSeed) {
        when {
            error != null -> StudioPanel {
                RoomError(checkNotNull(error))
                Button(onClick = onRetry) { Text("다시 연결") }
                TextButton(onClick = onScanAgain) { Text("다른 QR 찍기") }
            }
            playback == null -> StudioPanel {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(status)
            }
            else -> {
                PlayerHeading(
                    songId = artworkSeed,
                    title = playback.title,
                    subtitle = "참가자 · 소리는 메인폰에서 재생돼요",
                    sessionNumber = null,
                )
                RoomControls(playback) { commands.trySend(it) }
                OutlinedButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("합주방 나가기") }
            }
        }
    }
}

@Composable
private fun RoomPage(seed: Long? = null, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize()) {
        DesignBackdrop(seed = seed)
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            content = content,
        )
    }
}

@Composable
internal fun RoomHostStatusText(status: RoomHostStatus) {
    val text = when (status.phase) {
        RoomHostPhase.OPENING -> "합주방 여는 중 · ${status.songTitle}"
        RoomHostPhase.OPEN -> "열린 합주방 · ${status.songTitle}"
        RoomHostPhase.CLOSING -> "합주방 닫는 중 · ${status.songTitle}"
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun RoomError(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun KeepRoomScreenOn(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, enabled) {
        val wasOn = view.keepScreenOn
        if (enabled) view.keepScreenOn = true
        onDispose { if (enabled) view.keepScreenOn = wasOn }
    }
}

private fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

private fun Exception.roomMessage(fallback: String): String {
    if (this is RoomNetworkException) return message ?: fallback
    Log.w(TAG, fallback, this)
    return fallback
}
