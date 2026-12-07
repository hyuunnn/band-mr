package com.bandmr.app.rehearsal

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class RoomNetworkException(message: String) : IOException(message)

private const val HOTSPOT_START_TIMEOUT_MS = 20_000L

internal fun roomWifiAddress(context: Context): Inet4Address? =
    context.getSystemService(ConnectivityManager::class.java).wifiLinks()
        .firstNotNullOfOrNull { (_, link) ->
            link.linkAddresses.firstNotNullOfOrNull { it.address.roomIpv4OrNull() }
        }

/** Android releases the hotspot when the host leaves the room, including during startup. */
internal suspend fun withRoomHotspot(
    context: Context,
    onClosing: () -> Unit,
    block: suspend (RoomAccess.Hotspot) -> Unit,
) =
    coroutineScope {
        val wifi = context.getSystemService(WifiManager::class.java)
        val ready = CompletableDeferred<RoomAccess.Hotspot>()
        val stopped = CompletableDeferred<RoomNetworkException>()
        var reservation: WifiManager.LocalOnlyHotspotReservation? = null
        var closing = false
        var startupDeadline = 0L
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(newReservation: WifiManager.LocalOnlyHotspotReservation) {
                if (closing) {
                    try {
                        newReservation.close()
                    } finally {
                        ready.cancel()
                    }
                    return
                }
                reservation = newReservation
                val config = newReservation.softApConfiguration
                val ssid = config.wifiSsid?.bytes?.decodeToString()
                val password = config.passphrase
                if (ssid.isNullOrBlank() || password.isNullOrBlank()) {
                    ready.completeExceptionally(RoomNetworkException("핫스팟 접속 정보를 읽을 수 없어요."))
                    return
                }
                ready.complete(RoomAccess.Hotspot(ssid, password, config.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE))
            }

            override fun onStopped() {
                val failure = RoomNetworkException("전용 핫스팟이 종료됐어요.")
                if (!ready.completeExceptionally(failure)) stopped.complete(failure)
            }

            override fun onFailed(reason: Int) {
                val message = if (reason == ERROR_INCOMPATIBLE_MODE) {
                    "기존 모바일 핫스팟을 끈 뒤 다시 시도해 주세요."
                } else {
                    "전용 핫스팟을 열 수 없어요. Wi-Fi 상태를 확인해 주세요."
                }
                ready.completeExceptionally(RoomNetworkException(message))
            }
        }
        val watcher = launch {
            throw stopped.await()
        }
        try {
            try {
                wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
            } catch (_: SecurityException) {
                throw RoomNetworkException("핫스팟을 열려면 주변 Wi-Fi 기기 권한이 필요해요.")
            }
            startupDeadline = SystemClock.elapsedRealtime() + HOTSPOT_START_TIMEOUT_MS
            val access = withTimeoutOrNull(HOTSPOT_START_TIMEOUT_MS) { ready.await() }
                ?: throw RoomNetworkException("핫스팟을 여는 데 시간이 너무 오래 걸려요.")
            block(access)
        } finally {
            closing = true
            onClosing()
            watcher.cancel()
            val remaining = startupDeadline - SystemClock.elapsedRealtime()
            if (!ready.isCompleted && remaining > 0) {
                // 시작 요청은 예약을 받기 전에는 취소할 수 없으므로 콜백에서 닫을 때까지 자리를 잡아 둔다.
                withContext(NonCancellable) { withTimeoutOrNull(remaining) { ready.join() } }
            } else {
                reservation?.close()
            }
        }
    }

internal class RoomClient(
    context: Context,
    private val invitation: RoomInvitation,
) : AutoCloseable {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var socket: Socket? = null
    private var closed = false

    suspend fun run(
        commands: ReceiveChannel<RoomCommand>,
        approveHotspot: suspend () -> Boolean,
        onState: suspend (RoomPlayback) -> Unit,
    ) {
        val tls = RoomIdentity.clientContext(invitation.fingerprint)
        val access = invitation.access
        val links = connectivity.wifiLinks()
        val routes = when (access) {
            is RoomAccess.Wifi -> links.mapNotNull { (network, link) ->
                val sameSubnet = link.linkAddresses.any { IpPrefix(it.address, it.prefixLength).contains(access.address) }
                if (sameSubnet) RoomRoute(network, listOf(access.address)) else null
            }
            is RoomAccess.Hotspot -> links.map { (network, link) -> RoomRoute(network, link.hotspotAddresses()) }
        }
        for (route in routes) {
            val connection = connect(tls, route) ?: continue
            connection.use { it.receive(commands, onState) }
            return
        }
        when (access) {
            is RoomAccess.Hotspot -> {
                if (!approveHotspot()) throw RoomNetworkException("핫스팟 연결에는 주변 Wi-Fi 기기 권한이 필요해요.")
                withHotspotNetwork(access) { route ->
                    val connection = connect(tls, route)
                        ?: throw RoomNetworkException("핫스팟에 연결됐지만 합주방에 들어갈 수 없어요.")
                    connection.use { it.receive(commands, onState) }
                }
            }
            is RoomAccess.Wifi -> throw RoomNetworkException("합주방에 연결할 수 없어요. 메인폰과 같은 Wi-Fi인지 확인해 주세요.")
        }
    }

    private suspend fun connect(tls: SSLContext, route: RoomRoute): RoomConnection? =
        withContext(Dispatchers.IO) {
            for (address in route.addresses) {
                currentCoroutineContext().ensureActive()
                val candidate = try {
                    route.network.socketFactory.createSocket()
                } catch (_: IOException) {
                    continue
                }
                synchronized(lock) {
                    if (closed) {
                        candidate.close()
                        return@withContext null
                    }
                    socket = candidate
                }
                try {
                    return@withContext RoomConnection.connect(tls, invitation, address, candidate)
                } catch (_: IOException) {
                    synchronized(lock) { if (socket == candidate) socket = null }
                }
            }
            null
        }

    private suspend fun withHotspotNetwork(
        hotspot: RoomAccess.Hotspot,
        block: suspend (RoomRoute) -> Unit,
    ) = coroutineScope {
        val specifier = WifiNetworkSpecifier.Builder().setSsid(hotspot.ssid).apply {
            if (hotspot.wpa3) setWpa3Passphrase(hotspot.password) else setWpa2Passphrase(hotspot.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val ready = CompletableDeferred<RoomRoute>()
        val lost = CompletableDeferred<Unit>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (linkProperties.linkAddresses.none { it.address.roomIpv4OrNull() != null }) return
                val addresses = linkProperties.hotspotAddresses()
                if (addresses.isNotEmpty()) ready.complete(RoomRoute(network, addresses))
            }

            override fun onUnavailable() {
                ready.completeExceptionally(RoomNetworkException("안드로이드에서 핫스팟 연결을 승인하고 다시 시도해 주세요."))
            }

            override fun onLost(network: Network) {
                lost.complete(Unit)
            }
        }
        val watcher = launch {
            lost.await()
            close()
            throw RoomNetworkException("메인폰의 핫스팟 연결이 끊겼어요.")
        }
        connectivity.requestNetwork(request, callback, 60_000)
        try {
            val route = withTimeoutOrNull(65_000) { ready.await() }
                ?: throw RoomNetworkException("핫스팟에서 합주방 주소를 받을 수 없어요.")
            block(route)
        } finally {
            watcher.cancel()
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    override fun close() {
        val active = synchronized(lock) {
            closed = true
            socket.also { socket = null }
        }
        runCatching { active?.close() }
    }
}

private data class RoomRoute(val network: Network, val addresses: List<Inet4Address>)

@Suppress("DEPRECATION")
private fun ConnectivityManager.wifiLinks(): List<Pair<Network, LinkProperties>> {
    val preferred = activeNetwork
    return allNetworks.sortedByDescending { it == preferred }.mapNotNull { network ->
        val capabilities = getNetworkCapabilities(network)
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return@mapNotNull null
        }
        getLinkProperties(network)?.let { network to it }
    }
}

private fun LinkProperties.hotspotAddresses(): List<Inet4Address> =
    hotspotServerAddresses(dhcpServerAddress, routes.map { it.gateway })

/** Directly connected Android routes can report 0.0.0.0 while DHCP is still pending. */
internal fun hotspotServerAddresses(dhcpServer: Inet4Address?, gateways: List<InetAddress?>): List<Inet4Address> =
    (listOf(dhcpServer) + gateways)
        .mapNotNull { it?.roomIpv4OrNull() }
        .distinct()

internal fun InetAddress.roomIpv4OrNull(): Inet4Address? =
    (this as? Inet4Address)?.takeUnless { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
