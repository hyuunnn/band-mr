package com.bandmr.app.rehearsal

import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.audio.PlayerController
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.StemLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 메인폰 [RoomPlaybackHost]가 쓰는 재생 기능. 테스트에서 [PlayerController] 없이 조작 규칙을 검증한다. */
internal interface RoomPlayer {
    val isPlaying: Boolean
    val pendingPlayback: Boolean
    val durationMs: Long
    val preparingSongId: Long?
    val prepareFailedSongId: Long?
    fun currentSongId(): Long?
    fun positionMs(): Long
    fun load(song: Song, aiOn: Boolean, stemGainsPacked: Long, semitones: Int, speed: Float, loopStartMs: Long?, loopEndMs: Long?)
    fun setPlaying(shouldPlay: Boolean)
    fun seekTo(ms: Long)
    fun skipBy(deltaMs: Long)
    fun setLoop(startMs: Long?, endMs: Long?)
    fun setSemitones(semitones: Int)
    fun setSpeed(speed: Float)
    fun setStemLevels(packed: Long)
}

internal fun PlayerController.asRoomPlayer(): RoomPlayer = object : RoomPlayer {
    private val player = this@asRoomPlayer
    override val isPlaying get() = player.isPlaying.value
    override val pendingPlayback get() = player.pendingPlayback.value
    override val durationMs get() = player.durationMs.value
    override val preparingSongId get() = player.preparingSongId.value
    override val prepareFailedSongId get() = player.prepareFailedSongId.value
    override fun currentSongId() = player.currentSongId()
    override fun positionMs() = player.positionMs()
    override fun load(song: Song, aiOn: Boolean, stemGainsPacked: Long, semitones: Int, speed: Float, loopStartMs: Long?, loopEndMs: Long?) {
        player.setLoop(loopStartMs, loopEndMs, apply = false)
        player.ensureLoaded(song, aiOn, stemGainsPacked, semitones, speed)
    }
    override fun setPlaying(shouldPlay: Boolean) = player.setPlaying(shouldPlay)
    override fun seekTo(ms: Long) = player.seekTo(ms)
    override fun skipBy(deltaMs: Long) = player.skipBy(deltaMs)
    override fun setLoop(startMs: Long?, endMs: Long?) = player.setLoop(startMs, endMs)
    override fun setSemitones(semitones: Int) = player.setSemitones(semitones)
    override fun setSpeed(speed: Float) = player.setSpeed(speed)
    override fun setStemLevels(packed: Long) = player.setStemLevels(packed)
}

/** Main thread only. Both the host UI and remote peers apply commands here. */
internal class RoomPlaybackHost(
    private val player: RoomPlayer,
    song: Song,
    private val isCurrent: () -> Boolean,
    private val mayStartPlayback: () -> Boolean,
) {
    private val songId = song.id
    private val state = MutableStateFlow(
        RoomPlayback(
            title = song.title,
            durationMs = song.durationMs.coerceAtLeast(0),
            loopStartMs = song.loopStartMs,
            loopEndMs = song.loopEndMs,
            semitones = song.semitones.coerceIn(-12, 12),
            speed = PlaybackSpeed.snap(song.speed),
            stemGainsPacked = song.stemGainsPacked,
            mixStems = 0,
        ),
    )
    val playback = state.asStateFlow()

    fun load(song: Song, layout: StemLayout?) {
        if (!isCurrent()) return
        val settings = state.value
        player.load(
            song, layout != null, settings.stemGainsPacked, settings.semitones, settings.speed,
            settings.loopStartMs, settings.loopEndMs,
        )
        state.value = settings.copy(durationMs = song.durationMs.coerceAtLeast(0), mixStems = layout?.displayStems?.size ?: 0)
        refresh()
    }

    fun refresh() {
        if (player.currentSongId() != songId) return
        val settings = state.value
        val duration = player.durationMs.takeIf { it > 0 } ?: settings.durationMs
        state.value = settings.copy(
            durationMs = duration,
            positionMs = PlaybackSkip.clamp(player.positionMs(), duration),
            playing = player.isPlaying,
            preparing = player.preparingSongId == songId,
            failed = player.prepareFailedSongId == songId ||
                (settings.mixStems > 0 && player.durationMs == 0L),
            pendingPlay = player.pendingPlayback,
            canStartPlayback = mayStartPlayback(),
        )
    }

    fun apply(command: RoomCommand) {
        // 방 화면을 나간 뒤(코루틴 취소 전) 도착했거나, 다른 곡·해제된 플레이어에 대한 조작은 버린다.
        if (!isCurrent() || player.currentSongId() != songId) return
        val settings = state.value
        when (command) {
            RoomCommand.Play -> if (mayStartPlayback() && !player.isPlaying && !player.pendingPlayback) {
                player.setPlaying(true)
            }
            RoomCommand.Pause -> player.setPlaying(false)
            is RoomCommand.Seek -> player.seekTo(command.positionMs)
            is RoomCommand.Skip -> player.skipBy(command.deltaMs.coerceIn(-PlaybackSkip.LARGE_MS, PlaybackSkip.LARGE_MS))
            is RoomCommand.LoopPoint -> {
                val (start, end) = PlaybackLoop.applyPoint(
                    settings.loopStartMs, settings.loopEndMs,
                    PlaybackSkip.clamp(command.positionMs, settings.durationMs), command.isStart,
                )
                player.setLoop(start, end)
                state.value = settings.copy(loopStartMs = start, loopEndMs = end)
            }
            RoomCommand.ClearLoop -> {
                player.setLoop(null, null)
                state.value = settings.copy(loopStartMs = null, loopEndMs = null)
            }
            is RoomCommand.Pitch -> setPitch(command.semitones)
            is RoomCommand.PitchStep -> setPitch(settings.semitones + command.deltaSemitones.coerceIn(-12, 12))
            is RoomCommand.Speed -> if (command.speed.isFinite()) setSpeed(command.speed)
            is RoomCommand.SpeedStep -> setSpeed(PlaybackSpeed.step(settings.speed, command.deltaSteps.coerceIn(-1, 1)))
            is RoomCommand.StemLevel -> {
                val stem = command.stem
                val stems = when (settings.mixStems) {
                    4 -> StemLayout.FOUR.displayStems
                    6 -> StemLayout.SIX.displayStems
                    else -> Stem.entries.filterNot { it.aiOnly }
                }
                if (stem in stems) {
                    val percent = when {
                        settings.mixStems > 0 -> command.percent
                        command.percent == 0 -> 0
                        else -> Stem.GAIN_FULL
                    }
                    setStemLevels(Stem.withPercent(settings.stemGainsPacked, stem, percent))
                }
            }
            RoomCommand.ResetLevels -> if (settings.mixStems > 0) setStemLevels(Stem.DEFAULT_PACKED)
        }
        refresh()
    }

    private fun setPitch(semitones: Int) {
        val pitch = semitones.coerceIn(-12, 12)
        player.setSemitones(pitch)
        state.value = state.value.copy(semitones = pitch)
    }

    private fun setSpeed(value: Float) {
        val speed = PlaybackSpeed.snap(value)
        player.setSpeed(speed)
        state.value = state.value.copy(speed = speed)
    }

    private fun setStemLevels(packed: Long) {
        player.setStemLevels(packed)
        state.value = state.value.copy(stemGainsPacked = packed)
    }

    fun pause() {
        if (player.currentSongId() == songId) player.setPlaying(false)
    }
}
