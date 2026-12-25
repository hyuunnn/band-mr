package com.bandmr.app.separation

import android.media.AudioFormat
import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * [AudioDecode]의 버퍼 재사용·청크 방출 경로 검증.
 *
 * 이 경로는 MediaCodec 뒤에 있어 계측 없이는 확인이 안 되는데, 정작 최근 두 번의 최적화가
 * 여기를 건드렸다: 디코드 출력 배열 재사용(유효 길이를 [count]로 전달)과 샘플 단위 방출 →
 * 청크 방출(ShortSink). 둘 다 틀리면 **예외 없이 조용히 잡음/무음**이 되는 종류라,
 * MediaCodec을 뺀 순수 JVM 부분만 떼어 계약을 고정한다.
 *
 *  1. 재사용 버퍼의 [count] 밖 잔여 데이터가 출력에 새지 않는다
 *  2. 청크를 어떻게 쪼개도(싱크 버퍼 경계 포함) 출력이 바이트 단위로 같다
 */
class AudioDecodeSinkTest {

    @Test
    fun `재사용 버퍼의 잔여 데이터는 출력에 섞이지 않는다`() {
        val chunks = split(pcm(frames = 5000, channels = 2), chunkShorts = 2048)

        // 정확히 잘라 넘긴 경우 vs 큰 버퍼를 재사용하며 유효 길이만 넘긴 경우
        val exact = runSession(chunks, channels = 2, inRate = PIPELINE_SAMPLE_RATE, garbageTail = 0)
        val reused = runSession(chunks, channels = 2, inRate = PIPELINE_SAMPLE_RATE, garbageTail = 4096)

        assertTrue("출력이 비어 있으면 비교가 무의미하다", exact.isNotEmpty())
        assertArrayEquals("count 밖 잔여 데이터가 출력에 섞였다", exact, reused)
    }

    @Test
    fun `잔여 데이터 자체는 실제로 섞일 수 있는 값이다`() {
        // 무의미화 방지: 잔여 표식을 count 안까지 넣으면 결과가 달라져야 한다
        // (안 달라지면 위 테스트가 아무것도 검증하지 못한다)
        val clean = pcm(frames = 2000, channels = 2)
        val dirty = clean.copyOf().also { for (i in it.size - 400 until it.size) it[i] = GARBAGE }

        val a = runSession(split(clean, 2048), 2, PIPELINE_SAMPLE_RATE, garbageTail = 0)
        val b = runSession(split(dirty, 2048), 2, PIPELINE_SAMPLE_RATE, garbageTail = 0)
        assertTrue("표식 값이 출력에 영향을 주지 않으면 비교가 무의미", !a.contentEquals(b))
    }

    @Test
    fun `청크 크기가 달라도 출력이 같다 - 같은 레이트`() {
        assertSplitInvariant(inRate = PIPELINE_SAMPLE_RATE)
    }

    @Test
    fun `청크 크기가 달라도 출력이 같다 - 다운샘플`() {
        assertSplitInvariant(inRate = 48_000)
    }

    @Test
    fun `청크 크기가 달라도 출력이 같다 - 업샘플`() {
        assertSplitInvariant(inRate = 22_050)
    }

    @Test
    fun `싱크 버퍼 경계를 넘겨도 방출 내용이 보존된다`() {
        // SINK_BUF보다 긴 입력을 넣어 flush가 여러 번 일어나게 한다
        val total = AudioDecode.SINK_BUF * 2 + 777
        val expected = ShortArray(total) { ((it * 37) % 30000 - 15000).toShort() }

        val got = ArrayList<Short>(total)
        val sink = AudioDecode.ShortSink { buf, n ->
            assertTrue("싱크는 유효 길이만 넘겨야 한다", n in 1..buf.size)
            for (i in 0 until n) got.add(buf[i])
        }
        expected.forEach { sink.add(it) }
        sink.flush()

        assertEquals(total, got.size)
        assertArrayEquals(expected, got.toShortArray())
    }

    @Test
    fun `모노 입력은 좌우 같은 값으로 복제된다`() {
        val frames = 3000
        val mono = ShortArray(frames) { ((it * 53) % 20000 - 10000).toShort() }
        val out = runSession(listOf(mono), channels = 1, inRate = PIPELINE_SAMPLE_RATE, garbageTail = 0)

        assertTrue(out.isNotEmpty())
        assertEquals("스테레오 interleaved로 나와야 한다", 0, out.size % 2)
        for (i in out.indices step 2) {
            assertEquals("i=$i", out[i], out[i + 1])
        }
    }

    @Test
    fun `4채널 입력은 좌우 항 수가 같으므로 균형이 유지된다`() {
        assertDownmixBalance(channels = 4)
    }

    @Test
    fun `6채널 입력은 좌우 항 수가 같으므로 균형이 유지된다`() {
        assertDownmixBalance(channels = 6)
    }

    @Test
    fun `3채널 입력의 좌우 균형은 항 수 정규화 그대로다`() {
        // 3ch는 좌 2항/우 1항이라 항 수가 어긋난다 — 정규화가 항 수 기준임을 고정한다
        // (균일 나눗셈이면 우측이 2배가 된다)
        assertDownmixBalance(channels = 3)
    }

    @Test
    fun `PCM 16bit Float 24bit 32bit 8bit 출력 버퍼를 16bit short로 정확히 변환한다`() {
        val dst = ShortArray(4)

        val pcm16 = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(Short.MIN_VALUE).putShort(0).putShort(Short.MAX_VALUE)
        pcm16.flip()
        assertEquals(3, AudioDecode.decodePcmToShorts(pcm16, AudioFormat.ENCODING_PCM_16BIT, dst))
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE), dst.copyOf(3))

        val pcmFloat = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(-1.5f).putFloat(0f).putFloat(0.5f).putFloat(1.5f)
        pcmFloat.flip()
        assertEquals(4, AudioDecode.decodePcmToShorts(pcmFloat, AudioFormat.ENCODING_PCM_FLOAT, dst))
        assertArrayEquals(
            shortArrayOf(
                DspChain.clampShort(-1.5f),
                DspChain.clampShort(0f),
                DspChain.clampShort(0.5f),
                DspChain.clampShort(1.5f),
            ),
            dst,
        )

        // 24-bit little-endian: -8388608(00 00 80), 0(00 00 00), +8388607(FF FF 7F), -1(FF FF FF)
        val pcm24 = ByteBuffer.wrap(
            byteArrayOf(
                0x00, 0x00, 0x80.toByte(),
                0x00, 0x00, 0x00,
                0xFF.toByte(), 0xFF.toByte(), 0x7F,
                0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            ),
        )
        assertEquals(4, AudioDecode.decodePcmToShorts(pcm24, AudioFormat.ENCODING_PCM_24BIT_PACKED, dst))
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE, -1), dst)

        val pcm32 = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(Int.MIN_VALUE).putInt(0).putInt(Int.MAX_VALUE)
        pcm32.flip()
        assertEquals(3, AudioDecode.decodePcmToShorts(pcm32, AudioFormat.ENCODING_PCM_32BIT, dst))
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, 0, Short.MAX_VALUE), dst.copyOf(3))

        val pcm8 = ByteBuffer.wrap(byteArrayOf(0, 128.toByte(), 255.toByte()))
        assertEquals(3, AudioDecode.decodePcmToShorts(pcm8, AudioFormat.ENCODING_PCM_8BIT, dst))
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, 0, 32512), dst.copyOf(3))
    }

    @Test
    fun `지원하지 않는 PCM 인코딩은 조용히 잡음으로 읽지 않고 예외로 실패한다`() {
        try {
            AudioDecode.decodePcmToShorts(ByteBuffer.allocate(8), AudioFormat.ENCODING_INVALID, ShortArray(4))
            fail("지원하지 않는 PCM 인코딩은 실패해야 한다")
        } catch (expected: IllegalStateException) {
        }
    }

    @Test
    fun `processTo와 flushTo는 람다 기반 process와 flush와 비트 단위로 같다`() {
        for (inRate in intArrayOf(PIPELINE_SAMPLE_RATE, 48_000, 22_050)) {
            val chunks = split(pcm(frames = 6000, channels = 2), chunkShorts = 1024)
            val viaLambda = ArrayList<Short>()
            val viaDirect = ArrayList<Short>()
            val lambdaSink = AudioDecode.ShortSink { buf, n -> for (i in 0 until n) viaLambda.add(buf[i]) }
            val directSink = AudioDecode.ShortSink { buf, n -> for (i in 0 until n) viaDirect.add(buf[i]) }
            val rLambda = AudioDecode.LinearResampler(inRate, PIPELINE_SAMPLE_RATE)
            val rDirect = AudioDecode.LinearResampler(inRate, PIPELINE_SAMPLE_RATE)
            var countLambda = 0L
            var countDirect = 0L

            chunks.forEach { chunk ->
                val frames = chunk.size / 2
                val l1 = FloatArray(frames) { chunk[it * 2] / 32768f }
                val r1 = FloatArray(frames) { chunk[it * 2 + 1] / 32768f }
                val l2 = l1.copyOf()
                val r2 = r1.copyOf()
                countLambda += rLambda.process(l1, r1, frames) { lo, ro ->
                    lambdaSink.add(DspChain.clampShort(lo))
                    lambdaSink.add(DspChain.clampShort(ro))
                }
                countDirect += rDirect.processTo(l2, r2, frames, directSink)
            }
            countLambda += rLambda.flush { lo, ro ->
                lambdaSink.add(DspChain.clampShort(lo))
                lambdaSink.add(DspChain.clampShort(ro))
            }
            countDirect += rDirect.flushTo(directSink)
            lambdaSink.flush()
            directSink.flush()

            assertTrue("inRate=$inRate 출력이 비어 있으면 비교가 무의미하다", viaLambda.isNotEmpty())
            assertEquals("inRate=$inRate 프레임 수 일치", countLambda, countDirect)
            assertArrayEquals(
                "inRate=$inRate 출력 PCM 비트 일치",
                viaLambda.toShortArray(),
                viaDirect.toShortArray(),
            )
        }
    }

    // ---------- 헬퍼 ----------

    private fun assertSplitInvariant(inRate: Int) {
        val data = pcm(frames = 6000, channels = 2)
        // 청크 크기: 프레임 정렬만 지키고 크기를 섞는다(MediaCodec 출력도 일정하지 않다)
        val a = runSession(split(data, 2048), 2, inRate, garbageTail = 0)
        val b = runSession(split(data, 512), 2, inRate, garbageTail = 0)
        val c = runSession(split(data, 8192), 2, inRate, garbageTail = 0)

        assertTrue(a.isNotEmpty())
        assertArrayEquals("inRate=$inRate: 청크 2048 vs 512", a, b)
        assertArrayEquals("inRate=$inRate: 청크 2048 vs 8192", a, c)
    }

    /**
     * 다채널 다운믹스 좌우 균형. 짝수 인덱스 채널은 [EVEN], 홀수는 [ODD]로 채워 넣고
     * 레이트 1:1로 돌려 리샘플 개입을 없앤다 — 그러면 출력 L은 [EVEN], R은 [ODD]가
     * 그대로 나와야 한다(항 수 기준 정규화). 나눗수가 항 수에서 어긋나면 짝수 채널에서
     * R이 [ODD] 대비 4/3배(+2.5dB) 커지고 좌우 불균형은 5/3배(+4.4dB)가 되어
     * 이 테스트가 걸린다.
     * flush가 마지막 프레임을 0쪽으로 보간하지만 1:1 레이트에서는 frac=0으로 정확히
     * 떨어지므로 끝까지 같은 기대값이 성립한다.
     */
    private fun assertDownmixBalance(channels: Int) {
        val frames = 1000
        val data = ShortArray(frames * channels) { i ->
            if ((i % channels) % 2 == 0) EVEN else ODD
        }
        val out = runSession(listOf(data), channels, PIPELINE_SAMPLE_RATE, garbageTail = 0)

        assertEquals("입력 프레임 수가 그대로 나와야 한다", frames * 2, out.size)
        // clampShort는 ×32767로 되살리므로 ×32768로 정규화된 값은 32767/32768만큼 줄어든다
        val expectedL = EVEN * (32767f / 32768f)
        val expectedR = ODD * (32767f / 32768f)
        for (i in 0 until frames) {
            assertEquals("L i=$i", expectedL, out[i * 2].toFloat(), 2f)
            assertEquals("R i=$i", expectedR, out[i * 2 + 1].toFloat(), 2f)
        }
    }

    /**
     * 실제 디코딩 루프를 그대로 재현한다: 리샘플러·스테레오 버퍼·싱크를 세션 하나로 공유하고,
     * [garbageTail]>0이면 MediaCodec 경로처럼 큰 버퍼를 재사용하며 유효 길이만 넘긴다.
     */
    private fun runSession(
        chunks: List<ShortArray>,
        channels: Int,
        inRate: Int,
        garbageTail: Int,
    ): ShortArray {
        val out = ArrayList<Short>()
        val sink = AudioDecode.ShortSink { buf, n -> for (i in 0 until n) out.add(buf[i]) }
        val resampler = AudioDecode.LinearResampler(inRate, PIPELINE_SAMPLE_RATE)
        val mix = AudioDecode.StereoMixBuf()

        var reuse = ShortArray(0)
        chunks.forEach { chunk ->
            val need = chunk.size + garbageTail
            if (reuse.size < need) reuse = ShortArray(need)
            reuse.fill(GARBAGE) // 이전 청크 잔여를 흉내
            System.arraycopy(chunk, 0, reuse, 0, chunk.size)
            AudioDecode.emitStereo44k(reuse, chunk.size, channels, resampler, sink, mix)
        }
        // 프로덕션과 동일한 마무리: 리샘플 지연분 플러시 → 싱크 플러시
        resampler.flushTo(sink)
        sink.flush()
        return out.toShortArray()
    }

    /** interleaved 테스트 신호(결정적). 좌우를 다르게 해 채널 뒤바뀜도 잡는다 */
    private fun pcm(frames: Int, channels: Int): ShortArray =
        ShortArray(frames * channels) { i ->
            val f = i / channels
            if (channels == 1 || i % 2 == 0) ((f * 41) % 24000 - 12000).toShort()
            else ((f * -29) % 18000 + 3000).toShort()
        }

    /** [chunkShorts] 단위로 자른다(프레임 정렬 유지 — 스테레오는 짝수) */
    private fun split(data: ShortArray, chunkShorts: Int): List<ShortArray> {
        val out = ArrayList<ShortArray>()
        var i = 0
        while (i < data.size) {
            val n = minOf(chunkShorts, data.size - i)
            out.add(data.copyOfRange(i, i + n))
            i += n
        }
        return out
    }

    private companion object {
        /** 재사용 버퍼에 남은 이전 청크를 흉내는 표식(무음이 아니어야 새는 걸 잡는다) */
        const val GARBAGE: Short = 0x5A5A

        /** 다운믹스 균형 테스트용 채널 값(짝수 인덱스=좌 합산, 홀수=우 합산) */
        const val EVEN: Short = 12000
        const val ODD: Short = 6000
    }
}
