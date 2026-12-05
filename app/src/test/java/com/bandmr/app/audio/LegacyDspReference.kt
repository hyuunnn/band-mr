package com.bandmr.app.audio

import com.bandmr.app.data.Stem

/**
 * AI OFF 제거 체인을 바꾸기 전의 **참조 구현**(커밋 ca6540b의 SpectralStage·DspChain 그대로).
 * 프로덕션은 [SpectralStage]·[DspChain]으로 바뀌었고, 이 구현은 "새 체인이 같은 입력에서 타깃을 더 지우고
 * 나머지를 덜 망가뜨린다"를 수치로 고정하는 비교 대상으로만 남긴다([DspChainLegacyComparisonTest]).
 * 여기 코드는 절대 프로덕션에서 쓰지 않는다.
 *
 * 수정 전 체인은 스펙트럼 단계 뒤에 베이스용 100Hz 고역통과 2단과 기타용 중역 딥 2단을 시간 영역에서 건다.
 */
internal class LegacyDspChain(private val sampleRate: Int, private val channels: Int) {

    /**
     * 제거할 스템 비트마스크. 변경 시 [reset]으로 상태를 비운다.
     *
     * **새로 만든 체인에만 설정할 것 — 재생 중인 체인에 대입하지 말 것.** [reset]은 오디오
     * 스레드 전용인데(아래 KDoc) 이 setter는 어느 스레드에서나 불릴 수 있다. 살아 있는 체인에
     * UI 스레드가 대입하면 [LegacySpectralStage]의 FIFO 인덱스가 오디오 스레드와 겹쳐 깨진다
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

    private val spectral = LegacySpectralStage(sampleRate, channels)

    /** 보컬 제거 강도 0..1 (재생 중 변경 안전) */
    var vocalStrength: Float
        get() = spectral.vocalStrength
        set(value) { spectral.vocalStrength = value }

    // 베이스 보조 하이패스 2단
    private val hpL = arrayOf(Biquad(), Biquad())
    private val hpR = arrayOf(Biquad(), Biquad())

    // 기타: 중역 페킹 딥 2단
    private val dipL = arrayOf(Biquad(), Biquad())
    private val dipR = arrayOf(Biquad(), Biquad())

    private var floatIn = FloatArray(BUF)
    private var floatOut = FloatArray(BUF)
    private var latencySamples = 0

    init {
        rebuild()
    }

    private fun rebuild() {
        val sr = sampleRate.toFloat()
        for (i in 0..1) {
            hpL[i].setHighPass(sr, BASS_HP_HZ, 0.707f)
            hpR[i].setHighPass(sr, BASS_HP_HZ, 0.707f)
            dipL[i].setPeaking(sr, if (i == 0) 1200f else 3000f, if (i == 0) 0.9f else 1.0f, if (i == 0) -9f else -7f)
            dipR[i].setPeaking(sr, if (i == 0) 1200f else 3000f, if (i == 0) 0.9f else 1.0f, if (i == 0) -9f else -7f)
        }
    }

    /**
     * 필터·FIFO 상태를 전부 비운다. 리셋 후 출력은 새로 만든 체인과 바이트 단위로 같다
     * (DspChainResetTest가 보증) — 시크마다 체인을 재할당하지 않기 위한 계약이다.
     * 계수는 sampleRate에만 의존해 변하지 않으므로 다시 계산하지 않고 상태만 지운다.
     * 오디오 스레드에서만 호출할 것(SpectralStage는 스레드 안전하지 않음).
     */
    fun reset() {
        for (i in 0..1) {
            hpL[i].reset(); hpR[i].reset(); dipL[i].reset(); dipR[i].reset()
        }
        spectral.reset()
        // 작은 입력에서도 첫 STFT 블록을 모을 수 있도록 지연은 한 블록으로 고정한다.
        // 청크 끝을 무음으로 채우면 호출 크기마다 소리가 끊기는 위치가 달라진다.
        val mask = muteMask
        latencySamples = if (drumsOn(mask) || bassOn(mask) || vocalOn(mask)) {
            LegacySpectralStage.BLOCK * channels
        } else 0
    }

    /** interleaved shorts [n]개를 제자리 처리 */
    fun processInPlace(data: ShortArray, n: Int) {
        val mask = muteMask
        if (mask == 0 || n == 0) return
        ensureBuffers(n)

        for (i in 0 until n) floatIn[i] = data[i] / 32768f
        spectral.feed(floatIn, 0, n, drumsOn(mask), bassOn(mask), vocalOn(mask))

        val silent = minOf(n, latencySamples)
        java.util.Arrays.fill(floatOut, 0, silent, 0f)
        latencySamples -= silent
        var got = silent + spectral.read(floatOut, silent, n - silent)
        while (got < n) floatOut[got++] = 0f

        applyTimeDomain(floatOut, n, mask)
        for (i in 0 until n) data[i] = clampShort(floatOut[i])
    }

    private fun applyTimeDomain(x: FloatArray, n: Int, mask: Int) {
        val stereo = channels >= 2
        val bass = mask and Stem.BASS.bit != 0
        val guitar = mask and Stem.GUITAR.bit != 0

        if (stereo) {
            var i = 0
            while (i + 1 < n) {
                var l = x[i]
                var r = x[i + 1]
                if (bass) {
                    l = hpL[0].process(hpL[1].process(l))
                    r = hpR[0].process(hpR[1].process(r))
                }
                if (guitar) {
                    l = dipL[0].process(dipL[1].process(l))
                    r = dipR[0].process(dipR[1].process(r))
                }
                x[i] = l
                x[i + 1] = r
                i += 2
            }
        } else {
            for (i in 0 until n) {
                var m = x[i]
                if (bass) m = hpL[0].process(hpL[1].process(m))
                if (guitar) m = dipL[0].process(dipL[1].process(m))
                x[i] = m
            }
        }
    }

    /**
     * 오프라인 렌더링 종료 시 호출. 스펙트럼 파이프라인에 남은 지연분을
     * 무음 입력으로 밀어내며 결과를 [sink]로 방출한다.
     */
    fun drain(sink: (ShortArray, Int) -> Unit) {
        val mask = muteMask
        if (mask == 0) return
        val flushSamples = LegacySpectralStage.BLOCK * 4
        val zeros = FloatArray(LegacySpectralStage.HOP * 2)
        // floatOut은 ensureBuffers로 BUF보다 커질 수 있으므로 크기를 맞춘다
        val out = ShortArray(floatOut.size)
        // 짧은 곡도 초기 지연을 끝낸 뒤 마지막 STFT 출력을 내보내야 한다.
        if (latencySamples > 0) {
            java.util.Arrays.fill(floatOut, 0, latencySamples, 0f)
            applyTimeDomain(floatOut, latencySamples, mask)
            for (i in 0 until latencySamples) out[i] = clampShort(floatOut[i])
            sink(out, latencySamples)
            latencySamples = 0
        }
        var emitted = 0
        while (emitted < flushSamples) {
            val chunk = minOf(zeros.size, flushSamples - emitted)
            spectral.feed(zeros, 0, chunk, drumsOn(mask), bassOn(mask), vocalOn(mask))
            emitted += chunk
            var got = spectral.read(floatOut, 0, floatOut.size)
            if (got > 0) {
                applyTimeDomain(floatOut, got, mask)
                for (i in 0 until got) out[i] = clampShort(floatOut[i])
                sink(out, got)
            }
        }
        // FIFO 완전 비우기
        while (true) {
            val got = spectral.read(floatOut, 0, floatOut.size)
            if (got <= 0) break
            applyTimeDomain(floatOut, got, mask)
            for (i in 0 until got) out[i] = clampShort(floatOut[i])
            sink(out, got)
        }
    }

    private fun drumsOn(mask: Int) = mask and Stem.DRUMS.bit != 0
    private fun bassOn(mask: Int) = mask and Stem.BASS.bit != 0

    /** 모노 소스는 패닝 정보가 없어 중앙 마스킹 불가 → 스펙트럼 경로에 태우지 않는다 */
    private fun vocalOn(mask: Int) = mask and Stem.VOCAL.bit != 0 && channels >= 2

    private fun ensureBuffers(n: Int) {
        if (floatIn.size < n) {
            floatIn = FloatArray(maxOf(n, floatIn.size * 2))
            floatOut = FloatArray(floatIn.size)
        } else if (floatOut.size < n) {
            floatOut = FloatArray(n)
        }
    }

    private fun clampShort(v: Float): Short = DspChain.clampShort(v)

    companion object {
        private const val BUF = 4096
        private const val BASS_HP_HZ = 100f
    }
}

/** 수정 전 스펙트럼 단계(블록 1024·홉 512, 인과적 중간값, 빈 단위 순간 유사도, f0 노칭). */
internal class LegacySpectralStage(private val sampleRate: Int, channels: Int = 2) {

    private val n = BLOCK
    private val bins = n / 2 + 1
    private val hop = n / 2
    /** 1=모노, 2=스테레오 (인터리브 처리) */
    private val chCount = if (channels >= 2) 2 else 1

    private val fft = Fft(n)
    private val window = FloatArray(n).also { w ->
        for (i in 0 until n) {
            val hann = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / n)
            w[i] = kotlin.math.sqrt(hann).toFloat() // sqrt-Hann ×2 = COLA (hop=n/2)
        }
    }

    // 입력 프레임 버퍼 (interleaved)
    private var pending = FloatArray(n * chCount)
    private var pendingLen = 0

    // 시간축 중간값용 크기 스펙트럼 히스토리 (채널별)
    private val histDepth = MEDIAN_TIME
    private val magHist = Array(2) { Array(histDepth) { FloatArray(bins) } }
    private var histFill = 0
    private var histPos = 0

    // 채널별 OLA 상태와 역변환 결과
    private val olaTail = Array(2) { FloatArray(n) }
    private val specCh = Array(2) { FloatArray(n) }

    // 출력 FIFO (상대 인덱스 관리)
    private var outBuf = FloatArray(BLOCK * 8)
    private var fifoHead = 0
    private var fifoSize = 0

    private val histScratch = FloatArray(MEDIAN_TIME)
    // 채널별 스펙트럼 워크스페이스 (보컬 마스킹은 L/R을 함께 봐야 함)
    private val chRe = Array(2) { FloatArray(n) }
    private val chIm = Array(2) { FloatArray(n) }
    private val mags = FloatArray(bins)
    private val medV = FloatArray(bins)
    private val ilace = FloatArray(hop * chCount)
    private val scratch = FloatArray(MEDIAN_FREQ)

    /** 이 빈 미만의 저역은 보컬 마스킹에서 보존 (킥/베이스 중앙 성분) */
    private val vocalKeepBins =
        kotlin.math.ceil(VOCAL_KEEP_HZ * n / sampleRate.toDouble()).toInt().coerceAtLeast(1)

    /**
     * 보컬 제거 강도 0..1. 감쇠 시작 유사도와 최대 감쇠 깊이를 함께 조절한다.
     *  0 = 부드럽게 (시작 0.8, 최대 -12dB → 보컬이 작게 들리는 수준)
     *  1 = 강하게 (시작 0.45, 최대 -40dB → 사실상 제거)
     * 재생 중 변경해도 안전하다 (프레임 단위로 읽는 무상태 파라미터).
     */
    @Volatile
    var vocalStrength: Float = 1f

    /** 베이스 f0 검출용 저역 통과 상태 */
    private var lpState = 0f
    private val detBuf = FloatArray(n)

    /**
     * interleaved float 입력을 받아 처리 후 내부 FIFO에 적산.
     * 세 뮤트가 모두 false면 순수 패스스루.
     */
    fun feed(
        input: FloatArray,
        offset: Int,
        count: Int,
        muteDrums: Boolean,
        muteBass: Boolean,
        muteVocal: Boolean = false,
    ) {
        if (!muteDrums && !muteBass && !muteVocal) {
            appendOut(input, offset, count)
            return
        }
        var pos = offset
        var remaining = count
        val blockSamples = n * chCount
        while (remaining > 0) {
            val space = blockSamples - pendingLen
            val take = minOf(space, remaining)
            System.arraycopy(input, pos, pending, pendingLen, take)
            pendingLen += take
            pos += take
            remaining -= take
            if (pendingLen == blockSamples) {
                processFrame(muteDrums, muteBass, muteVocal)
                shiftPending()
            }
        }
    }

    /** FIFO에서 최대 [count] 샘플을 [dest]의 [destOffset]부터 기록. 실제 읽은 수 반환 */
    fun read(dest: FloatArray, destOffset: Int, count: Int): Int {
        val toRead = minOf(count, fifoSize)
        for (i in 0 until toRead) {
            dest[destOffset + i] = outBuf[(fifoHead + i) % outBuf.size]
        }
        fifoHead = (fifoHead + toRead) % outBuf.size
        fifoSize -= toRead
        return toRead
    }

    /**
     * 새로 만든 인스턴스와 동일한 상태로 되돌린다(시크 시 제자리 리셋용).
     * 히스토리·OLA·FIFO를 함께 비워 시크 이전 신호가 다음 출력에 섞이지 않게 한다.
     */
    fun reset() {
        pendingLen = 0
        histFill = 0
        histPos = 0
        magHist.forEach { ch -> ch.forEach { it.fill(0f) } }
        olaTail.forEach { it.fill(0f) }
        fifoHead = 0; fifoSize = 0
        lpState = 0f
    }

    // ---------- 내부 ----------

    private fun shiftPending() {
        val keep = n * chCount - hop * chCount
        System.arraycopy(pending, hop * chCount, pending, 0, keep)
        pendingLen = keep
    }

    private fun processFrame(muteDrums: Boolean, muteBass: Boolean, muteVocal: Boolean) {
        val bassF0 = if (muteBass) detectBassF0() else -1f
        if (muteDrums && histFill < histDepth) histFill++

        for (ch in 0 until chCount) {
            val re = chRe[ch]
            val im = chIm[ch]
            // 창 적용 + FFT
            for (i in 0 until n) {
                re[i] = pending[i * chCount + ch] * window[i]
                im[i] = 0f
            }
            fft.run(re, im, inverse = false)

            if (muteDrums) applyPercussiveSuppression(ch, re, im)

            if (muteBass && bassF0 > 0f) applyBassNotch(bassF0, re, im)
        }
        // 좌우는 같은 시점의 한 슬롯을 쓴다. 양 채널을 채운 뒤 한 번만 전진한다.
        if (muteDrums) histPos = (histPos + 1) % histDepth

        // 보컬(중앙) 마스킹은 L/R 스펙트럼을 함께 봐야 하므로 채널 루프 밖에서 적용
        if (muteVocal && chCount == 2) applyCenterSuppression()

        for (ch in 0 until chCount) {
            val re = chRe[ch]
            val im = chIm[ch]
            fft.run(re, im, inverse = true)
            System.arraycopy(re, 0, specCh[ch], 0, n)
        }

        // OLA: 합성창 적산 후 앞쪽 hop만큼 방출, 꼬리는 다음 프레임으로 이월
        for (i in 0 until hop) {
            for (ch in 0 until chCount) {
                ilace[i * chCount + ch] =
                    olaTail[ch][i] + specCh[ch][i] * window[i]
            }
        }
        appendOut(ilace, 0, hop * chCount)
        for (ch in 0 until chCount) {
            val tail = olaTail[ch]
            val sp = specCh[ch]
            for (j in 0 until n - hop) {
                tail[j] = tail[j + hop] + sp[j + hop] * window[j + hop]
            }
            java.util.Arrays.fill(tail, n - hop, n, 0f)
        }
    }

    /**
     * 패닝 인덱스 기반 중앙 성분(보컬) 억제.
     * 빈 단위 정규화 상호상관 sim = 2·Re(X_L·X_R*) / (|X_L|²+|X_R|²) ∈ [-1,1]이
     * 1에 가까울수록(=진폭·위상이 같은 중앙 패닝) 강하게 감쇠한다.
     * 시간영역 L-R 상쇄 대비: 스테레오 이미지가 보존되고, 위상이 어긋난
     * 사이드 성분(리버브·스테레오 악기)은 sim이 낮아 건드리지 않는다.
     * 저역(vocalKeepBins 미만)은 킥/베이스 중앙 성분 보존을 위해 통과.
     */
    private fun applyCenterSuppression() {
        val s = vocalStrength.coerceIn(0f, 1f)
        val simThr = CENTER_THR_SOFT + (CENTER_THR_HARD - CENTER_THR_SOFT) * s
        val depthDb = CENTER_DEPTH_SOFT_DB + (CENTER_DEPTH_HARD_DB - CENTER_DEPTH_SOFT_DB) * s
        val maxSuppress = 1f - Math.pow(10.0, -depthDb / 20.0).toFloat() // dB → 선형 배율

        val reL = chRe[0]; val imL = chIm[0]
        val reR = chRe[1]; val imR = chIm[1]
        val half = n / 2
        for (j in vocalKeepBins..half) {
            val crossRe = reL[j] * reR[j] + imL[j] * imR[j]
            val pwr = reL[j] * reL[j] + imL[j] * imL[j] + reR[j] * reR[j] + imR[j] * imR[j]
            val sim = 2f * crossRe / (pwr + 1e-12f)
            if (sim <= simThr) continue
            val t = (sim - simThr) / (1f - simThr)
            val keep = 1f - maxSuppress * t * t // 소프트 램프 (뮤지컬 노이즈 완화)
            reL[j] *= keep; imL[j] *= keep
            reR[j] *= keep; imR[j] *= keep
            if (j in 1 until half) {
                reL[n - j] *= keep; imL[n - j] *= keep
                reR[n - j] *= keep; imR[n - j] *= keep
            }
        }
    }

    /** 주파수축 중간값(타악 추정) 대비 시간축 중간값(화성 추정) 소프트 마스크로 타악 억제 */
    private fun applyPercussiveSuppression(ch: Int, re: FloatArray, im: FloatArray) {
        val half = n / 2
        for (j in 0..half) {
            mags[j] = kotlin.math.hypot(re[j].toDouble(), im[j].toDouble()).toFloat()
        }
        // 수직(주파수축) 중간값 → 타악 추정
        medianFreq(mags, medV, scratch)
        // 히스토리 저장 후 수평(시간축) 중간값 → 화성 추정
        val cur = magHist[ch][histPos]
        System.arraycopy(mags, 0, cur, 0, bins)

        for (j in 0..half) {
            val h = medianOverHist(ch, j)
            val p = medV[j]
            val denom = h * h + p * p + 1e-9f
            val percRatio = (p * p) / denom
            val suppress = percRatio * percRatio // 소프트 마스크 제곱
            val keep = 1f - suppress.coerceIn(0f, 1f)
            re[j] *= keep
            im[j] *= keep
            if (j in 1 until half) {
                re[n - j] *= keep
                im[n - j] *= keep
            }
        }
    }

    private fun medianOverHist(ch: Int, bin: Int): Float {
        val cnt = histFill
        if (cnt == 1) {
            return magHist[ch][histPos][bin]
        }
        for (t in 0 until cnt) histScratch[t] = magHist[ch][t][bin]
        for (a in 1 until cnt) {
            val v = histScratch[a]
            var b = a - 1
            while (b >= 0 && histScratch[b] > v) {
                histScratch[b + 1] = histScratch[b]; b--
            }
            histScratch[b + 1] = v
        }
        return histScratch[cnt / 2]
    }

    /** 베이스 f0와 그 배음들을 가우시안 노치로 감쇠 */
    private fun applyBassNotch(f0: Float, re: FloatArray, im: FloatArray) {
        val binHz = sampleRate.toFloat() / n
        val f0Bin = f0 / binHz
        val maxHarm = ((LOW_CUTOFF_HZ / f0).toInt()).coerceAtMost(8)
        var k = 1
        while (k <= maxHarm) {
            val center = f0Bin * k
            val sigma = (center * 0.35f).coerceAtLeast(1.2f)
            val lo = (center - 2.5f * sigma).toInt().coerceAtLeast(1)
            val hi = (center + 2.5f * sigma).toInt().coerceAtMost(n / 2)
            for (j in lo..hi) {
                val d = j - center
                val g = NOTCH_GAIN * kotlin.math.exp(-(d * d) / (2f * sigma * sigma))
                val keep = 1f - g
                re[j] *= keep; im[j] *= keep
                if (j < n / 2) {
                    re[n - j] *= keep; im[n - j] *= keep
                }
            }
            k++
        }
    }

    /** 저역 통과 후 자기상관으로 베이스 f0 검출 */
    private fun detectBassF0(): Float {
        var e = 0f
        for (i in 0 until n) {
            val x = if (chCount == 1) pending[i]
            else (pending[i * 2] + pending[i * 2 + 1]) * 0.5f
            lpState += LP_COEF * (x - lpState)
            detBuf[i] = lpState
            e += lpState * lpState
        }
        if (e < 1e-6f * n) return -1f

        val minLag = (sampleRate / F0_MAX_HZ).toInt()
        val maxLag = (sampleRate / F0_MIN_HZ).toInt().coerceAtMost(n / 2)
        var bestLag = -1
        var bestVal = 0f
        var lag = minLag
        while (lag <= maxLag) {
            var sum = 0f
            for (i in 0 until n - lag) sum += detBuf[i] * detBuf[i + lag]
            sum /= (n - lag)
            if (sum > bestVal) {
                bestVal = sum
                bestLag = lag
            }
            lag++
        }
        val energy = e / n
        if (bestLag < 0 || bestVal < energy * CONFIDENCE_THR) return -1f
        return sampleRate.toFloat() / bestLag
    }

    private fun ensureOutCapacity(need: Int) {
        while (need > outBuf.size) {
            val bigger = FloatArray(outBuf.size * 2)
            for (i in 0 until fifoSize) {
                bigger[i] = outBuf[(fifoHead + i) % outBuf.size]
            }
            outBuf = bigger
            fifoHead = 0
        }
    }

    private fun appendOut(src: FloatArray, offset: Int, count: Int) {
        ensureOutCapacity(fifoSize + count)
        for (i in 0 until count) {
            outBuf[(fifoHead + fifoSize + i) % outBuf.size] = src[offset + i]
        }
        fifoSize += count
    }

    companion object {
        const val BLOCK = 1024
        const val HOP = 512
        private const val MEDIAN_FREQ = 17
        private const val MEDIAN_TIME = 9
        private const val F0_MIN_HZ = 41f
        private const val F0_MAX_HZ = 260f
        private const val LOW_CUTOFF_HZ = 320f
        private const val CONFIDENCE_THR = 0.30f
        private const val NOTCH_GAIN = 0.85f

        /** 보컬 마스킹에서 보존할 저역 상한 */
        private const val VOCAL_KEEP_HZ = 150f
        /** 감쇠 램프 시작 유사도: 강도 0(부드럽게) ~ 1(강하게) */
        private const val CENTER_THR_SOFT = 0.8f
        private const val CENTER_THR_HARD = 0.45f
        /** 완전 중앙(sim=1)에서의 최대 감쇠 깊이(dB): 강도 0 ~ 1 */
        private const val CENTER_DEPTH_SOFT_DB = 12.0
        private const val CENTER_DEPTH_HARD_DB = 40.0

        /** ~280Hz 1차 저역통과 계수 (44.1k 기준) */
        private val LP_COEF = 0.04f

        private fun medianFreq(mags: FloatArray, out: FloatArray, scratch: FloatArray) {
            val bins = out.size
            val halfK = MEDIAN_FREQ / 2
            for (j in 0 until bins) {
                var cnt = 0
                for (d in -halfK..halfK) {
                    val idx = j + d
                    if (idx in 0 until bins) {
                        scratch[cnt++] = mags[idx]
                    }
                }
                // 부분 정렬 없이 단순 정렬 (커널 작음)
                for (a in 1 until cnt) {
                    val v = scratch[a]
                    var b = a - 1
                    while (b >= 0 && scratch[b] > v) {
                        scratch[b + 1] = scratch[b]; b--
                    }
                    scratch[b + 1] = v
                }
                out[j] = scratch[cnt / 2]
            }
        }
    }
}
