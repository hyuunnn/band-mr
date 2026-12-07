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
            is RoomCommand.Pitch -> {
                val pitch = command.semitones.coerceIn(-12, 12)
                player.setSemitones(pitch)
                state.value = settings.copy(semitones = pitch)
            }
            is RoomCommand.Speed -> if (command.speed.isFinite()) {
                val speed = PlaybackSpeed.snap(command.speed)
                player.setSpeed(speed)
                state.value = settings.copy(speed = speed)
            }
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
                    val packed = Stem.withPercent(settings.stemGainsPacked, stem, percent)
                    player.setStemLevels(packed)
                    state.value = settings.copy(stemGainsPacked = packed)
                }
            }
        }
        refresh()
    }

    fun pause() {
        if (player.currentSongId() == songId) player.setPlaying(false)
    }
}
