package com.bandmr.app.audio

import com.bandmr.app.data.Stem

/**
 * MR 제거 DSP 체인 (실시간·오프라인 공용). 제거는 전부 스펙트럼 단계([SpectralStage])에서 한다:
 * 보컬=중앙 성분 마스킹 / 드럼=HPSS 타악 억제 / 베이스=저역의 지속 성분 억제 / 기타=사이드의 지속 성분 억제.
 *
 * 스펙트럼 단계는 앞뒤 프레임을 함께 보므로 출력이 입력보다 [latencyFrames]만큼 늦다(약 0.37초).
 * [processInPlace]는 그 지연을 리셋 직후의 고정 길이 무음으로 내보낸다. 재생([SourceWavPlayer])은
 * 그만큼 앞서 읽어 위치를 맞추고, 내보내기는 앞의 무음을 버리고 [drain]으로 꼬리를 받는다.
 */
class DspChain(sampleRate: Int, private val channels: Int) {

    /**
     * 제거할 스템 비트마스크. 변경 시 [reset]으로 상태를 비운다.
     *
     * **새로 만든 체인에만 설정할 것 — 재생 중인 체인에 대입하지 말 것.** [reset]은 오디오
     * 스레드 전용인데(아래 KDoc) 이 setter는 어느 스레드에서나 불릴 수 있다. 살아 있는 체인에
     * UI 스레드가 대입하면 [SpectralStage]의 FIFO 인덱스가 오디오 스레드와 겹쳐 깨진다
     * (`fifoSize` 음수 → AIOOBE). 그래서 [SourceWavPlayer]는 마스크가 바뀔 때 체인 객체를
     * 교체한다 — 시크는 제자리 리셋으로 바꿨지만 여기는 의도적으로 교체를 유지한 것이다.
     */
    @Volatile
    var muteMask: Int = 0
        set(value) {
            if (field != value) {
                field = value
                reset()
            }
        }

    private val spectral = SpectralStage(sampleRate, channels)

    /** 보컬 제거 강도 0..1 (재생 중 변경 안전) */
    var vocalStrength: Float
        get() = spectral.vocalStrength
        set(value) { spectral.vocalStrength = value }

    /**
     * 현재 마스크에서 출력이 입력보다 늦는 프레임 수. AI 전용 스템만 켜졌거나 모노에서 보컬·기타만
     * 켠 경우처럼 할 일이 없으면 0이고, 그때 [processInPlace]는 입력을 건드리지 않는다.
     */
    val latencyFrames: Int get() = if (spectralOn(muteMask)) SpectralStage.LATENCY_FRAMES else 0

    /**
     * 곡 중간에서 시작할 때 원하는 지점보다 앞서 넣어야 하는 프레임 수. 이만큼 앞의 [SpectralStage.HOP]
     * 배수 지점부터 넣으면 그 지점의 출력이 곡 처음부터 이어 처리한 것과 같다.
     */
    val prerollFrames: Int get() = if (spectralOn(muteMask)) SpectralStage.PREROLL_FRAMES else 0

    private var floatIn = FloatArray(BUF)
    private var floatOut = FloatArray(BUF)
    private var latencySamples = 0

    /**
     * FIFO·히스토리 상태를 전부 비운다. 리셋 후 출력은 새로 만든 체인과 바이트 단위로 같다
     * (DspChainResetTest가 보증) — 시크마다 체인을 재할당하지 않기 위한 계약이다.
     * 오디오 스레드에서만 호출할 것(SpectralStage는 스레드 안전하지 않음).
     */
    fun reset() {
        spectral.reset()
        // 지연은 리셋 직후의 고정 길이 무음으로 둔다.
        // 청크 끝을 무음으로 채우면 호출 크기마다 소리가 끊기는 위치가 달라진다.
        latencySamples = latencyFrames * channels
    }

    /** interleaved shorts [n]개를 제자리 처리 */
    fun processInPlace(data: ShortArray, n: Int) {
        val mask = muteMask
        if (n == 0 || !spectralOn(mask)) return
        ensureBuffers(n)

        for (i in 0 until n) floatIn[i] = data[i] / 32768f
        spectral.feed(floatIn, 0, n, drumsOn(mask), bassOn(mask), vocalOn(mask), guitarOn(mask))

        val silent = minOf(n, latencySamples)
        java.util.Arrays.fill(floatOut, 0, silent, 0f)
        latencySamples -= silent
        var got = silent + spectral.read(floatOut, silent, n - silent)
        while (got < n) floatOut[got++] = 0f

        for (i in 0 until n) data[i] = clampShort(floatOut[i])
    }

    /**
     * 오프라인 렌더링 종료 시 호출. 스펙트럼 파이프라인에 남은 지연분([latencyFrames])을
     * 무음 입력으로 밀어내며 결과를 [sink]로 방출한다.
     */
    fun drain(sink: (ShortArray, Int) -> Unit) {
        var left = latencyFrames * channels
        if (left == 0) return
        val buf = ShortArray(minOf(left, BUF))
        while (left > 0) {
            val n = minOf(left, buf.size)
            java.util.Arrays.fill(buf, 0, n, 0)
            processInPlace(buf, n)
            sink(buf, n)
            left -= n
        }
    }

    private fun spectralOn(mask: Int) = drumsOn(mask) || bassOn(mask) || vocalOn(mask) || guitarOn(mask)

    private fun drumsOn(mask: Int) = mask and Stem.DRUMS.bit != 0
    private fun bassOn(mask: Int) = mask and Stem.BASS.bit != 0

    /** 모노 소스는 패닝 정보가 없어 중앙·사이드를 가를 수 없다 → 스펙트럼 경로에 태우지 않는다 */
    private fun vocalOn(mask: Int) = mask and Stem.VOCAL.bit != 0 && channels >= 2
    private fun guitarOn(mask: Int) = mask and Stem.GUITAR.bit != 0 && channels >= 2

    private fun ensureBuffers(n: Int) {
        if (floatIn.size < n) {
            floatIn = FloatArray(maxOf(n, floatIn.size * 2))
            floatOut = FloatArray(floatIn.size)
        } else if (floatOut.size < n) {
            floatOut = FloatArray(n)
        }
    }

    companion object {
        fun clampShort(v: Float): Short =
            (v.coerceIn(-1f, 0.9999f) * 32767f).toInt().toShort()

        private const val BUF = 4096
    }
}
