package com.bandmr.app.rehearsal

import com.bandmr.app.data.Stem
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class RoomTransportTest {
    @Test
    fun wifiAndHotspotInvitationsRoundTripWithCredentialsAndRoomIdentity() {
        val accessModes = listOf(
            RoomAccess.Wifi(InetAddress.getByName("192.168.20.5") as Inet4Address),
            RoomAccess.Hotspot("합주방 테스트", "room-pass", false),
            RoomAccess.Hotspot("Band MR", "room-pass-3", true),
        )
        for (access in accessModes) {
            val invite = RoomInvitation(access, 49_777, fingerprint, RoomInvitation.newToken())
            val decoded = checkNotNull(RoomInvitation.decode(invite.encode()))
            assertEquals(invite.access, decoded.access)
            assertEquals(invite.port, decoded.port)
            assertArrayEquals(invite.fingerprint, decoded.fingerprint)
            assertArrayEquals(invite.token, decoded.token)
            assertNull(RoomInvitation.decode(invite.encode() + "ABCD"))
            val previousVersion = invite.encode().replace(":${RoomWire.VERSION}:", ":${RoomWire.VERSION - 1}:")
            assertNull(RoomInvitation.decode(previousVersion))
        }
        assertNull(RoomInvitation.decode("WIFI:S:Other network;;"))
    }

    @Test
    fun hotspotWaitsForARealIpv4AddressAndPrefersTheDhcpServer() {
        val emptyGateway = InetAddress.getByName("0.0.0.0") as Inet4Address
        val dhcp = InetAddress.getByName("192.168.20.1") as Inet4Address
        val gateway = InetAddress.getByName("192.168.20.254")
        val unrelated = listOf(
            emptyGateway, InetAddress.getLoopbackAddress(), InetAddress.getByName("ff02::1"), null,
        )
        assertEquals(emptyList<Inet4Address>(), hotspotServerAddresses(null, unrelated))
        assertEquals(listOf(gateway), hotspotServerAddresses(emptyGateway, unrelated + gateway))
        assertEquals(listOf(dhcp, gateway), hotspotServerAddresses(dhcp, unrelated + listOf(gateway, dhcp)))
    }

    @Test
    fun authenticatesBothRoomAndParticipantBeforeSendingState() {
        val token = RoomInvitation.newToken()
        val state = MutableStateFlow(initialPlayback)
        RoomServer(serverTls, loopback, token, state) { error("Unexpected command") }.use { server ->
            val wrongHost = RoomInvitation(RoomAccess.Wifi(loopback), server.port, ByteArray(32), token)
            val unauthorized = RoomInvitation(RoomAccess.Wifi(loopback), server.port, fingerprint, RoomInvitation.newToken())
            for (invite in listOf(wrongHost, unauthorized)) {
                assertThrows(IOException::class.java) { connect(invite).close() }
                assertEquals(0, server.participants.value)
            }
        }
    }

    @Test
    fun participantsReceiveInitialAndUpdatedHostStateAndOnlySendCommands() = runBlocking {
        val token = RoomInvitation.newToken()
        val state = MutableStateFlow(initialPlayback)
        val received = Channel<RoomCommand>(Channel.UNLIMITED)
        RoomServer(serverTls, loopback, token, state) { received.send(it) }.use { server ->
            val invite = RoomInvitation(RoomAccess.Wifi(loopback), server.port, fingerprint, token)
            val first = withContext(Dispatchers.IO) { connect(invite) }
            val second = withContext(Dispatchers.IO) { connect(invite) }
            val commands = Channel<RoomCommand>(Channel.UNLIMITED)
            val firstState = MutableStateFlow<RoomPlayback?>(null)
            val secondState = MutableStateFlow<RoomPlayback?>(null)
            val firstJob = launch { runCatching { first.receive(commands) { firstState.value = it } } }
            val secondJob = launch { runCatching { second.receive(Channel()) { secondState.value = it } } }
            try {
                withTimeout(8_000) {
                    assertEquals(initialPlayback, firstState.first { it != null })
                    assertEquals(initialPlayback, secondState.first { it != null })
                    val actions = listOf(
                        RoomCommand.Play, RoomCommand.Pause, RoomCommand.Seek(9_500),
                        RoomCommand.LoopPoint(true, 2_000), RoomCommand.LoopPoint(false, 4_000),
                        RoomCommand.ClearLoop, RoomCommand.Pitch(-12), RoomCommand.Speed(1.4f),
                        RoomCommand.StemLevel(Stem.GUITAR, 42), RoomCommand.ResetLevels,
                        RoomCommand.Skip(-5_000), RoomCommand.PitchStep(-12), RoomCommand.SpeedStep(-1),
                    )
                    for (command in actions) {
                        commands.send(command)
                        assertEquals(command, received.receive())
                    }
                    val backgroundHost = initialPlayback.copy(canStartPlayback = false)
                    state.value = backgroundHost
                    assertNotNull(firstState.first { it == backgroundHost })
                    assertNotNull(secondState.first { it == backgroundHost })
                    state.value = initialPlayback
                    assertNotNull(firstState.first { it == initialPlayback })
                    assertNotNull(secondState.first { it == initialPlayback })

                    val fromHost = initialPlayback.copy(
                        playing = true, positionMs = 2_031, loopStartMs = 2_000, loopEndMs = 4_000,
                        semitones = -12, speed = 1.4f, stemGainsPacked = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.GUITAR, 42),
                    )
                    state.value = fromHost
                    assertNotNull(firstState.first { it == fromHost })
                    assertNotNull(secondState.first { it == fromHost })
                    assertEquals(2, server.participants.value)
                }
            } finally {
                first.close()
                second.close()
                firstJob.cancelAndJoin()
                secondJob.cancelAndJoin()
                commands.close()
                received.close()
            }
            withTimeout(4_000) { server.participants.first { it == 0 } }
        }
        Unit
    }

    private fun connect(invite: RoomInvitation): RoomConnection =
        RoomConnection.connect(RoomIdentity.clientContext(invite.fingerprint), invite, loopback, Socket())

    companion object {
        private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        private val initialPlayback = RoomPlayback(
            title = "합주곡", durationMs = 30_000, loopStartMs = null, loopEndMs = null,
            canStartPlayback = true,
            semitones = 0, speed = 1f, stemGainsPacked = Stem.DEFAULT_PACKED, mixStems = 6,
        )
        private lateinit var serverTls: SSLContext
        private lateinit var fingerprint: ByteArray

        @BeforeClass
        @JvmStatic
        fun createTestIdentity() {
            val temporary = Files.createTempDirectory("bandmr-room-tls").toFile()
            try {
                val keys = File(temporary, "room.p12")
                val password = "rehearsal-test"
                val keytool = File(System.getProperty("java.home"), "bin/keytool")
                val process = ProcessBuilder(
                    keytool.path, "-genkeypair", "-alias", "room", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=Band MR Test", "-storetype", "PKCS12", "-keystore", keys.path,
                    "-storepass", password, "-validity", "1",
                ).redirectErrorStream(true).start()
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("keytool did not finish")
                }
                assertTrue(process.inputStream.bufferedReader().readText(), process.exitValue() == 0)
                val store = KeyStore.getInstance("PKCS12")
                keys.inputStream().use { store.load(it, password.toCharArray()) }
                val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                manager.init(store, password.toCharArray())
                serverTls = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
                val cert = store.getCertificate("room") as X509Certificate
                fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            } finally {
                temporary.deleteRecursively()
            }
        }
    }
}
