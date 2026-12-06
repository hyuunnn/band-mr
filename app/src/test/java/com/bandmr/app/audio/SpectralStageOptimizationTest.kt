package com.bandmr.app.audio

import com.bandmr.app.data.Stem
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * 최적화한 [SpectralStage]·[Fft]와 최적화 전 구현(채널별 radix-2 FFT 4회/홉)의 출력을 같은 입력에서 비교한다.
 * 최적화 경로는 좌우 복소 결합 FFT 2회/홉, radix-4, 9개 값의 고정 비교 네트워크(시간축 중간값),
 * 단일 패스 주파수축 중간값을 사용한다.
 */
class SpectralStageOptimizationTest {

    private val sr = PIPELINE_SAMPLE_RATE

    @Test
    fun `radix-4 FFT 출력은 기존 radix-2 FFT와 부동소수점 반올림 오차 안에서 일치한다`() {
        var maxDiff = 0f
        for (n in intArrayOf(4, 16, 64, 128, 256, 1024, 4096)) {
            val opt = Fft(n)
            val base = BaselineFft(n)
            val origRe = FloatArray(n) { ((it * 7919 % 2001) - 1000) / 1000f }
            val origIm = FloatArray(n) { ((it * 6271 % 2001) - 1000) / 1000f }

            for (inverse in booleanArrayOf(false, true)) {
                val r1 = origRe.copyOf(); val i1 = origIm.copyOf()
                val r2 = origRe.copyOf(); val i2 = origIm.copyOf()
                opt.run(r1, i1, inverse)
                base.run(r2, i2, inverse)
                val tol = if (inverse) 1e-5f else 5e-3f
                for (k in 0 until n) {
                    val dr = abs(r1[k] - r2[k])
                    val di = abs(i1[k] - i2[k])
                    if (inverse) {
                        if (dr > maxDiff) maxDiff = dr
                        if (di > maxDiff) maxDiff = di
                    }
                    assertTrue("n=$n inv=$inverse k=$k dr=$dr di=$di", dr <= tol && di <= tol)
                }
            }
        }
        // 실측 최대 역변환 오차: < 1e-6f (허용 오차 1e-5f)
        assertTrue("maxInvDiff=$maxDiff", maxDiff <= 1e-5f)
    }

    @Test
    fun `최적화 SpectralStage 출력은 기존 구현과 스테레오·모노·4종 마스크·여러 청크 크기에서 일치한다`() {
        val masks = listOf(
            "VOCAL" to Stem.VOCAL.bit,
            "DRUMS" to Stem.DRUMS.bit,
            "BASS" to Stem.BASS.bit,
            "GUITAR" to Stem.GUITAR.bit,
            "ALL" to (Stem.VOCAL.bit or Stem.DRUMS.bit or Stem.BASS.bit or Stem.GUITAR.bit),
        )
        val chunks = intArrayOf(137, 1024, 2048, 4096)

        var maxFloatErrStereo = 0f
        var maxFloatErrMono = 0f
        var maxPcmErrStereo = 0
        var maxPcmErrMono = 0

        for (channels in 1..2) {
            val input = testSignal(FRAMES, channels)
            for ((name, mask) in masks) {
                val strengths = if (mask and Stem.VOCAL.bit != 0) floatArrayOf(1f, 0.3f) else floatArrayOf(1f)
                for (strength in strengths) {
                    val baseline = runBaseline(input, channels, mask, strength, chunk = 2048)
                    for (chunk in chunks) {
                        val optimized = runOptimized(input, channels, mask, strength, chunk)
                        assertTrue("길이 불일치", baseline.size == optimized.size)
                        for (i in baseline.indices) {
                            val df = abs(optimized[i] - baseline[i])
                            val dp = abs(DspChain.clampShort(optimized[i]).toInt() - DspChain.clampShort(baseline[i]).toInt())
                            if (channels == 2) {
                                if (df > maxFloatErrStereo) maxFloatErrStereo = df
                                if (dp > maxPcmErrStereo) maxPcmErrStereo = dp
                            } else {
                                if (df > maxFloatErrMono) maxFloatErrMono = df
                                if (dp > maxPcmErrMono) maxPcmErrMono = dp
                            }
                            assertTrue(
                                "ch=$channels mask=$name str=$strength chunk=$chunk i=$i diff=$df pcmDiff=$dp",
                                df <= FLOAT_TOL && dp <= PCM_TOL,
                            )
                        }
                    }
                }
            }
        }
        assertTrue("maxFloatErrStereo=$maxFloatErrStereo", maxFloatErrStereo <= FLOAT_TOL)
        assertTrue("maxFloatErrMono=$maxFloatErrMono", maxFloatErrMono <= FLOAT_TOL)
        assertTrue("maxPcmErrStereo=$maxPcmErrStereo", maxPcmErrStereo <= PCM_TOL)
        assertTrue("maxPcmErrMono=$maxPcmErrMono", maxPcmErrMono <= PCM_TOL)
    }

    private fun runOptimized(
        input: FloatArray,
        channels: Int,
        mask: Int,
        strength: Float,
        chunk: Int,
    ): FloatArray {
        val stage = SpectralStage(sr, channels).also { it.vocalStrength = strength }
        val padded = input.copyOf(input.size + SpectralStage.LATENCY_FRAMES * channels)
        val out = FloatArray(padded.size)
        var fed = 0
        var read = 0
        val drums = mask and Stem.DRUMS.bit != 0
        val bass = mask and Stem.BASS.bit != 0
        val vocal = mask and Stem.VOCAL.bit != 0
        val guitar = mask and Stem.GUITAR.bit != 0
        while (fed < padded.size) {
            val n = minOf(chunk * channels, padded.size - fed)
            stage.feed(padded, fed, n, drums, bass, vocal, guitar)
            fed += n
            read += stage.read(out, read, out.size - read)
        }
        return out.copyOf(input.size)
    }

    private fun runBaseline(
        input: FloatArray,
        channels: Int,
        mask: Int,
        strength: Float,
        chunk: Int,
    ): FloatArray {
        val stage = BaselineSpectralStage(sr, channels).also { it.vocalStrength = strength }
        val padded = input.copyOf(input.size + SpectralStage.LATENCY_FRAMES * channels)
        val out = FloatArray(padded.size)
        var fed = 0
        var read = 0
        val drums = mask and Stem.DRUMS.bit != 0
        val bass = mask and Stem.BASS.bit != 0
        val vocal = mask and Stem.VOCAL.bit != 0
        val guitar = mask and Stem.GUITAR.bit != 0
        while (fed < padded.size) {
            val n = minOf(chunk * channels, padded.size - fed)
            stage.feed(padded, fed, n, drums, bass, vocal, guitar)
            fed += n
            read += stage.read(out, read, out.size - read)
        }
        return out.copyOf(input.size)
    }

    /** 보컬(중앙)·드럼(타격)·베이스(저역)·기타(사이드)가 모두 섞인 결정적 테스트 신호 */
    private fun testSignal(frames: Int, channels: Int): FloatArray {
        val out = FloatArray(frames * channels)
        var seed = 20261206
        for (f in 0 until frames) {
            val t = f / sr.toDouble()
            seed = seed * 1103515245 + 12345
            val noise = ((seed shr 16) and 0x7FFF) / 16384f - 1f
            val vocal = (0.22 * sin(2 * PI * 440.0 * t) + 0.10 * sin(2 * PI * 880.0 * t)).toFloat()
            val bass = (0.25 * sin(2 * PI * 65.0 * t)).toFloat()
            val tk = t % 0.4
            val kick = (0.25 * exp(-tk / 0.05) * sin(2 * PI * 55.0 * tk)).toFloat()
            val hit = if (t % 0.25 < 0.01) 0.20f * noise else 0.01f * noise
            val side = (0.15 * sin(2 * PI * 1318.0 * t) + 0.08 * sin(2 * PI * 2637.0 * t)).toFloat()
            val common = vocal + bass + kick + hit
            if (channels == 2) {
                out[f * 2] = (common + side).coerceIn(-0.95f, 0.95f)
                out[f * 2 + 1] = (common - side).coerceIn(-0.95f, 0.95f)
            } else {
                out[f] = common.coerceIn(-0.95f, 0.95f)
            }
        }
        return out
    }

    /** 최적화 전 radix-2 FFT 기준 구현 */
    private class BaselineFft(private val n: Int) {
        private val cosTable = FloatArray(n / 2) { cos(2.0 * PI * it / n).toFloat() }
        private val sinTable = FloatArray(n / 2) { sin(2.0 * PI * it / n).toFloat() }
        private val rev = IntArray(n)

        init {
            var bits = 0
            while (1 shl bits < n) bits++
            for (i in 0 until n) {
                var r = 0
                for (b in 0 until bits) if ((i and (1 shl b)) != 0) r = r or (1 shl (bits - 1 - b))
                rev[i] = r
            }
        }

        fun run(re: FloatArray, im: FloatArray, inverse: Boolean) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var size = 2
            while (size <= n) {
                val half = size / 2
                val step = n / size
                var start = 0
                while (start < n) {
                    var k = 0
                    for (off in start until start + half) {
                        val other = off + half
                        val c = cosTable[k]
                        val sn = if (inverse) sinTable[k] else -sinTable[k]
                        val tre = re[other] * c - im[other] * sn
                        val tim = re[other] * sn + im[other] * c
                        re[other] = re[off] - tre
                        im[other] = im[off] - tim
                        re[off] += tre
                        im[off] += tim
                        k += step
                    }
                    start += size
                }
                size *= 2
            }
            if (inverse) {
                val invN = 1f / n
                for (i in 0 until n) {
                    re[i] *= invN
                    im[i] *= invN
                }
            }
        }
    }

    /** 최적화 전 SpectralStage 기준 구현 (채널별 FFT 4회/홉, 삽입정렬 시간 중간값, 선형탐색 주파수 중간값) */
    private class BaselineSpectralStage(sampleRate: Int, channels: Int) {
        private val n = SpectralStage.BLOCK
        private val bins = n / 2 + 1
        private val hop = SpectralStage.HOP
        private val chCount = if (channels >= 2) 2 else 1
        private val fft = BaselineFft(n)
        private val window = FloatArray(n) { i ->
            kotlin.math.sqrt(0.5 - 0.5 * cos(2.0 * PI * i / n)).toFloat()
        }

        private val halfT = IntArray(bins)
        private val halfF = IntArray(bins)
        private val drumBeta2 = FloatArray(bins)
        private val bassBeta2 = FloatArray(bins)
        private val bassBand = FloatArray(bins)
        private val vocalBand = FloatArray(bins)
        private val guitarBand = FloatArray(bins)

        init {
            for (j in 0 until bins) {
                val log = log2(maxOf(j * sampleRate.toDouble() / n, 1e-3))
                halfT[j] = Math.rint(lerp(log, doubleArrayOf(250.0, 12.0, 500.0, 4.0))).toInt()
                halfF[j] = Math.rint(lerp(log, doubleArrayOf(150.0, 3.0, 800.0, 15.0))).toInt()
                drumBeta2[j] = lerp(log, doubleArrayOf(100.0, 1.4, 180.0, 0.8, 500.0, 0.5, 1500.0, 0.4, 3000.0, 0.5, 6000.0, 1.2)).let { (it * it).toFloat() }
                bassBeta2[j] = lerp(log, doubleArrayOf(120.0, 0.6, 250.0, 1.0)).let { (it * it).toFloat() }
                bassBand[j] = (1.0 - smoothstep(log - log2(200.0), -0.5, 0.5)).toFloat()
                vocalBand[j] = smoothstep(log - log2(250.0), -0.75, 0.75).toFloat()
                guitarBand[j] = (smoothstep(log - log2(150.0), -0.25, 0.25) *
                    (1.0 - smoothstep(log - log2(8000.0), -0.25, 0.25))).toFloat()
            }
        }

        private val pending = FloatArray(n * chCount)
        private var pendingLen = (n - hop) * chCount
        private var frames = 0
        private val magRing = Array(25) { FloatArray(bins) }
        private val specRe = Array(chCount) { Array(13) { FloatArray(bins) } }
        private val specIm = Array(chCount) { Array(13) { FloatArray(bins) } }
        private val statL = Array(14) { FloatArray(if (chCount == 2) bins else 0) }
        private val statR = Array(14) { FloatArray(if (chCount == 2) bins else 0) }
        private val statC = Array(14) { FloatArray(if (chCount == 2) bins else 0) }
        private val ola = Array(chCount) { FloatArray(n) }
        private var outBuf = FloatArray(SpectralStage.BLOCK * 4)
        private var fifoHead = 0
        private var fifoSize = 0
        private val workRe = FloatArray(n)
        private val workIm = FloatArray(n)
        private val rawL = FloatArray(bins)
        private val rawR = FloatArray(bins)
        private val rawC = FloatArray(bins)
        private val medH = FloatArray(bins)
        private val medP = FloatArray(bins)
        private val sim = FloatArray(bins)
        private val gain = FloatArray(bins)
        private val sortT = FloatArray(25)
        private val around = Array(25) { magRing[it] }
        private val sortF = FloatArray(31)
        private val ilace = FloatArray(hop * chCount)

        var vocalStrength: Float = 1f

        fun feed(input: FloatArray, offset: Int, count: Int, muteDrums: Boolean, muteBass: Boolean, muteVocal: Boolean, muteGuitar: Boolean) {
            val vocal = muteVocal && chCount == 2
            val guitar = muteGuitar && chCount == 2
            var pos = offset
            var remaining = count
            val blockSamples = n * chCount
            while (remaining > 0) {
                val take = minOf(blockSamples - pendingLen, remaining)
                System.arraycopy(input, pos, pending, pendingLen, take)
                pendingLen += take
                pos += take
                remaining -= take
                if (pendingLen == blockSamples) {
                    analyzeFrame(vocal || guitar)
                    val center = frames - 1 - 12
                    if (center >= 0) processFrame(center, muteDrums, muteBass, vocal, guitar)
                    System.arraycopy(pending, hop * chCount, pending, 0, blockSamples - hop * chCount)
                    pendingLen = blockSamples - hop * chCount
                }
            }
        }

        fun read(dest: FloatArray, destOffset: Int, count: Int): Int {
            val toRead = minOf(count, fifoSize)
            val first = minOf(toRead, outBuf.size - fifoHead)
            System.arraycopy(outBuf, fifoHead, dest, destOffset, first)
            System.arraycopy(outBuf, 0, dest, destOffset + first, toRead - first)
            fifoHead = (fifoHead + toRead) % outBuf.size
            fifoSize -= toRead
            return toRead
        }

        private fun analyzeFrame(needStats: Boolean) {
            val k = frames
            val mag = magRing[k % 25]
            for (ch in 0 until chCount) {
                for (i in 0 until n) {
                    workRe[i] = pending[i * chCount + ch] * window[i]
                    workIm[i] = 0f
                }
                fft.run(workRe, workIm, inverse = false)
                System.arraycopy(workRe, 0, specRe[ch][k % 13], 0, bins)
                System.arraycopy(workIm, 0, specIm[ch][k % 13], 0, bins)
            }
            val reL = specRe[0][k % 13]
            val imL = specIm[0][k % 13]
            if (chCount == 1) {
                for (j in 0 until bins) mag[j] = kotlin.math.sqrt(reL[j] * reL[j] + imL[j] * imL[j])
            } else {
                val reR = specRe[1][k % 13]
                val imR = specIm[1][k % 13]
                for (j in 0 until bins) {
                    val pl = reL[j] * reL[j] + imL[j] * imL[j]
                    val pr = reR[j] * reR[j] + imR[j] * imR[j]
                    rawL[j] = pl; rawR[j] = pr
                    rawC[j] = reL[j] * reR[j] + imL[j] * imR[j]
                    mag[j] = kotlin.math.sqrt(pl + pr)
                }
                if (needStats) {
                    boxFreq(rawL, statL[k % 14])
                    boxFreq(rawR, statR[k % 14])
                    boxFreq(rawC, statC[k % 14])
                }
            }
            frames = k + 1
        }

        private fun boxFreq(src: FloatArray, dst: FloatArray) {
            for (j in 0 until bins) {
                var sum = 0f
                for (i in maxOf(0, j - 2)..minOf(bins - 1, j + 2)) sum += src[i]
                dst[j] = sum
            }
        }

        private fun processFrame(c: Int, drums: Boolean, bass: Boolean, vocal: Boolean, guitar: Boolean) {
            val hp = drums || bass || guitar
            if (hp) {
                for (d in -12..12) around[d + 12] = magRing[(c + d + 25) % 25]
                for (j in 0 until bins) {
                    val h = halfT[j]
                    var cnt = 0
                    for (d in -h..h) {
                        val v = around[d + 12][j]
                        var b = cnt - 1
                        while (b >= 0 && sortT[b] > v) { sortT[b + 1] = sortT[b]; b-- }
                        sortT[b + 1] = v
                        cnt++
                    }
                    medH[j] = sortT[h]
                }
                val mag = magRing[c % 25]
                var lo = 0; var hi = -1; var cnt = 0
                for (j in 0 until bins) {
                    val h = halfF[j]
                    val wantHi = minOf(bins - 1, j + h)
                    val wantLo = maxOf(0, j - h)
                    while (lo < wantLo) {
                        val v = mag[lo++]
                        var b = 0
                        while (b < cnt - 1 && sortF[b] != v) b++
                        System.arraycopy(sortF, b + 1, sortF, b, cnt - b - 1)
                        cnt--
                    }
                    while (hi < wantHi) {
                        val v = mag[++hi]
                        var b = cnt - 1
                        while (b >= 0 && sortF[b] > v) { sortF[b + 1] = sortF[b]; b-- }
                        sortF[b + 1] = v
                        cnt++
                    }
                    medP[j] = sortF[cnt / 2]
                }
            }
            if (vocal || guitar) {
                val a = (c - 1 + 14) % 14; val b = c % 14; val d = (c + 1) % 14
                for (j in 0 until bins) {
                    val cross = statC[a][j] + statC[b][j] + statC[d][j]
                    val power = statL[a][j] + statL[b][j] + statL[d][j] + statR[a][j] + statR[b][j] + statR[d][j]
                    sim[j] = 2f * cross / (power + 1e-20f)
                }
            }
            val s = vocalStrength.coerceIn(0f, 1f)
            val thr = (0.6 + (-0.4 - 0.6) * s).toFloat()
            val depthDb = 12.0 + (40.0 - 12.0) * s
            val maxSuppress = (1.0 - Math.pow(10.0, -depthDb / 20.0)).toFloat()
            for (j in 0 until bins) {
                var g = 1f
                if (hp) {
                    val h2 = medH[j] * medH[j]
                    val p2 = medP[j] * medP[j]
                    if (drums) g *= (h2 + 1e-20f) / (h2 + drumBeta2[j] * p2 + 1e-20f)
                    if (bass) g *= 1f - bassBand[j] * h2 / (h2 + bassBeta2[j] * p2 + 1e-20f)
                    if (guitar) {
                        val u = ((sim[j] - 0.75f) / (0.98f - 0.75f)).coerceIn(0f, 1f)
                        val side = 1f - u * u * (3f - 2f * u)
                        g *= 1f - side * (h2 / (h2 + 0.36f * p2 + 1e-20f)) * guitarBand[j]
                    }
                }
                if (vocal) {
                    val t = ((sim[j] - thr) / (1f - thr)).coerceIn(0f, 1f)
                    g *= 1f - maxSuppress * t * t * vocalBand[j]
                }
                gain[j] = g
            }
            val half = n / 2
            for (ch in 0 until chCount) {
                val re = specRe[ch][c % 13]; val im = specIm[ch][c % 13]
                for (j in 0..half) { workRe[j] = re[j] * gain[j]; workIm[j] = im[j] * gain[j] }
                for (j in 1 until half) { workRe[n - j] = workRe[j]; workIm[n - j] = -workIm[j] }
                fft.run(workRe, workIm, inverse = true)
                val acc = ola[ch]
                for (i in 0 until n) acc[i] += workRe[i] * window[i]
            }
            if (c >= 3) {
                for (ch in 0 until chCount) {
                    val acc = ola[ch]
                    for (i in 0 until hop) ilace[i * chCount + ch] = acc[i] * 0.5f
                }
                appendOut(ilace, hop * chCount)
            }
            for (ch in 0 until chCount) {
                val acc = ola[ch]
                System.arraycopy(acc, hop, acc, 0, n - hop)
                java.util.Arrays.fill(acc, n - hop, n, 0f)
            }
        }

        private fun appendOut(src: FloatArray, count: Int) {
            if (fifoSize + count > outBuf.size) {
                var size = outBuf.size
                while (size < fifoSize + count) size *= 2
                val bigger = FloatArray(size)
                val first = minOf(fifoSize, outBuf.size - fifoHead)
                System.arraycopy(outBuf, fifoHead, bigger, 0, first)
                System.arraycopy(outBuf, 0, bigger, first, fifoSize - first)
                outBuf = bigger
                fifoHead = 0
            }
            val tail = (fifoHead + fifoSize) % outBuf.size
            val first = minOf(count, outBuf.size - tail)
            System.arraycopy(src, 0, outBuf, tail, first)
            System.arraycopy(src, first, outBuf, 0, count - first)
            fifoSize += count
        }

        private fun log2(x: Double) = kotlin.math.ln(x) / kotlin.math.ln(2.0)
        private fun smoothstep(x: Double, lo: Double, hi: Double): Double {
            val t = ((x - lo) / (hi - lo)).coerceIn(0.0, 1.0)
            return t * t * (3.0 - 2.0 * t)
        }
        private fun lerp(log: Double, points: DoubleArray): Double {
            if (log <= log2(points[0])) return points[1]
            var i = 2
            while (i < points.size) {
                val x1 = log2(points[i])
                if (log <= x1) {
                    val x0 = log2(points[i - 2])
                    return points[i - 1] + (points[i + 1] - points[i - 1]) * (log - x0) / (x1 - x0)
                }
                i += 2
            }
            return points[points.size - 1]
        }
    }

    private companion object {
        const val FRAMES = 32_768
        // 허용 오차: float 1e-6f, PCM16 ±1 LSB
        // 실측 최대 오차(스테레오·모노, 4종·전체 마스크, 강도 1.0/0.3, 청크 137/1024/2048/4096):
        //   스테레오 float 1.79e-7f (PCM16 1 LSB), 모노 float 1.79e-7f (PCM16 1 LSB)
        const val FLOAT_TOL = 1e-6f
        const val PCM_TOL = 1
    }
}
