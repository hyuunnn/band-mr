package com.bandmr.app.separation

import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.GpuMethod
import com.bandmr.app.data.Stem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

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
        interleavedS16ToFloat(src, frames = 2, dst = dst)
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
        val fade = seg / 4
        val hop = seg - fade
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
            openEngine = { _, backend ->
                assertEquals(GgufBackend.VULKAN, backend)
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
                    // 기존 선형 램프는 겹친 구간에서 두 가중치의 합이 (fade - 1) / fade다.
                    val overlap = i >= hop && i % hop < fade
                    val gain = if (overlap) (fade - 1f) / fade else 1f
                    assertEquals("$name L[$i]", expectedL * gain * 32767f, pcm[i * 2].toFloat(), 1f)
                    assertEquals("$name R[$i]", expectedR * gain * 32767f, pcm[i * 2 + 1].toFloat(), 1f)
                }
            }
        }
    }

    @Test
    fun `GPU 출력에 NaN이 나오면 엔진을 닫고 부분 파일을 지운 뒤 CPU로 넘기지 않고 실패한다`() {
        val outDir = tmp.newFolder("out-gpu-fail")
        val backends = mutableListOf<GgufBackend>()
        var closed = false

        val separator = GgufSeparator(
            openEngine = { _, backend ->
                backends += backend
                object : GgufSeparator.ChunkEngine {
                    override val numStems = 6
                    override val sampleRate = PIPELINE_SAMPLE_RATE
                    override fun processChunk(input: FloatArray, output: FloatArray): Int {
                        java.util.Arrays.fill(output, 0.25f)
                        output[10] = Float.NaN
                        return output.size
                    }

                    override fun close() {
                        closed = true
                    }
                }
            },
        )

        val error = assertThrows(GpuSeparationException::class.java) {
            separator.separate(
                modelFile = tmp.newFile("dummy.gguf"),
                config = ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder),
                inputWav = writeStereoWav(100),
                outDir = outDir,
                segmentSamples = 64,
                preferGpu = true,
            )
        }

        assertEquals(GpuSeparationException.MESSAGE, error.message)
        assertEquals(listOf(GgufBackend.VULKAN), backends)
        assertTrue(closed)
        assertFalse(outDir.exists())
    }

    @Test
    fun `Vulkan 초기화는 복구 마커 안에서 하고 실패하면 CPU로 넘기지 않는다`() {
        val marker = File(tmp.root, "gpu-attempt")
        val attempts = mutableListOf<GgufBackend>()
        val tier = Tier.BS_ROFORMER_6
        val separator = GgufSeparator { _, backend ->
            attempts += backend
            assertTrue(marker.exists())
            error("Vulkan initialization failed")
        }

        val error = assertThrows(GpuSeparationException::class.java) {
            separator.separate(
                tmp.newFile(), ModelConfig(stemOrder = tier.stemOrder), writeStereoWav(20), tmp.newFolder(),
                segmentSamples = 64, gpuAttemptMarker = marker,
            )
        }

        assertEquals("Vulkan initialization failed", error.cause?.message)
        assertEquals(listOf(GgufBackend.VULKAN), attempts)
        assertFalse(marker.exists())
    }

    @Test
    fun `입력 프레임을 읽지 못하면 스템 파일을 분리 결과로 반환하지 않는다`() {
        val empty = writeStereoWav(0)
        val headerOnly = writeStereoWav(10)
        java.io.RandomAccessFile(headerOnly, "rw").use { it.setLength(44) }
        val tier = Tier.DEMUCS_4_GGUF
        for (input in listOf(empty, headerOnly)) {
            val error = assertThrows(InvalidInputWavException::class.java) {
                separateStemChunks(
                    ExecutionBackend.CPU, ModelConfig(stemOrder = tier.stemOrder), input, tmp.newFolder(),
                    seg = 64, onProgress = { _, _ -> }, isCancelled = { false }, planar = true,
                ) { _, _ -> throw AssertionError("빈 입력을 추론했습니다") }
            }
            assertEquals("분리할 오디오 데이터가 없습니다", error.message)
        }
    }

    @Test
    fun `잘리거나 빈 WAV는 GPU 분리 중 실패해도 CPU로 다시 처리하지 않는다`() {
        val truncated = writeStereoWav(130)
        java.io.RandomAccessFile(truncated, "rw").use { it.setLength(44L + 70 * 4) }
        assertTrue(wavFailure(truncated, expectedChunks = 1) is InvalidInputWavException)
        assertTrue(wavFailure(writeStereoWav(0)) is InvalidInputWavException)
        assertTrue(wavFailure(tmp.newFile()) is InvalidInputWavException)
    }

    @Test
    fun `사라진 WAV는 손상된 캐시로 처리하지 않는다`() {
        assertTrue(wavFailure(File(tmp.root, "missing.wav")) is FileNotFoundException)
    }

    @Test
    fun `스템 파일을 만들 수 없으면 CPU 추론을 반복하거나 입력 캐시를 무효화하지 않는다`() {
        val out = tmp.newFile()
        assertFalse(wavFailure(writeStereoWav(20), out) is InvalidInputWavException)
        assertTrue(out.isFile)
    }

    private fun wavFailure(input: File, out: File = tmp.newFolder(), expectedChunks: Int = 0): IOException {
        val tier = Tier.DEMUCS_4_GGUF
        val marker = File(tmp.root, "gpu-attempt")
        val attempts = mutableListOf<GgufBackend>()
        var inferred = 0
        val separator = GgufSeparator { _, backend ->
            attempts += backend
            object : GgufSeparator.ChunkEngine {
                override val numStems = tier.stemOrder.size
                override val sampleRate = PIPELINE_SAMPLE_RATE
                override val planar = true
                override fun processChunk(input: FloatArray, output: FloatArray): Int {
                    inferred++
                    return output.size
                }
                override fun close() = Unit
            }
        }

        val error = assertThrows(IOException::class.java) {
            separator.separate(
                tmp.newFile(), ModelConfig(stemOrder = tier.stemOrder), input, out,
                segmentSamples = 64, gpuAttemptMarker = marker,
            )
        }
        assertEquals(listOf(GgufBackend.VULKAN), attempts)
        assertEquals(expectedChunks, inferred)
        assertFalse(marker.exists())
        return error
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
                openEngine = { _, backend ->
                    assertEquals(GgufBackend.CPU, backend)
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
    fun `마지막 청크 추론 중 취소하면 결과를 쓰거나 CPU로 넘기지 않는다`() {
        val inputWav = writeStereoWav(20)
        val outDir = tmp.newFolder("out-cancel")
        val modelFile = tmp.newFile("dummy.gguf")
        val backends = mutableListOf<GgufBackend>()
        var cancelled = false

        val separator = GgufSeparator(
            openEngine = { _, backend ->
                backends += backend
                object : GgufSeparator.ChunkEngine {
                    override val numStems = 6
                    override val sampleRate = PIPELINE_SAMPLE_RATE
                    override fun processChunk(input: FloatArray, output: FloatArray): Int {
                        cancelled = true
                        return output.size
                    }
                    override fun close() {}
                }
            },
        )

        assertThrows(CancellationException::class.java) {
            separator.separate(
                modelFile = modelFile,
                config = ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder),
                inputWav = inputWav,
                outDir = outDir,
                segmentSamples = 64,
                preferGpu = true,
                onProgress = { _, _ -> throw AssertionError("취소 후 진행률이 갱신됐습니다") },
                isCancelled = { cancelled },
            )
        }
        assertTrue(cancelled)
        assertEquals(listOf(GgufBackend.VULKAN), backends)
        assertFalse(File(outDir, "vocals.wav").exists() && WavReader(File(outDir, "vocals.wav")).use { it.totalFrames > 0 })
    }

    private class FakeEngine : GgufSeparator.ChunkEngine {
        override val numStems = 6
        override val sampleRate = PIPELINE_SAMPLE_RATE
        override fun processChunk(input: FloatArray, output: FloatArray): Int {
            output.fill(0.25f)
            return output.size
        }
        override fun close() = Unit
    }

    private fun separateBsRoformer(separator: GgufSeparator, preferGpu: Boolean = true): Map<Stem, File> =
        separator.separate(
            tmp.newFile(), ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder), writeStereoWav(100), tmp.newFolder(),
            segmentSamples = 64, preferGpu = preferGpu,
        )

    @Test
    fun `GPU 방식이 OpenCL이면 엔진을 OpenCL로 연다`() {
        val attempts = mutableListOf<GgufBackend>()
        val separator = GgufSeparator(GgufBackend.OPENCL) { _, backend ->
            attempts += backend
            FakeEngine()
        }

        val result = separateBsRoformer(separator)

        assertEquals(listOf(GgufBackend.OPENCL), attempts)
        result.values.forEach { file -> WavReader(file).use { assertEquals(100L, it.totalFrames) } }
    }

    @Test
    fun `OpenCL 엔진을 열지 못하면 Vulkan이나 CPU로 넘기지 않고 실패한다`() {
        val attempts = mutableListOf<GgufBackend>()
        val separator = GgufSeparator(GgufBackend.OPENCL) { _, backend ->
            attempts += backend
            error("ggml OpenCL backend is unavailable")
        }

        val error = assertThrows(GpuSeparationException::class.java) { separateBsRoformer(separator) }

        assertEquals("ggml OpenCL backend is unavailable", error.cause?.message)
        assertEquals(listOf(GgufBackend.OPENCL), attempts)
    }

    @Test
    fun `GPU 가속이 꺼져 있으면 GPU 방식과 무관하게 CPU 엔진을 연다`() {
        val attempts = mutableListOf<GgufBackend>()
        val separator = GgufSeparator(GgufBackend.OPENCL) { _, backend ->
            attempts += backend
            FakeEngine()
        }

        assertEquals(6, separateBsRoformer(separator, preferGpu = false).size)
        assertEquals(listOf(GgufBackend.CPU), attempts)
    }

    @Test
    fun `고른 GPU 방식을 모델에 맞춰 바꾸지 않고 그대로 GGUF 백엔드로 쓴다`() {
        for (tier in listOf(Tier.BS_ROFORMER_6, Tier.DEMUCS_6_GGUF, Tier.DEMUCS_4_GGUF)) {
            assertEquals(GgufBackend.VULKAN, GgufSeparator.create(tier, GpuMethod.VULKAN).gpuBackend)
            assertEquals(GgufBackend.OPENCL, GgufSeparator.create(tier, GpuMethod.OPENCL).gpuBackend)
            assertEquals(GgufBackend.HEXAGON, GgufSeparator.create(tier, GpuMethod.HEXAGON).gpuBackend)
        }
    }

    @Test
    fun `Hexagon NPU 백엔드는 진행 표시를 NPU로 알리고 실패 시 CPU로 넘기지 않는다`() {
        val stages = mutableListOf<String>()
        val okSep = GgufSeparator(GgufBackend.HEXAGON) { _, backend ->
            assertEquals(GgufBackend.HEXAGON, backend)
            FakeEngine()
        }
        okSep.separate(
            tmp.newFile(), ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder), writeStereoWav(100), tmp.newFolder(),
            segmentSamples = 64, preferGpu = true,
            onProgress = { _, stage -> stages += stage },
        )
        assertTrue(stages.any { "(NPU)" in it })

        val attempts = mutableListOf<GgufBackend>()
        val failSep = GgufSeparator(GgufBackend.HEXAGON) { _, backend ->
            attempts += backend
            error("ggml Hexagon backend is unavailable")
        }
        assertThrows(GpuSeparationException::class.java) { separateBsRoformer(failSep) }
        assertEquals(listOf(GgufBackend.HEXAGON), attempts)
    }

    @Test
    fun `prepareGpu는 gpuAttemptMarker 안에서 실행되고 실패 시 마커를 지우며 CPU 실행에서는 호출되지 않는다`() {
        val marker = File(tmp.root, GPU_ATTEMPT_MARKER_NAME)
        var markerExistedInPrepare = false
        var openCalled = false
        val separator = GgufSeparator(GgufBackend.HEXAGON) { _, _ ->
            openCalled = true
            FakeEngine()
        }

        assertThrows(GpuSeparationException::class.java) {
            separator.separate(
                tmp.newFile(), ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder), writeStereoWav(100), tmp.newFolder(),
                segmentSamples = 64, preferGpu = true, gpuAttemptMarker = marker,
                prepareGpu = {
                    markerExistedInPrepare = marker.exists()
                    error("Hexagon HTP 런타임 파일이 없습니다 (arch=0)")
                },
            )
        }
        assertTrue(markerExistedInPrepare)
        assertFalse(marker.exists())
        assertFalse(openCalled)

        var preparedOnCpu = false
        separator.separate(
            tmp.newFile(), ModelConfig(stemOrder = Tier.BS_ROFORMER_6.stemOrder), writeStereoWav(100), tmp.newFolder(),
            segmentSamples = 64, preferGpu = false, gpuAttemptMarker = marker,
            prepareGpu = { preparedOnCpu = true },
        )
        assertFalse(preparedOnCpu)
        assertTrue(openCalled)
    }

    @Test
    fun `네이티브 백엔드 번호는 gguf_backend_h의 GgufBackendKind와 같다`() {
        assertEquals(0, GgufBackend.CPU.nativeId)
        assertEquals(1, GgufBackend.VULKAN.nativeId)
        assertEquals(2, GgufBackend.OPENCL.nativeId)
        assertEquals(3, GgufBackend.HEXAGON.nativeId)
    }
}
