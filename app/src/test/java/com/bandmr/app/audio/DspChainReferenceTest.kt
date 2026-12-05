package com.bandmr.app.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

/**
 * 체인 출력을 numpy 기준 구현(`tools/ai_off_dsp_reference.py`)이 같은 입력에서 낸 값과 비교한다.
 *
 * 입력은 정수 연산만으로 만들어 두 언어에서 비트가 같다. 출력은 10000프레임 구간 6개의 좌우 RMS(PCM16 단위)로
 * 요약한다 — 테이블 값이나 마스크 식이 하나라도 달라지면 어느 구간이든 이 허용 오차를 벗어난다.
 * 알고리즘을 의도적으로 바꿨다면 `python3 tools/ai_off_dsp_reference.py fingerprint`로 값을 다시 만든다.
 */
class DspChainReferenceTest {

    private class Case(val name: String, val mask: Int, val strength: Float, val rms: DoubleArray)

    private val cases = listOf(
        Case("VOCAL", 1, 1.0f, doubleArrayOf(3726.99, 3719.77, 3709.00, 3716.40, 3710.02, 3699.40, 3714.99, 3720.60, 3738.71, 3730.97, 3725.22, 3720.36)),
        Case("VOCAL_SOFT", 1, 0.3f, doubleArrayOf(3732.29, 3725.01, 3713.07, 3720.42, 3714.36, 3703.58, 3719.12, 3724.60, 3742.94, 3735.23, 3729.59, 3724.88)),
        Case("DRUMS", 2, 1.0f, doubleArrayOf(4005.43, 4002.90, 4090.75, 4096.15, 4092.46, 4082.65, 4094.25, 4097.03, 4118.43, 4112.31, 3999.70, 3998.79)),
        Case("BASS", 4, 1.0f, doubleArrayOf(2356.48, 2355.22, 2332.76, 2333.74, 2335.88, 2326.12, 2331.11, 2327.96, 2333.06, 2329.91, 2356.48, 2353.41)),
        Case("GUITAR", 8, 1.0f, doubleArrayOf(3833.69, 3830.58, 3812.53, 3816.80, 3811.41, 3805.47, 3815.58, 3819.53, 3838.29, 3837.12, 3826.77, 3823.59)),
        Case("ALL", 15, 1.0f, doubleArrayOf(132.11, 132.36, 126.62, 127.45, 126.67, 126.20, 126.06, 128.48, 126.96, 128.86, 133.41, 135.71)),
    )

    @Test
    fun `체인 출력은 기준 구현의 구간별 RMS와 일치한다`() {
        val input = testSignal()
        for (case in cases) {
            val chain = DspChain(PIPELINE_SAMPLE_RATE, 2).also {
                it.muteMask = case.mask
                it.vocalStrength = case.strength
            }
            val out = ArrayList<Short>(input.size + chain.latencyFrames * 2)
            var pos = 0
            while (pos < input.size) {
                val n = minOf(4096, input.size - pos)
                val part = input.copyOfRange(pos, pos + n)
                chain.processInPlace(part, n)
                out.addAll(part.asList())
                pos += n
            }
            chain.drain { buf, count -> for (i in 0 until count) out.add(buf[i]) }
            val skip = chain.latencyFrames * 2
            for (segment in 0 until SEGMENTS) {
                for (ch in 0..1) {
                    var sum = 0.0
                    for (f in 0 until SEGMENT_FRAMES) {
                        val v = out[skip + (segment * SEGMENT_FRAMES + f) * 2 + ch].toDouble()
                        sum += v * v
                    }
                    assertEquals(
                        "${case.name} segment=$segment ch=$ch",
                        case.rms[segment * 2 + ch], sqrt(sum / SEGMENT_FRAMES), 0.25,
                    )
                }
            }
        }
    }

    /** 기준 구현의 `test_signal()`과 같은 정수식: 중앙 삼각파 + 저역 + 좌우 역위상 사이드 + 0.25초마다 잡음 버스트 */
    private fun testSignal(): ShortArray {
        val out = ShortArray(FRAMES * 2)
        var seed = 20261206
        for (f in 0 until FRAMES) {
            seed = seed * 1103515245 + 12345
            val noise = ((seed shr 16) and 0x7FFF) - 16384
            val hit = if (f % 11025 < 96) noise shr 2 else 0
            val common = tri(f, 100) * 60 + tri(f, 735) * 16 + hit
            val side = tri(f, 29) * 180
            out[f * 2] = (common + side).toShort()
            out[f * 2 + 1] = (common - side).toShort()
        }
        return out
    }

    private fun tri(f: Int, period: Int): Int {
        val p = f % period
        val half = period / 2
        return if (p < half) p * 2 - half else (period - p) * 2 - half
    }

    private companion object {
        const val FRAMES = 60_000
        const val SEGMENTS = 6
        const val SEGMENT_FRAMES = FRAMES / SEGMENTS
    }
}
