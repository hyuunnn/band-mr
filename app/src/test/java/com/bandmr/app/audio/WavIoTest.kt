package com.bandmr.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavIoTest {

    @Test
    fun `본문이 잘리면 이전 청크를 반환하지 않고 실제 프레임만 읽는다`() {
        val file = File.createTempFile("truncated", ".wav")
        try {
            val pcm = shortArrayOf(100, 101, 200, 201, 300, 301, 400, 401)
            WavWriter.create(file, 44100).use { it.writeShorts(pcm, pcm.size) }
            RandomAccessFile(file, "rw").use { it.setLength(44L + 3 * 4) }
            WavReader(file).use { reader ->
                val buffer = ShortArray(4)
                assertEquals(2, reader.read(0, buffer, 2))
                assertEquals(1, reader.read(2, buffer, 2))
                assertArrayEquals(shortArrayOf(300, 301), buffer.copyOf(2))
                assertEquals(0, reader.read(3, buffer, 1))
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `잘린 마지막 프레임의 일부 바이트는 반환하지 않는다`() {
        val file = File.createTempFile("partial-frame", ".wav")
        try {
            val pcm = shortArrayOf(100, 101, 200, 201)
            WavWriter.create(file, 44100).use { it.writeShorts(pcm, pcm.size) }
            RandomAccessFile(file, "rw").use { it.setLength(44L + 4 + 3) }
            WavReader(file).use { reader ->
                val buffer = ShortArray(4) { -1 }
                assertEquals(1, reader.read(0, buffer, 2))
                assertArrayEquals(shortArrayOf(100, 101, -1, -1), buffer)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `WAV 쓰기-읽기 라운드트립`() {
        val f = File.createTempFile("wavtest", ".wav")
        val frames = 1000
        val data = ShortArray(frames * 2) { (it % 32767).toShort() }

        WavWriter.create(f, 44100).use { w -> w.writeShorts(data, data.size) }

        WavReader(f).use { r ->
            assertEquals(44100, r.sampleRate)
            assertEquals(2, r.channels)
            assertEquals(frames.toLong(), r.totalFrames)

            val out = ShortArray(frames * 2)
            val got = r.read(0, out, frames)
            assertEquals(frames, got)
            for (i in data.indices) assertEquals(data[i], out[i])

            // 중간 임의 위치 읽기
            val mid = ShortArray(20)
            assertEquals(10, r.read(500, mid, 10))
            for (i in 0 until 20) assertEquals(data[1000 + i], mid[i])
        }
        assertEquals(44L + data.size * 2L, f.length())
        f.delete()
    }

    @Test
    fun `여러 번 나눠 써도 헤더 크기가 갱신된다`() {
        val f = File.createTempFile("wavtest2", ".wav")
        val writer = WavWriter.create(f, 44100)
        val chunk = ShortArray(2000)
        repeat(5) { writer.writeShorts(chunk, chunk.size) }
        writer.close()
        assertEquals(44L + chunk.size * 2L * 5, f.length())

        WavReader(f).use { r -> assertEquals(5000L, r.totalFrames) }
        f.delete()
    }

    @Test
    fun `EOF에서 남은 프레임 수만큼만 읽는다`() {
        val f = File.createTempFile("wavtest3", ".wav")
        val total = 50
        WavWriter.create(f, 22050).use { w ->
            w.writeShorts(ShortArray(total * 2), total * 2)
        }
        WavReader(f).use { r ->
            val buf = ShortArray(total * 4)
            // 40프레임부터 30프레임 요청 → 끝까지 남은 10프레임만 반환
            assertEquals(10, r.read(40, buf, 30))
        }
        f.delete()
    }

    @Test
    fun `헤더 크기를 기록하지 못하면 close가 실패를 전파한다`() {
        val f = File.createTempFile("wavtest4", ".wav")
        try {
            val writer = WavWriter.create(f, 44100)
            writer.writeShorts(ShortArray(8), 8)
            // 본문 flush는 열린 스트림으로 끝나지만, 헤더를 다시 열 경로가 파일이 아니게 만든다
            assertTrue(f.delete() && f.mkdir())
            try {
                writer.close()
                fail("크기 필드가 0인 WAV를 정상 종료로 보고하면 안 된다")
            } catch (expected: IOException) {
            }
        } finally {
            f.deleteRecursively()
        }
    }

    @Test
    fun `40바이트를 넘는 확장 fmt 청크와 홀수 패딩을 건너뛰고 data를 읽는다`() {
        for (fmtSize in listOf(44, 45)) {
            val file = File.createTempFile("wav-ext-fmt-$fmtSize", ".wav")
            try {
                writeCustomWav(file, fmtSize = fmtSize, channels = 2, samples = shortArrayOf(123, -456, 789, -1011))
                WavReader(file).use { reader ->
                    assertEquals(44100, reader.sampleRate)
                    assertEquals(2, reader.channels)
                    assertEquals(2L, reader.totalFrames)
                    val out = ShortArray(4)
                    assertEquals(2, reader.read(0, out, 2))
                    assertArrayEquals(shortArrayOf(123, -456, 789, -1011), out)
                }
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `비정상 채널 수나 샘플레이트와 너무 짧은 fmt 청크는 헤더 파싱 단계에서 거부한다`() {
        val invalidCases = listOf(
            Triple(16, 0, 44100),
            Triple(16, 65, 44100),
            Triple(16, 0xFFFF, 44100),
            Triple(16, 2, 0),
            Triple(16, 2, -1),
            Triple(12, 2, 44100),
        )
        for ((fmtSize, channels, sampleRate) in invalidCases) {
            val file = File.createTempFile("wav-bad-$fmtSize-$channels-$sampleRate", ".wav")
            try {
                writeCustomWav(file, fmtSize = fmtSize, channels = channels, samples = shortArrayOf(1, 2), sampleRate = sampleRate)
                try {
                    WavReader(file).close()
                    fail("fmtSize=$fmtSize channels=$channels sampleRate=$sampleRate 는 거부되어야 한다")
                } catch (expected: IllegalArgumentException) {
                }
            } finally {
                file.delete()
            }
        }
    }

    private fun writeCustomWav(file: File, fmtSize: Int, channels: Int, samples: ShortArray, sampleRate: Int = 44100) {
        val fmtPad = fmtSize and 1
        val dataBytes = samples.size * 2
        val totalSize = 12 + 8 + fmtSize + fmtPad + 8 + dataBytes
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(WavReader.MAGIC_RIFF)
        buf.putInt(totalSize - 8)
        buf.putInt(WavReader.MAGIC_WAVE)
        buf.putInt(WavReader.CHUNK_FMT)
        buf.putInt(fmtSize)
        if (fmtSize >= 16) {
            buf.putShort(1)
            buf.putShort(channels.toShort())
            buf.putInt(sampleRate)
            buf.putInt(maxOf(sampleRate, 1) * maxOf(channels, 1) * 2)
            buf.putShort((maxOf(channels, 1) * 2).toShort())
            buf.putShort(16)
            repeat(fmtSize - 16 + fmtPad) { buf.put(0) }
        } else {
            repeat(fmtSize + fmtPad) { buf.put(0) }
        }
        buf.putInt(WavReader.CHUNK_DATA)
        buf.putInt(dataBytes)
        for (s in samples) buf.putShort(s)
        file.writeBytes(buf.array())
    }
}
