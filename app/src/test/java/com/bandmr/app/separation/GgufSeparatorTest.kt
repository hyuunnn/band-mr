package com.bandmr.app.separation

import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs

class GgufSeparatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeStereoWav(frames: Int): File {
        val file = File.createTempFile("input_${frames}_", ".wav", tmp.root)
        WavWriter.create(file, PIPELINE_SAMPLE_RATE).use { w ->
            val buf = ShortArray(frames * 2)
            for (i in 0 until frames) {
                buf[i * 2] = ((i % 200) * 50).toShort()
                buf[i * 2 + 1] = (-(i % 200) * 40).toShort()
            }
            w.writeShorts(buf, buf.size)
        }
        return file
    }

    @Test
    fun `interleavedS16ToFloat는 활성 구간을 정규화하고 나머지를 0으로 채운다`() {
        val src = shortArrayOf(16384, -16384, 8192, -8192)
        val dst = FloatArray(8) { 99f }
        GgufSeparator.interleavedS16ToFloat(src, frames = 2, seg = 4, dst = dst)
        assertEquals(0.5f, dst[0], 1e-5f)
        assertEquals(-0.5f, dst[1], 1e-5f)
        assertEquals(0.25f, dst[2], 1e-5f)
        assertEquals(-0.25f, dst[3], 1e-5f)
        for (i in 4 until 8) assertEquals(0f, dst[i], 0f)
    }

    @Test
    fun `6스템 스트리밍 오버랩-애드는 원본 길이와 스템별 L R 매핑을 정확히 보존한다`() {
        assertStereoLayout(planar = false)
        assertStereoLayout(planar = true)
    }

    private fun assertStereoLayout(planar: Boolean) {
        val totalFrames = 260
        val seg = 64
        val inputWav = writeStereoWav(totalFrames)
        val outDir = tmp.newFolder()
        val modelFile = tmp.newFile()
        val tier = if (planar) Tier.DEMUCS_6_GGUF else Tier.BS_ROFORMER_6
        val stemOrder = tier.stemOrder
        val stemValues = listOf(
            0.10f to -0.10f, // 0
            0.20f to -0.20f, // 1
            0.30f to -0.30f, // 2: other
            0.40f to -0.40f, // 3: vocals
            0.50f to -0.50f, // 4: guitar
            0.60f to -0.60f, // 5: piano
        )
        var closed = false
        var processed = false

        val separator = GgufSeparator(
            gpuAvailable = { true },
            openEngine = { _, backend ->
                assertEquals(ExecutionBackend.GPU, backend)
                object : GgufSeparator.ChunkEngine {
                    override val numStems = 6
                    override val sampleRate = PIPELINE_SAMPLE_RATE
                    override val planar = planar
                    override fun processChunk(input: FloatArray, output: FloatArray): Int {
                        assertEquals(seg * 2, input.size)
                        if (!processed) {
                            val right = if (planar) seg + 1 else 3
                            assertEquals(50f / 32768f, input[if (planar) 1 else 2], 0f)
                            assertEquals(-40f / 32768f, input[right], 0f)
                            processed = true
                        }
                        for (s in 0 until 6) {
                            val (vl, vr) = stemValues[s]
                            val base = s * 2 * seg
                            for (j in 0 until seg) {
                                val sample = if (planar) j else j * 2
                                output[base + sample] = vl
                                output[base + sample + if (planar) seg else 1] = vr
                            }
                        }
                        return output.size
                    }

                    override fun close() {
                        closed = true
                    }
                }
            },
        )

        val stages = mutableListOf<String>()
        val result = separator.separate(
            modelFile = modelFile,
            config = ModelConfig(stemOrder = stemOrder),
            inputWav = inputWav,
            outDir = outDir,
            segmentSamples = seg,
            preferGpu = true,
            onProgress = { _, stage -> stages += stage },
        )

        assertTrue(closed)
        assertEquals(Stem.entries.toSet(), result.keys)
        assertTrue(stages.isNotEmpty() && stages.all { "(GPU)" in it })

        stemOrder.forEachIndexed { idx, name ->
            val stem = Stem.fromFileName(name)!!
            val wavFile = result.getValue(stem)
            val (expectedL, expectedR) = stemValues[idx]
            WavReader(wavFile).use { r ->
                assertEquals(totalFrames.toLong(), r.totalFrames)
                val pcm = ShortArray(totalFrames * 2)
                assertEquals(totalFrames, r.read(0, pcm, totalFrames))
                for (i in 0 until totalFrames) {
                    val gotL = pcm[i * 2] / 32768f
                    val gotR = pcm[i * 2 + 1] / 32768f
                    // 크로스페이드 구간(weightAt 합 = 1 ± 1/fade) 포함 1 LSB~약간 여유 허용
                    assertTrue(
                        "$name L[$i]=$gotL expected=$expectedL",
                        abs(gotL - expectedL) < 0.04f,
                    )
                    assertTrue(
                        "$name R[$i]=$gotR expected=$expectedR",
                        abs(gotR - expectedR) < 0.04f,
                    )
                }
            }
        }
    }

    @Test
    fun `GPU 출력에 NaN이 나오면 세션을 닫고 CPU로 폴백한다`() {
        val totalFrames = 100
        val seg = 64
        val inputWav = writeStereoWav(totalFrames)
        val outDir = tmp.newFolder("out-fallback")
        val modelFile = tmp.newFile("dummy.gguf")
        val backends = mutableListOf<ExecutionBackend>()
        var gpuClosedBeforeCpuOpen = false
        var gpuClosed = false

        val separator = GgufSeparator(
            gpuAvailable = { true },
            openEngine = { _, backend ->
                backends += backend
                if (backend == ExecutionBackend.CPU) {
                    gpuClosedBeforeCpuOpen = gpuClosed
                }
                object : GgufSeparator.ChunkEngine {
                    override val numStems = 6
                    override val sampleRate = PIPELINE_SAMPLE_RATE
                    override fun processChunk(input: FloatArray, output: FloatArray): Int {
                        java.util.Arrays.fill(output, 0.25f)
                        if (backend == ExecutionBackend.GPU) {
                            output[10] = Float.NaN
                        }
                        return output.size
                    }

                    override fun close() {
                        if (backend == ExecutionBackend.GPU) gpuClosed = true
                    }
                }
            },
        )

        val result = separator.separate(
            modelFile = modelFile,
            config = ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder),
            inputWav = inputWav,
            outDir = outDir,
            segmentSamples = seg,
            preferGpu = true,
        )

        assertEquals(listOf(ExecutionBackend.GPU, ExecutionBackend.CPU), backends)
        assertTrue(gpuClosedBeforeCpuOpen)
        assertEquals(6, result.size)
        result.values.forEach { file ->
            WavReader(file).use { r -> assertEquals(totalFrames.toLong(), r.totalFrames) }
        }
    }

    @Test
    fun `CPU 두 번째 청크의 출력이 부족하거나 비유한 값이 있으면 실패한다`() {
        val inputWav = writeStereoWav(130)
        val modelFile = tmp.newFile("dummy.gguf")
        val invalidOutputs: List<(FloatArray) -> Int> = listOf(
            { 0 },
            { it.size - 1 },
            { output ->
                output[10] = Float.POSITIVE_INFINITY
                output.size
            },
        )

        for (invalidOutput in invalidOutputs) {
            var chunks = 0
            var progressUpdates = 0
            var closed = false
            val separator = GgufSeparator(
                gpuAvailable = { false },
                openEngine = { _, backend ->
                    assertEquals(ExecutionBackend.CPU, backend)
                    object : GgufSeparator.ChunkEngine {
                        override val numStems = 6
                        override val sampleRate = PIPELINE_SAMPLE_RATE

                        override fun processChunk(input: FloatArray, output: FloatArray): Int {
                            chunks++
                            if (chunks == 2) return invalidOutput(output)
                            output.fill(0.25f)
                            return output.size
                        }

                        override fun close() {
                            closed = true
                        }
                    }
                },
            )

            assertThrows(IllegalStateException::class.java) {
                separator.separate(
                    modelFile = modelFile,
                    config = ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder),
                    inputWav = inputWav,
                    outDir = tmp.newFolder(),
                    segmentSamples = 64,
                    preferGpu = false,
                    onProgress = { _, _ -> progressUpdates++ },
                )
            }
            assertEquals(2, chunks)
            assertEquals(1, progressUpdates)
            assertTrue(closed)
        }
    }

    @Test
    fun `사용자 취소는 CPU로 폴백하지 않고 CancellationException을 던진다`() {
        val inputWav = writeStereoWav(100)
        val outDir = tmp.newFolder("out-cancel")
        val modelFile = tmp.newFile("dummy.gguf")
        val backends = mutableListOf<ExecutionBackend>()

        val separator = GgufSeparator(
            gpuAvailable = { true },
            openEngine = { _, backend ->
                backends += backend
                object : GgufSeparator.ChunkEngine {
                    override val numStems = 6
                    override val sampleRate = PIPELINE_SAMPLE_RATE
                    override fun processChunk(input: FloatArray, output: FloatArray): Int {
                        return output.size
                    }
                    override fun close() {}
                }
            },
        )

        var threwCancel = false
        try {
            separator.separate(
                modelFile = modelFile,
                config = ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder),
                inputWav = inputWav,
                outDir = outDir,
                segmentSamples = 64,
                preferGpu = true,
                isCancelled = { true },
            )
        } catch (_: CancellationException) {
            threwCancel = true
        }
        assertTrue(threwCancel)
        assertEquals(listOf(ExecutionBackend.GPU), backends)
        assertFalse(File(outDir, "vocals.wav").exists() && WavReader(File(outDir, "vocals.wav")).use { it.totalFrames > 0 })
    }
}
