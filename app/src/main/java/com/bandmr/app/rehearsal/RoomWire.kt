package com.bandmr.app.rehearsal

import com.bandmr.app.data.Stem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import java.util.Base64

internal sealed interface RoomAccess {
    data class Wifi(val address: Inet4Address) : RoomAccess
    data class Hotspot(val ssid: String, val password: String, val wpa3: Boolean) : RoomAccess
}

internal class RoomInvitation(
    val access: RoomAccess,
    val port: Int,
    val fingerprint: ByteArray,
    val token: ByteArray,
) {
    fun encode(): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeShort(port)
            out.write(fingerprint)
            out.write(token)
            when (val network = access) {
                is RoomAccess.Wifi -> {
                    out.writeByte(WIFI)
                    out.write(network.address.address)
                }
                is RoomAccess.Hotspot -> {
                    out.writeByte(if (network.wpa3) WPA3 else WPA2)
                    out.writeUTF(network.ssid)
                    out.writeUTF(network.password)
                }
            }
        }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray())
    }

    companion object {
        private const val PREFIX = "bandmr-room:${RoomWire.VERSION}:"
        private const val WIFI = 1
        private const val WPA2 = 2
        private const val WPA3 = 3
        const val TOKEN_SIZE = 24

        fun newToken(): ByteArray = ByteArray(TOKEN_SIZE).also { SecureRandom().nextBytes(it) }

        fun decode(text: String): RoomInvitation? {
            if (!text.startsWith(PREFIX) || text.length > 512) return null
            return runCatching {
                val raw = Base64.getUrlDecoder().decode(text.removePrefix(PREFIX))
                DataInputStream(ByteArrayInputStream(raw)).use { input ->
                    val port = input.readUnsignedShort()
                    require(port > 0)
                    val fingerprint = ByteArray(32).also(input::readFully)
                    val token = ByteArray(TOKEN_SIZE).also(input::readFully)
                    val access = when (val type = input.readUnsignedByte()) {
                        WIFI -> {
                            val address = ByteArray(4).also(input::readFully)
                            val ip = requireNotNull(InetAddress.getByAddress(address).roomIpv4OrNull())
                            RoomAccess.Wifi(ip)
                        }
                        WPA2, WPA3 -> {
                            val ssid = input.readUTF()
                            val password = input.readUTF()
                            require(ssid.toByteArray().size in 1..32 && password.length in 8..63)
                            RoomAccess.Hotspot(ssid, password, wpa3 = type == WPA3)
                        }
                        else -> error("Unknown network type")
                    }
                    require(input.read() == -1)
                    RoomInvitation(access, port, fingerprint, token)
                }
            }.getOrNull()
        }
    }
}

internal data class RoomPlayback(
    val title: String,
    val durationMs: Long,
    val positionMs: Long = 0,
    val playing: Boolean = false,
    val preparing: Boolean = false,
    val failed: Boolean = false,
    val pendingPlay: Boolean = false,
    val canStartPlayback: Boolean = false,
    val loopStartMs: Long?,
    val loopEndMs: Long?,
    val semitones: Int,
    val speed: Float,
    val stemGainsPacked: Long,
    val mixStems: Int,
)

internal sealed interface RoomCommand {
    data object Play : RoomCommand
    data object Pause : RoomCommand
    data class Seek(val positionMs: Long) : RoomCommand
    data class Skip(val deltaMs: Long) : RoomCommand
    data class LoopPoint(val isStart: Boolean, val positionMs: Long) : RoomCommand
    data object ClearLoop : RoomCommand
    data class Pitch(val semitones: Int) : RoomCommand
    data class PitchStep(val deltaSemitones: Int) : RoomCommand
    data class Speed(val speed: Float) : RoomCommand
    data class SpeedStep(val deltaSteps: Int) : RoomCommand
    data class StemLevel(val stem: Stem, val percent: Int) : RoomCommand
    data object ResetLevels : RoomCommand
}

internal object RoomWire {
    const val VERSION = 3
    const val HELLO = 0x424D5200 + VERSION
    const val PING = 0

    fun DataOutputStream.writePlayback(state: RoomPlayback) {
        writeUTF(state.title.take(200))
        writeLong(state.durationMs)
        writeLong(state.positionMs)
        writeBoolean(state.playing)
        writeBoolean(state.preparing)
        writeBoolean(state.failed)
        writeBoolean(state.pendingPlay)
        writeBoolean(state.canStartPlayback)
        writeLong(state.loopStartMs ?: -1L)
        writeLong(state.loopEndMs ?: -1L)
        writeInt(state.semitones)
        writeFloat(state.speed)
        writeLong(state.stemGainsPacked)
        writeInt(state.mixStems)
        flush()
    }

    fun DataInputStream.readPlayback(): RoomPlayback = RoomPlayback(
        title = readUTF(),
        durationMs = readLong(),
        positionMs = readLong(),
        playing = readBoolean(),
        preparing = readBoolean(),
        failed = readBoolean(),
        pendingPlay = readBoolean(),
        canStartPlayback = readBoolean(),
        loopStartMs = readLong().takeIf { it >= 0 },
        loopEndMs = readLong().takeIf { it >= 0 },
        semitones = readInt(),
        speed = readFloat(),
        stemGainsPacked = readLong(),
        mixStems = readInt(),
    )

    fun DataOutputStream.writeCommand(command: RoomCommand) {
        when (command) {
            RoomCommand.Play -> writeByte(1)
            RoomCommand.Pause -> writeByte(2)
            is RoomCommand.Seek -> {
                writeByte(4)
                writeLong(command.positionMs)
            }
            is RoomCommand.LoopPoint -> {
                writeByte(5)
                writeBoolean(command.isStart)
                writeLong(command.positionMs)
            }
            RoomCommand.ClearLoop -> writeByte(6)
            is RoomCommand.Pitch -> {
                writeByte(7)
                writeInt(command.semitones)
            }
            is RoomCommand.Speed -> {
                writeByte(8)
                writeFloat(command.speed)
            }
            is RoomCommand.StemLevel -> {
                writeByte(9)
                writeByte(command.stem.ordinal)
                writeByte(command.percent)
            }
            is RoomCommand.Skip -> {
                writeByte(10)
                writeLong(command.deltaMs)
            }
            is RoomCommand.PitchStep -> {
                writeByte(11)
                writeByte(command.deltaSemitones)
            }
            is RoomCommand.SpeedStep -> {
                writeByte(12)
                writeByte(command.deltaSteps)
            }
            RoomCommand.ResetLevels -> writeByte(13)
        }
        flush()
    }

    fun DataInputStream.readCommand(): RoomCommand? = when (readUnsignedByte()) {
        PING -> null
        1 -> RoomCommand.Play
        2 -> RoomCommand.Pause
        4 -> RoomCommand.Seek(readLong())
        5 -> RoomCommand.LoopPoint(readBoolean(), readLong())
        6 -> RoomCommand.ClearLoop
        7 -> RoomCommand.Pitch(readInt())
        8 -> RoomCommand.Speed(readFloat())
        9 -> {
            val stem = Stem.entries.getOrNull(readUnsignedByte()) ?: throw IOException("Unknown stem")
            RoomCommand.StemLevel(stem, readUnsignedByte())
        }
        10 -> RoomCommand.Skip(readLong())
        11 -> RoomCommand.PitchStep(readByte().toInt())
        12 -> RoomCommand.SpeedStep(readByte().toInt())
        13 -> RoomCommand.ResetLevels
        else -> throw IOException("Unknown room command")
    }
}
