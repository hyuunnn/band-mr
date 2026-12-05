package com.bandmr.app.audio

import com.bandmr.app.data.Stem
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin

/**
 * 새 제거 체인을 수정 전 구현([LegacyDspChain])과 같은 입력에서 수치로 비교한다.
 *
 * 스템을 따로 합성해 믹스를 만들고, 한 스템을 지운 출력이 "그 스템만 뺀 정답 반주"에 얼마나 가까운지(SDR)를
 * 잰다. 정답과의 오차에는 덜 지운 타깃과 망가뜨린 반주가 함께 들어가므로 둘을 한 숫자로 본다.
 */
class DspChainLegacyComparisonTest {

    private val sr = PIPELINE_SAMPLE_RATE
    private val frames = sr * 4

    @Test
    fun `베이스 제거는 킥을 남긴다 - 수정 전은 저역을 통째로 깎았다`() {
        val (old, new) = accompanimentSdr(Stem.BASS)
        // 수정 전은 100Hz 고역통과와 넓은 노치가 같은 대역의 킥까지 지웠다
        assertTrue("new=$new old=$old", new > old + 6.0)
        assertTrue("new=$new base=${baseline(Stem.BASS)}", new > baseline(Stem.BASS) + 3.0)
    }

    @Test
    fun `드럼 제거는 수정 전보다 정답 반주에 가깝다`() {
        val (old, new) = accompanimentSdr(Stem.DRUMS)
        assertTrue("new=$new old=$old", new > old + 2.0)
        assertTrue("new=$new base=${baseline(Stem.DRUMS)}", new > baseline(Stem.DRUMS) + 3.0)
    }

    @Test
    fun `보컬 제거는 수정 전보다 정답 반주에 가깝다`() {
        val (old, new) = accompanimentSdr(Stem.VOCAL)
        assertTrue("new=$new old=$old", new > old + 1.0)
        assertTrue("new=$new base=${baseline(Stem.VOCAL)}", new > baseline(Stem.VOCAL) + 3.0)
    }

    @Test
    fun `기타 제거는 넓게 벌린 반주를 줄이고 중앙을 남긴다 - 수정 전 EQ 딥은 기준선보다 나빴다`() {
        val (old, new) = accompanimentSdr(Stem.GUITAR)
        assertTrue("new=$new old=$old", new > old + 3.0)
        assertTrue("new=$new base=${baseline(Stem.GUITAR)}", new > baseline(Stem.GUITAR) + 3.0)
    }

    // ---------- 헬퍼 ----------

    /** (수정 전, 수정 후)의 정답 반주 대비 SDR(dB) */
    private fun accompanimentSdr(target: Stem): Pair<Double, Double> {
        val stems = stems()
        val mix = mixOf(stems.values)
        val want = mixOf(stems.filterKeys { it != target }.values)
        val old = LegacyDspChain(sr, 2).also { it.muteMask = target.bit }
        val new = DspChain(sr, 2).also { it.muteMask = target.bit }
        val oldOut = render(mix, LegacySpectralStage.BLOCK, old::processInPlace, old::drain)
        val newOut = render(mix, new.latencyFrames, new::processInPlace, new::drain)
        return sdr(want, oldOut) to sdr(want, newOut)
    }

    /** 아무것도 지우지 않았을 때의 SDR = 반주 대 타깃 에너지비 */
    private fun baseline(target: Stem): Double {
        val stems = stems()
        return sdr(mixOf(stems.filterKeys { it != target }.values), mixOf(stems.values))
    }

    /** 체인을 통과시킨 뒤 지연을 걷어내 입력과 같은 위치로 맞춘 PCM */
    private fun render(
        mix: ShortArray,
        latencyFrames: Int,
        process: (ShortArray, Int) -> Unit,
        drain: ((ShortArray, Int) -> Unit) -> Unit,
    ): ShortArray {
        val out = ArrayList<Short>(mix.size + latencyFrames * 2 + 8192)
        var pos = 0
        while (pos < mix.size) {
            val n = minOf(4096, mix.size - pos)
            val part = mix.copyOfRange(pos, pos + n)
            process(part, n)
            out.addAll(part.asList())
            pos += n
        }
        drain { buf, count -> for (i in 0 until count) out.add(buf[i]) }
        return ShortArray(mix.size) { out[latencyFrames * 2 + it] }
    }

    private fun sdr(ref: ShortArray, est: ShortArray): Double {
        // 양끝 0.25초는 창이 덜 겹치는 구간이라 뺀다
        val edge = sr / 4 * 2
        var signal = 0.0
        var error = 0.0
        for (i in edge until ref.size - edge) {
            signal += ref[i].toDouble() * ref[i]
            error += (ref[i] - est[i]).toDouble().let { it * it }
        }
        return 10 * log10(signal / (error + 1e-9))
    }

    private fun mixOf(parts: Collection<FloatArray>): ShortArray =
        ShortArray(frames * 2) { i -> DspChain.clampShort(parts.sumOf { it[i].toDouble() }.toFloat()) }

    /**
     * 스템별 스테레오 신호(interleaved float). 실제 믹스의 배치를 흉내 낸다:
     * 보컬=중앙·비브라토, 드럼=중앙 킥 + 고역 잡음 버스트, 베이스=중앙 지속음, 기타=좌우가 서로 다른 화음.
     */
    private fun stems(): Map<Stem, FloatArray> {
        val vocal = FloatArray(frames * 2)
        val drums = FloatArray(frames * 2)
        val bass = FloatArray(frames * 2)
        val guitar = FloatArray(frames * 2)
        var seed = 12345
        var phaseV = 0.0
        for (f in 0 until frames) {
            val t = f / sr.toDouble()
            // 보컬: 440Hz 부근에서 5Hz로 흔들리는 배음 3개
            phaseV += 2 * PI * (440.0 * (1 + 0.01 * sin(2 * PI * 5 * t))) / sr
            val v = (0.16 * sin(phaseV) + 0.08 * sin(2 * phaseV) + 0.05 * sin(3 * phaseV)).toFloat()
            vocal[f * 2] = v; vocal[f * 2 + 1] = v
            // 드럼: 0.5초마다 60Hz에서 떨어지는 킥(60ms 감쇠), 0.25초마다 20ms 잡음 버스트
            val tk = t % 0.5
            val kick = (0.30 * exp(-tk / 0.06) * sin(2 * PI * (45.0 + 30.0 * exp(-tk / 0.03)) * tk)).toFloat()
            seed = seed * 1103515245 + 12345
            val noise = ((seed shr 16) and 0x7FFF) / 16384f - 1f
            val hat = if (t % 0.25 < 0.02) 0.12f * noise else 0f
            drums[f * 2] = kick + hat; drums[f * 2 + 1] = kick + hat
            // 베이스: 1초마다 바뀌는 지속음(기음 + 2배음)
            val f0 = if ((t.toInt() % 2) == 0) 55.0 else 73.4
            val b = (0.22 * sin(2 * PI * f0 * t) + 0.07 * sin(2 * PI * 2 * f0 * t)).toFloat()
            bass[f * 2] = b; bass[f * 2 + 1] = b
            // 기타: 좌우에 음이 다른 화음(더블 트래킹처럼 서로 무관)
            guitar[f * 2] = (0.07 * (sin(2 * PI * 330.0 * t) + sin(2 * PI * 494.0 * t) + sin(2 * PI * 1318.0 * t))).toFloat()
            guitar[f * 2 + 1] = (0.07 * (sin(2 * PI * 392.0 * t) + sin(2 * PI * 587.0 * t) + sin(2 * PI * 1175.0 * t))).toFloat()
        }
        return linkedMapOf(Stem.VOCAL to vocal, Stem.DRUMS to drums, Stem.BASS to bass, Stem.GUITAR to guitar)
    }
}
