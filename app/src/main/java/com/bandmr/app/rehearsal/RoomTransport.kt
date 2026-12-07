package com.bandmr.app.rehearsal

import com.bandmr.app.rehearsal.RoomWire.readCommand
import com.bandmr.app.rehearsal.RoomWire.readPlayback
import com.bandmr.app.rehearsal.RoomWire.writeCommand
import com.bandmr.app.rehearsal.RoomWire.writePlayback
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val HANDSHAKE_TIMEOUT_MS = 3_000
private const val HEARTBEAT_MS = 4_000L
private const val PEER_TIMEOUT_MS = 15_000
private const val MAX_PEERS = 16

internal class RoomServer(
    tls: SSLContext,
    bindAddress: InetAddress?,
    private val token: ByteArray,
    private val states: StateFlow<RoomPlayback>,
    private val onCommand: suspend (RoomCommand) -> Unit,
) : AutoCloseable {
    private val server = (tls.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        try {
            bind(InetSocketAddress(bindAddress, 0))
        } catch (failure: Exception) {
            closeQuietly()
            throw failure
        }
    }
    val port: Int = server.localPort
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sockets = mutableSetOf<SSLSocket>()
    private var closed = false
    private val _participants = MutableStateFlow(0)
    val participants = _participants.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val failed = _failed.asStateFlow()

    init {
        scope.launch {
            try {
                while (true) {
                    val socket = server.accept() as SSLSocket
                    synchronized(sockets) {
                        if (closed || sockets.size >= MAX_PEERS) {
                            socket.closeQuietly()
                        } else {
                            sockets.add(socket)
                            launchPeer(socket)
                        }
                    }
                }
            } catch (_: IOException) {
                synchronized(sockets) { if (!closed) _failed.value = true }
            }
        }
    }

    private fun launchPeer(socket: SSLSocket) {
        val job: Job = scope.launch {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = socket.roomInput()
                val out = socket.roomOutput()
                if (input.readInt() != RoomWire.HELLO) return@launch
                val received = ByteArray(RoomInvitation.TOKEN_SIZE).also(input::readFully)
                if (!MessageDigest.isEqual(token, received)) return@launch

                socket.soTimeout = PEER_TIMEOUT_MS
                out.writeInt(RoomWire.HELLO)
                out.flush()
                _participants.update { it + 1 }
                try {
                    servePeer(socket, input, out)
                } finally {
                    _participants.update { it - 1 }
                }
            } catch (_: IOException) {
                // A peer can leave, time out, or present a stale invitation.
            }
        }
        job.invokeOnCompletion {
            socket.closeQuietly()
            synchronized(sockets) { sockets.remove(socket) }
        }
    }

    private suspend fun servePeer(socket: SSLSocket, input: DataInputStream, out: DataOutputStream) {
        coroutineScope {
            launch {
                try {
                    var last: RoomPlayback? = null
                    while (true) {
                        val previous = last
                        val next = if (previous == null) {
                            states.value
                        } else {
                            withTimeoutOrNull(HEARTBEAT_MS) { states.first { it != previous } } ?: states.value
                        }
                        out.writePlayback(next)
                        last = next
                    }
                } finally {
                    socket.closeQuietly()
                }
            }
            try {
                while (true) {
                    input.readCommand()?.let { onCommand(it) }
                }
            } finally {
                socket.closeQuietly()
            }
        }
    }

    override fun close() {
        val peers = synchronized(sockets) {
            if (closed) return
            closed = true
            sockets.toList()
        }
        server.closeQuietly()
        scope.cancel()
        peers.forEach { it.closeQuietly() }
    }
}

internal class RoomConnection private constructor(
    private val socket: SSLSocket,
    private val input: DataInputStream,
    private val out: DataOutputStream,
) : AutoCloseable {
    suspend fun receive(commands: ReceiveChannel<RoomCommand>, onState: suspend (RoomPlayback) -> Unit) =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val writer = launch {
                    try {
                        while (true) {
                            val command = withTimeoutOrNull(HEARTBEAT_MS) { commands.receive() }
                            if (command == null) {
                                out.writeByte(RoomWire.PING)
                                out.flush()
                            } else {
                                out.writeCommand(command)
                            }
                        }
                    } finally {
                        close()
                    }
                }
                try {
                    while (true) onState(input.readPlayback())
                } finally {
                    close()
                    writer.cancel()
                }
            }
        }

    override fun close() = socket.closeQuietly()

    companion object {
        fun connect(
            tls: SSLContext,
            invitation: RoomInvitation,
            address: InetAddress,
            socket: Socket,
        ): RoomConnection {
            try {
                socket.connect(InetSocketAddress(address, invitation.port), 1_200)
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val tlsSocket = tls.socketFactory.createSocket(socket, address.hostAddress, invitation.port, true) as SSLSocket
                tlsSocket.tcpNoDelay = true
                tlsSocket.startHandshake()
                val out = tlsSocket.roomOutput()
                val input = tlsSocket.roomInput()
                out.writeInt(RoomWire.HELLO)
                out.write(invitation.token)
                out.flush()
                if (input.readInt() != RoomWire.HELLO) throw IOException("Room rejected invitation")
                tlsSocket.soTimeout = PEER_TIMEOUT_MS
                return RoomConnection(tlsSocket, input, out)
            } catch (failure: Exception) {
                socket.closeQuietly()
                throw failure
            }
        }
    }
}

private fun Socket.roomInput() = DataInputStream(BufferedInputStream(getInputStream()))
private fun Socket.roomOutput() = DataOutputStream(BufferedOutputStream(getOutputStream()))

private fun AutoCloseable.closeQuietly() {
    runCatching { close() }
}
