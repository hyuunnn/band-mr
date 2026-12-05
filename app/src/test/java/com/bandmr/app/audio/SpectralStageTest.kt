package com.bandmr.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class SpectralStageTest {

    private val sr = 44100
    private val frames = sr * 2

    // ---------- 스트림 계약 ----------

    @Test
    fun `뮤트가 없으면 원 신호를 같은 위치에 재구성한다`() {
        val input = noise(20_000, Random(7))
        val out = run(input)
        for (i in input.indices) assertEquals("i=$i", input[i], out[i], 1e-4f)
    }

    @Test
    fun `넣은 양에서 고정 지연을 뺀 만큼은 항상 꺼낼 수 있다`() {
        val st = SpectralStage(sr)
        val input = noise(40_000, Random(3))
        val buf = FloatArray(input.size)
        var fed = 0
        var read = 0
        var chunk = 0
        val sizes = intArrayOf(1, 137, 511, 1024, 333, 4096, 2048, 700)
        while (fed < input.size) {
            val n = minOf(sizes[chunk++ % sizes.size] * 2, input.size - fed)
            st.feed(input, fed, n, muteDrums = true, muteBass = true, muteVocal = true, muteGuitar = true)
            fed += n
            read += st.read(buf, read, buf.size - read)
            assertTrue("fed=$fed read=$read", read >= fed - SpectralStage.LATENCY_FRAMES * 2)
            assertTrue("fed=$fed read=$read", read <= fed)
        }
    }

    @Test
    fun `출력은 넣는 크기와 무관하다`() {
        val input = mixture(frames)
        val whole = run(input, drums = true, bass = true, vocal = true, guitar = true)
        val pieces = run(input, drums = true, bass = true, vocal = true, guitar = true, chunk = 333)
        assertArrayEquals(whole, pieces, 0f)
    }

    @Test
    fun `리셋 뒤 출력은 새 인스턴스와 같다`() {
        val input = mixture(frames)
        val fresh = run(input, drums = true, bass = true, vocal = true, guitar = true)
        val reused = SpectralStage(sr)
        run(noise(30_000, Random(5)), drums = true, bass = true, vocal = true, guitar = true, stage = reused)
        reused.reset()
        assertEquals(0, reused.read(FloatArray(64), 0, 64))
        assertArrayEquals(fresh, run(input, drums = true, bass = true, vocal = true, guitar = true, stage = reused), 0f)
    }

    @Test
    fun `모노는 좌우 단서가 없어 보컬과 기타 뮤트를 무시한다`() {
        val input = FloatArray(20_000) { (0.4 * sin(2 * PI * 1000.0 * it / sr)).toFloat() }
        val out = run(input, vocal = true, guitar = true, channels = 1)
        for (i in input.indices) assertEquals("i=$i", input[i], out[i], 1e-4f)
    }

    // ---------- 보컬(중앙) 마스킹 ----------

    @Test
    fun `보컬 - 중앙 패닝 성분은 크게 감쇠`() {
        val c = sine(1000.0, 0.5)
        val ratio = energyRatio(stereo(c, c), vocal = true)
        assertTrue("center energy ratio=$ratio", ratio < 0.001) // -30dB 이상
    }

    @Test
    fun `보컬 - 편측 패닝 성분은 대부분 보존`() {
        val ratio = energyRatio(stereo(sine(1000.0, 0.5)) { 0f }, vocal = true)
        // 최대 강도에서는 한쪽으로 치우친 성분도 약 0.7dB 깎인다
        assertTrue("side energy ratio=$ratio", ratio > 0.8)
    }

    @Test
    fun `보컬 - 역위상 성분은 보존`() {
        val v = sine(1000.0, 0.5)
        val ratio = energyRatio(stereo(v) { f -> -v(f) }, vocal = true)
        assertTrue("anti-phase energy ratio=$ratio", ratio > 0.98)
    }

    @Test
    fun `보컬 - 강도가 낮으면 감쇠도 약해진다`() {
        val c = sine(1000.0, 0.5)
        val weak = energyRatio(stereo(c, c), vocal = true, strength = 0f)
        val strong = energyRatio(stereo(c, c), vocal = true, strength = 1f)
        // 강도 0은 -12dB급(들리는 수준), 강도 1은 -40dB급(사실상 제거) → 뚜렷한 차이
        assertTrue("weak=$weak strong=$strong", weak > strong * 50)
        assertTrue("weak=$weak", weak in 0.02..0.2)
    }

    @Test
    fun `보컬 - 저역 중앙 성분은 보존`() {
        val kick = sine(80.0, 0.5) // 150Hz 미만 → 보존 대상
        val ratio = energyRatio(stereo(kick, kick), vocal = true)
        assertTrue("low-freq center energy ratio=$ratio", ratio > 0.98)
    }

    // ---------- 드럼(타악) ----------

    @Test
    fun `드럼 - 짧은 타격은 지우고 지속음은 남긴다`() {
        val tone = sine(1000.0, 0.3)
        val clicks = clicks(period = 0.25, length = 0.004, amp = 0.6f)
        assertTrue(energyRatio(stereo(tone, tone), drums = true) > 0.95)
        assertTrue(energyRatio(stereo(clicks, clicks), drums = true) < 0.05)
        // 섞여 있어도 지속음에 가까운 출력이 나온다
        val mixed = stereo({ f -> tone(f) + clicks(f) }, { f -> tone(f) + clicks(f) })
        val out = run(mixed, drums = true)
        assertTrue(sdr(stereo(tone, tone), out) > 12.0)
    }

    @Test
    fun `드럼 - 모노에서도 동작한다`() {
        val clicks = clicks(period = 0.25, length = 0.004, amp = 0.6f)
        val input = FloatArray(frames) { clicks(it) }
        assertTrue(energyRatio(input, drums = true, channels = 1) < 0.05)
    }

    // ---------- 베이스(저역 지속음) ----------

    @Test
    fun `베이스 - 저역 지속음은 지우고 같은 대역의 킥은 남긴다`() {
        val bass = sine(60.0, 0.4)
        val kick = kicks()
        assertTrue(energyRatio(stereo(bass, bass), bass = true) < 0.05)
        assertTrue(energyRatio(stereo(kick, kick), bass = true) > 0.6)
    }

    @Test
    fun `베이스 - 중역은 건드리지 않는다`() {
        val tone = sine(1000.0, 0.4)
        assertTrue(energyRatio(stereo(tone, tone), bass = true) > 0.98)
    }

    // ---------- 기타(사이드 지속음) ----------

    @Test
    fun `기타 - 한쪽에 놓인 지속음은 지우고 중앙 지속음은 남긴다`() {
        val tone = sine(1000.0, 0.4)
        assertTrue(energyRatio(stereo(tone) { 0f }, guitar = true) < 0.1)
        assertTrue(energyRatio(stereo(tone, tone), guitar = true) > 0.98)
    }

    @Test
    fun `기타 - 한쪽에 놓인 타격음은 남긴다`() {
        val clicks = clicks(period = 0.25, length = 0.004, amp = 0.6f)
        assertTrue(energyRatio(stereo(clicks) { 0f }, guitar = true) > 0.8)
    }

    @Test
    fun `출력에 NaN이 섞이지 않는다 - 무음 포함`() {
        val input = FloatArray(frames * 2)
        noise(4096, Random(11)).copyInto(input, 30_000)
        run(input, drums = true, bass = true, vocal = true, guitar = true).forEach { assertTrue(it.isFinite()) }
    }

    // ---------- 헬퍼 ----------

    /** 입력과 같은 위치로 정렬된 출력(같은 길이). 지연분은 무음을 넣어 밀어낸다 */
    private fun run(
        input: FloatArray,
        drums: Boolean = false,
        bass: Boolean = false,
        vocal: Boolean = false,
        guitar: Boolean = false,
        strength: Float = 1f,
        channels: Int = 2,
        chunk: Int = 4096,
        stage: SpectralStage = SpectralStage(sr, channels),
    ): FloatArray {
        stage.vocalStrength = strength
        val padded = input.copyOf(input.size + SpectralStage.LATENCY_FRAMES * channels)
        val out = FloatArray(padded.size)
        var fed = 0
        var read = 0
        while (fed < padded.size) {
            val n = minOf(chunk * channels, padded.size - fed)
            stage.feed(padded, fed, n, drums, bass, vocal, guitar)
            fed += n
            read += stage.read(out, read, out.size - read)
        }
        assertTrue("read=$read", read >= input.size)
        return out.copyOf(input.size)
    }

    /** 처리 후/전 에너지 비 (양끝 0.25초 제외) */
    private fun energyRatio(
        input: FloatArray,
        drums: Boolean = false,
        bass: Boolean = false,
        vocal: Boolean = false,
        guitar: Boolean = false,
        strength: Float = 1f,
        channels: Int = 2,
    ): Double {
        val out = run(input, drums, bass, vocal, guitar, strength, channels)
        val edge = sr / 4 * channels
        var inE = 0.0
        var outE = 0.0
        for (i in edge until input.size - edge) {
            inE += input[i].toDouble() * input[i]
            outE += out[i].toDouble() * out[i]
        }
        return outE / inE
    }

    private fun sdr(ref: FloatArray, est: FloatArray): Double {
        val edge = sr / 4 * 2
        var signal = 0.0
        var error = 0.0
        for (i in edge until ref.size - edge) {
            signal += ref[i].toDouble() * ref[i]
            error += (ref[i] - est[i]).toDouble().let { it * it }
        }
        return 10 * kotlin.math.log10(signal / (error + 1e-12))
    }

    private fun stereo(left: (Int) -> Float, right: (Int) -> Float): FloatArray =
        FloatArray(frames * 2) { if (it % 2 == 0) left(it / 2) else right(it / 2) }

    private fun sine(hz: Double, amp: Double): (Int) -> Float =
        { f -> (sin(2.0 * PI * hz * f / sr) * amp).toFloat() }

    /** [period]초마다 [length]초 길이의 잡음 버스트 */
    private fun clicks(period: Double, length: Double, amp: Float): (Int) -> Float {
        val rnd = Random(21)
        val burst = FloatArray((length * sr).toInt()) { rnd.nextFloat() * 2f - 1f }
        val step = (period * sr).toInt()
        return { f -> (f % step).let { if (it < burst.size) amp * burst[it] else 0f } }
    }

    /** 0.5초마다 60Hz에서 떨어지는 킥(60ms 감쇠) */
    private fun kicks(): (Int) -> Float = { f ->
        val t = (f % (sr / 2)) / sr.toDouble()
        (0.5 * exp(-t / 0.06) * sin(2 * PI * (45.0 + 30.0 * exp(-t / 0.03)) * t)).toFloat()
    }

    private fun noise(framesCount: Int, rnd: Random): FloatArray =
        FloatArray(framesCount * 2) { rnd.nextFloat() * 2f - 1f }

    /** 중앙 지속음 + 저역 + 사이드 + 타격이 섞인 신호: 네 경로가 모두 일하게 한다 */
    private fun mixture(framesCount: Int): FloatArray {
        val center = sine(440.0, 0.25)
        val low = sine(60.0, 0.25)
        val side = sine(1500.0, 0.15)
        val hit = clicks(period = 0.3, length = 0.004, amp = 0.4f)
        return FloatArray(framesCount * 2) {
            val f = it / 2
            center(f) + low(f) + hit(f) + if (it % 2 == 0) side(f) else -side(f)
        }
    }
}
