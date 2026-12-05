package com.bandmr.app.audio

import com.bandmr.app.data.Stem
import org.junit.Assert.*
import org.junit.Test

class DspChainChunkTest {
    @Test
    fun `모든 제거 마스크의 전체 PCM은 청크 크기와 무관하다`() {
        for (channels in 1..2) {
            val input = signal(20_001, channels)
            for (mask in 1..15) {
                val expected = render(input, channels, mask, intArrayOf(8192))
                for (chunks in listOf(intArrayOf(2048), intArrayOf(1, 137, 511, 512, 700, 1024))) {
                    assertArrayEquals("ch=$channels mask=$mask chunks=${chunks.toList()}",
                        expected, render(input, channels, mask, chunks))
                }
            }
        }
    }

    @Test
    fun `한 블록보다 짧은 입력도 지연과 잔여 출력을 잃지 않는다`() {
        for (channels in 1..2) {
            for (frames in listOf(1, 1023, 1024, 1025, 4095, 4096, 4097)) {
                val input = signal(frames, channels)
                val whole = render(input, channels, Stem.DRUMS.bit, intArrayOf(8192))
                assertEquals("ch=$channels frames=$frames",
                    (frames + SpectralStage.LATENCY_FRAMES) * channels, whole.size)
                assertArrayEquals("ch=$channels frames=$frames",
                    whole, render(input, channels, Stem.DRUMS.bit, intArrayOf(1)))
            }
        }
    }

    @Test
    fun `지연은 시작의 고정 길이 무음뿐이고 그 뒤로는 입력과 같은 순서로 이어진다`() {
        val frames = 40_000
        // 좌우 역위상은 보컬 마스크가 건드리지 않는다 → 출력에서 입력의 위치를 그대로 읽을 수 있다
        val input = ShortArray(frames * 2) { if (it % 2 == 0) 10000 else -10000 }
        val output = render(input, 2, Stem.VOCAL.bit, intArrayOf(2048))
        val latency = SpectralStage.LATENCY_FRAMES
        assertEquals((frames + latency) * 2, output.size)
        assertTrue(output.take(latency * 2).all { it == 0.toShort() })
        for (frame in 0 until frames) {
            assertEquals("frame=$frame", 10000f, output[(latency + frame) * 2].toFloat(), 3f)
            assertEquals("frame=$frame", -10000f, output[(latency + frame) * 2 + 1].toFloat(), 3f)
        }
    }

    @Test
    fun `할 일이 없는 마스크는 지연 없이 입력을 그대로 둔다`() {
        // AI 전용 스템만 0%인 경우, 그리고 좌우 단서가 없는 모노의 보컬·기타
        val cases = listOf(
            2 to (Stem.PIANO.bit or Stem.OTHER.bit),
            1 to (Stem.VOCAL.bit or Stem.GUITAR.bit or Stem.PIANO.bit),
        )
        for ((channels, mask) in cases) {
            val chain = DspChain(PIPELINE_SAMPLE_RATE, channels).also { it.muteMask = mask }
            assertEquals(0, chain.latencyFrames)
            assertEquals(0, chain.prerollFrames)
            val input = signal(5000, channels)
            assertArrayEquals("ch=$channels mask=$mask", input, render(input, channels, mask, intArrayOf(777)))
        }
    }

    @Test
    fun `스펙트럼 경로를 타는 마스크는 같은 고정 지연을 알린다`() {
        for (mask in 1..15) {
            val chain = DspChain(PIPELINE_SAMPLE_RATE, 2).also { it.muteMask = mask }
            assertEquals("mask=$mask", SpectralStage.LATENCY_FRAMES, chain.latencyFrames)
            assertEquals("mask=$mask", SpectralStage.PREROLL_FRAMES, chain.prerollFrames)
        }
    }

    private fun render(input: ShortArray, channels: Int, mask: Int, chunks: IntArray): ShortArray {
        val chain = DspChain(PIPELINE_SAMPLE_RATE, channels).also { it.muteMask = mask }
        val result = ArrayList<Short>()
        var pos = 0
        var chunk = 0
        while (pos < input.size) {
            val n = minOf(chunks[chunk++ % chunks.size] * channels, input.size - pos)
            val part = input.copyOfRange(pos, pos + n)
            chain.processInPlace(part, n)
            result.addAll(part.toList())
            pos += n
        }
        chain.drain { samples, count -> for (i in 0 until count) result.add(samples[i]) }
        return result.toShortArray()
    }

    private fun signal(frames: Int, channels: Int) =
        ShortArray(frames * channels) { ((it * 7919L % 24001) - 12000).toShort() }
}
