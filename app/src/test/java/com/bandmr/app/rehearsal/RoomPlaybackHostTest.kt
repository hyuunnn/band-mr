package com.bandmr.app.rehearsal

import com.bandmr.app.audio.PlaybackSkip
import com.bandmr.app.audio.PlaybackSpeed
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.StemLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomPlaybackHostTest {
    private val song = Song(
        id = 7, title = "합주곡", uri = "content://song", durationMs = 60_000,
        semitones = 2, speed = 1.1f, loopStartMs = 1_000, loopEndMs = 5_000,
    )

    @Test
    fun `곡을 열면 방의 키·배속·구간을 메인폰 재생에 적용한다`() {
        val player = FakeRoomPlayer()
        host(player).load(song, StemLayout.SIX)

        assertEquals(listOf("load 7 ai=true ${Stem.DEFAULT_PACKED} 2 1.1 1000-5000"), player.calls)
    }

    @Test
    fun `구간 지정은 방의 현재 구간을 기준으로 하고 해제는 양 끝을 비운다`() {
        val player = FakeRoomPlayer()
        val host = host(player).also { it.load(song, null) }
        player.calls.clear()

        host.apply(RoomCommand.LoopPoint(isStart = false, positionMs = 90_000))
        host.apply(RoomCommand.ClearLoop)
        host.apply(RoomCommand.LoopPoint(isStart = true, positionMs = 2_000))

        assertEquals(listOf("loop 1000-60000", "loop null-null", "loop 2000-null"), player.calls)
        assertEquals(2_000L, host.playback.value.loopStartMs)
        assertEquals(null, host.playback.value.loopEndMs)
    }

    @Test
    fun `이동·키·배속 증감은 메인폰의 현재 값에 누적한다`() {
        val player = FakeRoomPlayer()
        val host = host(player).also { it.load(song, null) }
        player.calls.clear()

        host.apply(RoomCommand.Skip(PlaybackSkip.SMALL_MS))
        host.apply(RoomCommand.Skip(-60_000))
        host.apply(RoomCommand.PitchStep(1))
        host.apply(RoomCommand.PitchStep(1))
        host.apply(RoomCommand.PitchStep(12))
        host.apply(RoomCommand.PitchStep(-12))
        host.apply(RoomCommand.SpeedStep(1))
        host.apply(RoomCommand.SpeedStep(5))

        val faster = PlaybackSpeed.step(1.1f, 1)
        val fastest = PlaybackSpeed.step(faster, 1)
        assertEquals(
            listOf(
                "skip 5000", "skip -10000",
                "semitones 3", "semitones 4", "semitones 12", "semitones 0",
                "speed $faster", "speed $fastest",
            ),
            player.calls,
        )
        assertEquals(0, host.playback.value.semitones)
        assertEquals(fastest, host.playback.value.speed)
    }

    @Test
    fun `AI OFF에서는 제거 체크만 받고 믹서 초기화는 무시한다`() {
        val player = FakeRoomPlayer()
        val host = host(player).also { it.load(song, null) }
        player.calls.clear()

        host.apply(RoomCommand.StemLevel(Stem.VOCAL, 42))
        host.apply(RoomCommand.StemLevel(Stem.DRUMS, 0))
        host.apply(RoomCommand.StemLevel(Stem.PIANO, 0))
        host.apply(RoomCommand.ResetLevels)

        val drumsRemoved = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.DRUMS, 0)
        assertEquals(listOf("levels ${Stem.DEFAULT_PACKED}", "levels $drumsRemoved"), player.calls)
        assertEquals(drumsRemoved, host.playback.value.stemGainsPacked)
    }

    @Test
    fun `분리된 곡은 스템 볼륨을 그대로 받고 믹서 초기화를 한 번에 적용한다`() {
        val player = FakeRoomPlayer()
        val host = host(player).also { it.load(song, StemLayout.FOUR) }
        player.calls.clear()

        host.apply(RoomCommand.StemLevel(Stem.BASS, 42))
        host.apply(RoomCommand.StemLevel(Stem.GUITAR, 0))
        host.apply(RoomCommand.ResetLevels)

        val bass = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.BASS, 42)
        assertEquals(listOf("levels $bass", "levels ${Stem.DEFAULT_PACKED}"), player.calls)
    }

    @Test
    fun `재생은 메인폰이 재생할 수 있고 아직 재생 중이 아닐 때만 시작한다`() {
        val player = FakeRoomPlayer()
        var mayStart = false
        val host = RoomPlaybackHost(player, song, isCurrent = { true }, mayStartPlayback = { mayStart })
            .also { it.load(song, null) }
        player.calls.clear()

        host.apply(RoomCommand.Play)
        mayStart = true
        player.pendingPlayback = true
        host.apply(RoomCommand.Play)
        player.pendingPlayback = false
        host.apply(RoomCommand.Play)
        player.engineRunning = true
        host.apply(RoomCommand.Play)
        host.apply(RoomCommand.Pause)

        assertEquals(listOf("playing true", "playing false"), player.calls)
    }

    @Test
    fun `방 화면을 나갔거나 다른 곡이 열려 있으면 조작을 버린다`() {
        val player = FakeRoomPlayer()
        var current = true
        val host = RoomPlaybackHost(player, song, isCurrent = { current }, mayStartPlayback = { true })
            .also { it.load(song, null) }
        player.calls.clear()

        current = false
        host.apply(RoomCommand.Seek(3_000))
        host.load(song, null)
        current = true
        player.songId = 8
        host.apply(RoomCommand.Seek(3_000))
        host.apply(RoomCommand.Pitch(5))

        assertTrue(player.calls.toString(), player.calls.isEmpty())
        assertEquals(2, host.playback.value.semitones)
    }

    private fun host(player: FakeRoomPlayer) =
        RoomPlaybackHost(player, song, isCurrent = { true }, mayStartPlayback = { true })

    private class FakeRoomPlayer : RoomPlayer {
        val calls = mutableListOf<String>()
        var songId: Long? = null
        var engineRunning = false
        override val isPlaying get() = engineRunning
        override var pendingPlayback = false
        override val durationMs = 60_000L
        override val preparingSongId: Long? = null
        override val prepareFailedSongId: Long? = null

        override fun currentSongId() = songId
        override fun positionMs() = 0L
        override fun load(
            song: Song, aiOn: Boolean, stemGainsPacked: Long, semitones: Int, speed: Float,
            loopStartMs: Long?, loopEndMs: Long?,
        ) {
            songId = song.id
            calls += "load ${song.id} ai=$aiOn $stemGainsPacked $semitones $speed $loopStartMs-$loopEndMs"
        }
        override fun setPlaying(shouldPlay: Boolean) { calls += "playing $shouldPlay" }
        override fun seekTo(ms: Long) { calls += "seek $ms" }
        override fun skipBy(deltaMs: Long) { calls += "skip $deltaMs" }
        override fun setLoop(startMs: Long?, endMs: Long?) { calls += "loop $startMs-$endMs" }
        override fun setSemitones(semitones: Int) { calls += "semitones $semitones" }
        override fun setSpeed(speed: Float) { calls += "speed $speed" }
        override fun setStemLevels(packed: Long) { calls += "levels $packed" }
    }
}
