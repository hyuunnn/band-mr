package com.bandmr.app.export

import com.bandmr.app.audio.AudioTrackEngine
import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.PitchShifter
import com.bandmr.app.audio.SourceWavPlayer
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.Stem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MixWavExportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 10_000)
    fun `취소된 렌더의 정리는 새 내보내기를 손상시키지 않는다`() = runBlocking {
        val cache = temp.newFolder("cache")
        val rendering = CountDownLatch(1)
        val finishRender = CountDownLatch(1)
        var cancelledCopy = false
        var firstTmp: File? = null
        val samples = ShortArray(2048) { (it - 1000).toShort() }
        val dest = temp.newFile("saved.wav")
        val first = launch(Dispatchers.IO) {
            writeMixWav(cache, render = { writer ->
                writer.writeShorts(samples, samples.size)
                firstTmp = cache.listFiles()!!.single()
                rendering.countDown()
                check(finishRender.await(5, TimeUnit.SECONDS))
                // 취소를 소비하지 않는 블로킹 렌더도 복사 전에 차단해야 한다.
                writer.writeShorts(samples, samples.size)
            }, copyToDestination = { cancelledCopy = true })
        }
        try {
            assertTrue(rendering.await(5, TimeUnit.SECONDS))
            first.cancel()
            writeMixWav(cache, render = { it.writeShorts(samples, samples.size) }) {
                assertNotEquals(firstTmp, it)
                it.copyTo(dest, overwrite = true)
            }
            assertTrue(firstTmp!!.exists())
            finishRender.countDown()
            first.join()

            assertFalse(cancelledCopy)
            assertFalse(firstTmp.exists())
            assertTrue(cache.listFiles()!!.isEmpty())
            WavReader(dest).use { reader ->
                val actual = ShortArray(samples.size)
                assertEquals(samples.size / 2, reader.read(0, actual, samples.size / 2))
                assertArrayEquals(samples, actual)
            }
        } finally {
            finishRender.countDown()
            first.cancel()
        }
    }

    @Test
    fun `정상 내보내기는 기존 WAV 작성 결과와 바이트가 같다`() = runBlocking {
        val cache = temp.newFolder("cache")
        val reference = temp.newFile("reference.wav")
        val dest = temp.newFile("saved.wav")
        val samples = ShortArray(16_384) { (it * 31).toShort() }
        WavWriter.create(reference, PIPELINE_SAMPLE_RATE).use { it.writeShorts(samples, samples.size) }
        writeMixWav(cache, render = { it.writeShorts(samples, samples.size) }) {
            it.copyTo(dest, overwrite = true)
        }
        assertArrayEquals(reference.readBytes(), dest.readBytes())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun `렌더 실패 시 임시 파일을 정리하고 목적지를 건드리지 않는다`() = runBlocking {
        val cache = temp.newFolder("cache")
        var copied = false
        try {
            writeMixWav(cache, render = {
                it.writeShorts(shortArrayOf(1, 2), 2)
                error("render failed")
            }, copyToDestination = { copied = true })
            fail("렌더 실패가 전파되어야 함")
        } catch (e: IllegalStateException) {
            assertEquals("render failed", e.message)
        }
        assertFalse(copied)
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun `원본 믹스 렌더는 원본과 길이가 같고 재생에서 들은 소리와 바이트가 같다`() = runBlocking {
        val frames = 50_000
        val source = temp.newFile("source.wav")
        val samples = ShortArray(frames * 2) { ((it * 7919L % 24001) - 12000).toShort() }
        WavWriter.create(source, PIPELINE_SAMPLE_RATE).use { it.writeShorts(samples, samples.size) }
        val mask = Stem.VOCAL.bit or Stem.DRUMS.bit or Stem.BASS.bit or Stem.GUITAR.bit

        for (semitones in intArrayOf(0, 3)) {
            val dest = temp.newFile("saved_$semitones.wav")
            WavWriter.create(dest, PIPELINE_SAMPLE_RATE).use { writer ->
                WavReader(source).use { reader ->
                    renderOriginalMix(
                        reader,
                        DspChain(PIPELINE_SAMPLE_RATE, 2).also { it.muteMask = mask },
                        PitchShifter().also { it.semitones = semitones },
                        writer,
                    )
                }
            }
            val exported = ShortArray(frames * 2)
            WavReader(dest).use { reader ->
                assertEquals(frames.toLong(), reader.totalFrames)
                assertEquals(frames, reader.read(0, exported, frames))
            }
            assertArrayEquals("semitones=$semitones", played(source, mask, semitones, frames), exported)
        }
    }

    @Test
    fun `손상되거나 0프레임인 입력 WAV는 InvalidInputWavException으로 거부한다`() {
        val corrupt = temp.newFile("corrupt.wav").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            openValidInputWav(corrupt).close()
            fail("손상된 WAV가 거부되어야 함")
        } catch (_: InvalidInputWavException) {
            // 기대 결과
        }

        val empty = temp.newFile("empty.wav")
        WavWriter.create(empty, PIPELINE_SAMPLE_RATE).close()
        try {
            openValidInputWav(empty).close()
            fail("0프레임 WAV가 거부되어야 함")
        } catch (_: InvalidInputWavException) {
            // 기대 결과
        }

        val wrongRate = temp.newFile("wrong_rate.wav")
        WavWriter.create(wrongRate, 48_000).use { it.writeShorts(ShortArray(200), 200) }
        try {
            openValidInputWav(wrongRate).close()
            fail("44.1kHz가 아닌 WAV가 거부되어야 함")
        } catch (_: InvalidInputWavException) {
            // 기대 결과
        }
    }

    @Test
    fun `본문이 헤더 길이보다 잘린 입력 WAV는 렌더 중 InvalidInputWavException으로 거부한다`() = runBlocking {
        val full = temp.newFile("full.wav")
        val frames = 10_000
        WavWriter.create(full, PIPELINE_SAMPLE_RATE).use {
            it.writeShorts(ShortArray(frames * 2), frames * 2)
        }
        val truncated = temp.newFile("truncated.wav")
        val fullBytes = full.readBytes()
        // 헤더(44바이트)는 10,000프레임을 선언하지만 실제 본문은 절반만 남긴다.
        truncated.writeBytes(fullBytes.copyOf(44 + (frames / 2) * 4))

        val dest = temp.newFile("out_truncated.wav")
        try {
            WavWriter.create(dest, PIPELINE_SAMPLE_RATE).use { writer ->
                openValidInputWav(truncated).use { reader ->
                    renderOriginalMix(
                        reader,
                        DspChain(PIPELINE_SAMPLE_RATE, 2),
                        PitchShifter(),
                        writer,
                    )
                }
            }
            fail("본문이 잘린 WAV는 거부되어야 함")
        } catch (_: InvalidInputWavException) {
            // 기대 결과
        }
    }

    /** 재생기([SourceWavPlayer])가 처음부터 끝까지 오디오 트랙에 넘기는 PCM */
    private fun played(source: File, mask: Int, semitones: Int, frames: Int): ShortArray {
        val player = SourceWavPlayer(source)
        try {
            player.muteMask = mask
            player.semitones = semitones
            val render = SourceWavPlayer::class.java
                .getDeclaredMethod("renderChunk", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val buffer = AudioTrackEngine::class.java.getDeclaredField("outShort")
                .apply { isAccessible = true }.get(player) as ShortArray
            val out = ShortArray(frames * 2)
            var pos = 0
            while (pos < frames) {
                val got = render.invoke(player, pos.toLong(), 2048) as Int
                assertTrue("pos=$pos got=$got", got > 0)
                buffer.copyInto(out, pos * 2, 0, got * 2)
                pos += got
            }
            return out
        } finally {
            player.release()
        }
    }
}
