package com.bandmr.app.audio

import com.bandmr.app.data.Stem
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SourceWavPlayerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val allMask = Stem.VOCAL.bit or Stem.DRUMS.bit or Stem.BASS.bit or Stem.GUITAR.bit

    @Test
    fun `같은 마스크 재적용은 다음 청크의 DSP 출력을 바꾸지 않는다`() {
        val file = source(8192)
        val reference = SourceWavPlayer(file)
        val reapplied = SourceWavPlayer(file)
        try {
            reference.muteMask = Stem.DRUMS.bit
            reapplied.muteMask = Stem.DRUMS.bit
            assertArrayEquals(render(reference, 0), render(reapplied, 0))
            reapplied.muteMask = Stem.DRUMS.bit
            assertArrayEquals(render(reference, 2048), render(reapplied, 2048))
        } finally {
            reference.release()
            reapplied.release()
        }
    }

    @Test
    fun `마스크가 바뀌면 새 체인의 출력으로 시작한다`() {
        val file = source(8192)
        val reused = SourceWavPlayer(file)
        val fresh = SourceWavPlayer(file)
        try {
            reused.muteMask = Stem.DRUMS.bit
            render(reused, 0)
            reused.muteMask = Stem.BASS.bit
            fresh.muteMask = Stem.BASS.bit
            assertArrayEquals(render(fresh, 2048), render(reused, 2048))
        } finally {
            reused.release()
            fresh.release()
        }
    }

    @Test
    fun `피치 시프트 중에 마지막 뮤트를 꺼도 앞서 읽은 미래 오디오가 섞이지 않는다`() {
        // 앞 10,000프레임은 무음, 선읽기(+16,384) 구간의 뒤쪽만 큰 신호로 채운다.
        val frames = 30_000
        val samples = ShortArray(frames * 2) { i ->
            val f = i / 2
            if (f < 10_000) 0 else if (f % 2 == 0) 20_000 else -20_000
        }
        val player = SourceWavPlayer(source(samples))
        try {
            player.semitones = 3
            player.muteMask = Stem.DRUMS.bit
            render(player, 0) // 피치 시프터에 +16,384프레임 구간의 큰 신호가 들어간다
            player.muteMask = 0
            val out = render(player, 2048) // 현재 위치(2048..4095)는 무음 구간이다
            assertTrue("미래 오디오가 피치 버퍼에서 새어 나왔다", out.all { it == 0.toShort() })
        } finally {
            player.release()
        }
    }

    @Test
    fun `제거 체인의 지연을 앞서 읽어 출력이 재생 위치와 맞는다`() {
        // 좌우 역위상은 보컬 마스크가 건드리지 않는다 → 출력이 원본과 같은 위치에 그대로 나와야 한다
        val frames = 60_000
        val samples = ShortArray(frames * 2) {
            val v = ((it / 2 * 7919L % 20001) - 10000).toInt()
            (if (it % 2 == 0) v else -v).toShort()
        }
        val player = SourceWavPlayer(source(samples))
        try {
            player.muteMask = Stem.VOCAL.bit
            for (pos in longArrayOf(0, 2048, 30_000, frames - 2048L)) {
                val out = render(player, pos)
                assertEquals(2048 * 2, out.size)
                for (i in out.indices) {
                    assertEquals("pos=$pos i=$i", samples[pos.toInt() * 2 + i].toFloat(), out[i].toFloat(), 3f)
                }
            }
        } finally {
            player.release()
        }
    }

    @Test
    fun `시크한 지점의 출력은 처음부터 이어 재생한 출력과 바이트가 같다`() {
        val file = source(70_000)
        val continuous = SourceWavPlayer(file)
        val sought = SourceWavPlayer(file)
        try {
            continuous.muteMask = allMask
            sought.muteMask = allMask
            // 홉 격자에 걸치지 않는 위치를 포함해, 이어 재생한 쪽과 곧바로 시크한 쪽을 비교한다
            val played = HashMap<Long, ShortArray>()
            var pos = 0L
            while (pos < 70_000) {
                val out = render(continuous, pos, 1777)
                played[pos] = out
                pos += out.size / 2
            }
            for (target in played.keys.filter { it in listOf(0L, 1777L * 9, 1777L * 20, 1777L * 37) }) {
                seek(sought)
                assertArrayEquals("pos=$target", played[target], render(sought, target, 1777))
            }
        } finally {
            continuous.release()
            sought.release()
        }
    }

    @Test
    fun `곡 끝에서는 남은 만큼만 내주고 끝을 지나면 0을 돌려준다`() {
        val player = SourceWavPlayer(source(20_000))
        try {
            player.muteMask = Stem.DRUMS.bit
            assertEquals(1000 * 2, render(player, 19_000).size)
            assertEquals(0, render(player, 20_000).size)
        } finally {
            player.release()
        }
    }

    @Test
    fun `해제된 뒤의 렌더는 예외 대신 읽기 실패를 돌려준다`() {
        val player = SourceWavPlayer(source(20_000))
        player.muteMask = Stem.DRUMS.bit
        render(player, 0)
        player.release()
        assertEquals(-1, renderFrames(player, 2048, 2048))
    }

    private fun source(frames: Int): File =
        source(ShortArray(frames * 2) { ((it * 7919L % 24001) - 12000).toShort() })

    private fun source(samples: ShortArray): File {
        val file = tmp.newFile()
        WavWriter.create(file, PIPELINE_SAMPLE_RATE).use { it.writeShorts(samples, samples.size) }
        return file
    }

    /** 엔진이 시크 뒤 오디오 스레드에서 부르는 훅을 그대로 호출한다 */
    private fun seek(player: SourceWavPlayer) {
        SourceWavPlayer::class.java.getDeclaredMethod("resetProcessors").apply { isAccessible = true }.invoke(player)
    }

    private fun renderFrames(player: SourceWavPlayer, position: Long, request: Int): Int =
        SourceWavPlayer::class.java.getDeclaredMethod("renderChunk", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(player, position, request) as Int

    private fun render(player: SourceWavPlayer, position: Long, request: Int = 2048): ShortArray {
        val frames = renderFrames(player, position, request)
        val out = AudioTrackEngine::class.java.getDeclaredField("outShort").apply { isAccessible = true }.get(player) as ShortArray
        return out.copyOf(frames * 2)
    }
}
