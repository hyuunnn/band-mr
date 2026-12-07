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

/** Main thread only. Both the host UI and remote peers apply commands here. */
internal class RoomPlaybackHost(
    private val player: PlayerController,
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
        player.setLoop(settings.loopStartMs, settings.loopEndMs, apply = false)
        player.ensureLoaded(song, layout != null, settings.stemGainsPacked, settings.semitones, settings.speed)
        state.value = settings.copy(durationMs = song.durationMs.coerceAtLeast(0), mixStems = layout?.displayStems?.size ?: 0)
        refresh()
    }

    fun refresh() {
        if (player.currentSongId() != songId) return
        val settings = state.value
        val duration = player.durationMs.value.takeIf { it > 0 } ?: settings.durationMs
        state.value = settings.copy(
            durationMs = duration,
            positionMs = PlaybackSkip.clamp(player.positionMs(), duration),
            playing = player.isPlaying.value,
            preparing = player.preparingSongId.value == songId,
            failed = player.prepareFailedSongId.value == songId ||
                (settings.mixStems > 0 && player.durationMs.value == 0L),
            pendingPlay = player.pendingPlayback.value,
        )
    }

    fun apply(command: RoomCommand) {
        // The outgoing destination can still be composed while its navigation animation finishes.
        if (!isCurrent() || player.currentSongId() != songId) return
        val settings = state.value
        when (command) {
            RoomCommand.Play -> if (mayStartPlayback() && !player.isPlaying.value && !player.pendingPlayback.value) {
                player.setPlaying(true)
            }
            RoomCommand.Pause -> player.setPlaying(false)
            RoomCommand.Stop -> {
                player.setPlaying(false)
                player.seekTo(0)
            }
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
