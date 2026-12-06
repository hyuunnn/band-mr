package com.bandmr.app.audio

/**
 * AI OFF 제거용 STFT 마스킹 단계. 빈마다 실수 게인 하나를 구해 좌우에 똑같이 건다(스테레오 상은 그대로).
 *
 *  - 보컬: 좌우 유사도(Avendano의 패닝 지수 계열)가 높은 중앙 성분을 감쇠한다. 유사도는 빈 하나가
 *    아니라 주파수 5빈·시간 3프레임으로 모은 통계에서 구한다 — 빈 단위 순간값은 넓게 벌린 반주에서도
 *    우연히 1에 가까워져 반주를 깎는다. 150Hz 아래는 손대지 않고 420Hz부터 전부 적용한다.
 *  - 드럼: 중간값 필터 HPSS(FitzGerald 2010). 시간축 중간값(지속 성분)과 주파수축 중간값(타악 성분)의
 *    비로 타악 쪽 비율만큼 감쇠한다.
 *  - 베이스: 200Hz 부근 아래에서 지속 성분만 감쇠한다. 같은 대역의 킥은 순간 성분이라 남는다.
 *  - 기타: 중앙에서 벗어난 지속 성분을 감쇠한다. 좌우로 벌려 녹음한 반주에만 통하고, 중앙에 놓인
 *    기타는 보컬·베이스와 구분할 단서가 없어 그대로 남는다.
 *
 * 시간축 중간값은 현재 프레임의 앞뒤를 함께 본다. 과거만 보면 음이 시작되는 순간마다 지속 성분을
 * 타악으로 오인한다. 그래서 [LOOKAHEAD]프레임을 먼저 받아 두고, 출력은 입력보다 [LATENCY_FRAMES]
 * 늦게 나온다. 출력 스트림 자체는 입력과 같은 인덱스로 정렬돼 있다(지연 보상은 [DspChain] 호출 쪽).
 *
 * 대역별 창 길이와 세기는 정답 스템이 있는 MUSDB18 발췌(조정 94곡, 확인 50곡)에서 "지운 스템의
 * 잔류량"과 "나머지 반주의 보존 SDR"을 재서 정했다. 반주 SDR이 최고점에서 0.5dB 안쪽인 설정 중 감쇠가
 * 가장 큰 쪽이다. 같은 계산의 numpy 기준 구현과 채점 도구는 `tools/ai_off_dsp_reference.py`에 있다.
 * 대역마다 값이 다른 이유:
 *  - 120Hz 아래는 킥과 베이스가 겹친다. 시간 창을 0.6초로 길게, 주파수 창을 75Hz로 좁게 잡아야 갈린다.
 *  - 250Hz~4kHz는 보컬·기타의 어택이 타악으로 잡히기 쉬워 드럼 세기를 낮춘다.
 *  - 4kHz 위는 대부분 심벌·하이햇이라 다시 세게 건다.
 */
class SpectralStage(sampleRate: Int, channels: Int = 2) {

    private val n = BLOCK
    private val bins = n / 2 + 1
    private val hop = HOP
    /** 1=모노, 2=스테레오 (인터리브 처리) */
    private val chCount = if (channels >= 2) 2 else 1

    private val fft = Fft(n)
    private val window = FloatArray(n).also { w ->
        for (i in 0 until n) {
            val hann = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / n)
            w[i] = kotlin.math.sqrt(hann).toFloat() // sqrt-Hann 분석·합성 → 홉 n/4에서 합이 2
        }
    }

    // ---------- 빈별 고정 테이블 ----------

    /** 시간축 중간값 반폭(프레임). 저역은 ±12프레임(창 0.6초), 500Hz 위는 ±4프레임(창 0.2초) */
    private val halfT = IntArray(bins)
    /** 주파수축 중간값 반폭(빈). 저역은 ±3빈(창 75Hz), 800Hz 위는 ±15빈(창 330Hz) */
    private val halfF = IntArray(bins)
    /** 드럼 세기 β². 타악 추정에 곱해 감쇠량을 정한다 */
    private val drumBeta2 = FloatArray(bins)
    private val bassBeta2 = FloatArray(bins)
    /** 베이스가 있는 대역 가중: 141Hz 아래 1, 283Hz 위 0 */
    private val bassBand = FloatArray(bins)
    /** 보컬 대역 가중: 149Hz 아래 0(킥·베이스 보존), 420Hz 위 1 */
    private val vocalBand = FloatArray(bins)
    private val guitarBand = FloatArray(bins)
    /** halfT[j] == 4가 끝까지 이어지기 시작하는 빈 (9-원소 분기 없는 중간값 경로 시작점) */
    private val firstH4: Int

    init {
        for (j in 0 until bins) {
            val log = log2(maxOf(j * sampleRate.toDouble() / n, 1e-3))
            halfT[j] = Math.rint(lerp(log, HALF_T)).toInt()
            halfF[j] = Math.rint(lerp(log, HALF_F)).toInt()
            drumBeta2[j] = lerp(log, DRUM_BETA).let { (it * it).toFloat() }
            bassBeta2[j] = lerp(log, BASS_BETA).let { (it * it).toFloat() }
            bassBand[j] = (1.0 - smoothstep(log - log2(BASS_HZ), -0.5, 0.5)).toFloat()
            vocalBand[j] = smoothstep(log - log2(VOCAL_LOW_HZ), -0.75, 0.75).toFloat()
            guitarBand[j] = (smoothstep(log - log2(GUITAR_LOW_HZ), -0.25, 0.25) *
                (1.0 - smoothstep(log - log2(GUITAR_HIGH_HZ), -0.25, 0.25))).toFloat()
        }
        var h4 = bins
        while (h4 > 0 && halfT[h4 - 1] == 4) h4--
        firstH4 = h4
        check(STAT_HALF_F == 2) { "boxFreq는 STAT_HALF_F=2에 맞춰 언롤되어 있음" }
    }

    // ---------- 스트림 상태 ----------

    // 입력 프레임 버퍼 (interleaved). 스트림 앞에 n-hop개의 0이 있는 것으로 시작해
    // 첫 샘플부터 창 4개가 온전히 겹친다
    private val pending = FloatArray(n * chCount)
    private var pendingLen = (n - hop) * chCount
    /** 지금까지 분석한 프레임 수 */
    private var frames = 0

    // 프레임 번호를 링 크기로 나눈 자리에 둔다. 아직 오지 않은 자리는 리셋 때 0으로 비워 두므로
    // 스트림 시작 전(음수 번호) 프레임을 읽으면 0이 나온다
    private val magRing = Array(MAG_RING) { FloatArray(bins) }
    // 스테레오는 Z = FFT(L + i·R) 전체(n빈), 모노는 0..n/2(bins) 저장
    private val specRe = Array(SPEC_RING) { FloatArray(if (chCount == 2) n else bins) }
    private val specIm = Array(SPEC_RING) { FloatArray(if (chCount == 2) n else bins) }
    // 주파수 방향으로 미리 합쳐 둔 좌우 통계 (|L|², |R|², Re(L·R*))
    private val statL = Array(STAT_RING) { FloatArray(if (chCount == 2) bins else 0) }
    private val statR = Array(STAT_RING) { FloatArray(if (chCount == 2) bins else 0) }
    private val statC = Array(STAT_RING) { FloatArray(if (chCount == 2) bins else 0) }

    // 채널별 OLA 누적
    private val ola = Array(chCount) { FloatArray(n) }

    // 출력 FIFO
    private var outBuf = FloatArray(BLOCK * 4)
    private var fifoHead = 0
    private var fifoSize = 0

    // ---------- 작업 버퍼 ----------

    private val workRe = FloatArray(n)
    private val workIm = FloatArray(n)
    private val rawL = FloatArray(bins)
    private val rawR = FloatArray(bins)
    private val rawC = FloatArray(bins)
    private val medH = FloatArray(bins)
    private val medP = FloatArray(bins)
    private val sim = FloatArray(bins)
    private val gain = FloatArray(bins)
    private val sortT = FloatArray(2 * LOOKAHEAD + 1)
    /** 현재 프레임 앞뒤 [LOOKAHEAD]프레임의 크기 배열(시간 중간값용) */
    private val around = Array(MAG_RING) { magRing[it] }
    private val sortF = FloatArray(2 * MAX_HALF_F + 1)
    private val ilace = FloatArray(hop * chCount)

    /**
     * 보컬 제거 강도 0..1. 감쇠 시작 유사도와 최대 감쇠 깊이를 함께 조절한다.
     *  0 = 부드럽게 (시작 0.6, 최대 -12dB)
     *  1 = 강하게 (시작 -0.4, 최대 -40dB)
     * 재생 중 변경해도 안전하다 (프레임 단위로 읽는 무상태 파라미터).
     */
    @Volatile
    var vocalStrength: Float = 1f

    /**
     * interleaved float 입력을 받아 처리 후 내부 FIFO에 적산한다.
     * 한 스트림 안에서는 같은 뮤트 조합으로 호출할 것(바꾸려면 [reset] 후 다시 시작).
     */
    fun feed(
        input: FloatArray,
        offset: Int,
        count: Int,
        muteDrums: Boolean,
        muteBass: Boolean,
        muteVocal: Boolean = false,
        muteGuitar: Boolean = false,
    ) {
        // 모노에는 좌우 단서가 없다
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
                val center = frames - 1 - LOOKAHEAD
                if (center >= 0) processFrame(center, muteDrums, muteBass, vocal, guitar)
                System.arraycopy(pending, hop * chCount, pending, 0, blockSamples - hop * chCount)
                pendingLen = blockSamples - hop * chCount
            }
        }
    }

    /** FIFO에서 최대 [count] 샘플을 [dest]의 [destOffset]부터 기록. 실제 읽은 수 반환 */
    fun read(dest: FloatArray, destOffset: Int, count: Int): Int {
        val toRead = minOf(count, fifoSize)
        val first = minOf(toRead, outBuf.size - fifoHead)
        System.arraycopy(outBuf, fifoHead, dest, destOffset, first)
        System.arraycopy(outBuf, 0, dest, destOffset + first, toRead - first)
        fifoHead = (fifoHead + toRead) % outBuf.size
        fifoSize -= toRead
        return toRead
    }

    /**
     * 새로 만든 인스턴스와 동일한 상태로 되돌린다(시크 시 제자리 리셋용).
     * 히스토리·OLA·FIFO를 함께 비워 시크 이전 신호가 다음 출력에 섞이지 않게 한다.
     */
    fun reset() {
        java.util.Arrays.fill(pending, 0f)
        pendingLen = (n - hop) * chCount
        frames = 0
        magRing.forEach { it.fill(0f) }
        specRe.forEach { it.fill(0f) }
        specIm.forEach { it.fill(0f) }
        for (ch in 0 until chCount) ola[ch].fill(0f)
        statL.forEach { it.fill(0f) }
        statR.forEach { it.fill(0f) }
        statC.forEach { it.fill(0f) }
        fifoHead = 0; fifoSize = 0
    }

    // ---------- 내부 ----------

    /** pending의 한 블록을 변환해 링에 넣는다 */
    private fun analyzeFrame(needStats: Boolean) {
        val k = frames
        val mag = magRing[k % MAG_RING]
        val slot = k % SPEC_RING
        val zRe = specRe[slot]
        val zIm = specIm[slot]
        if (chCount == 1) {
            for (i in 0 until n) {
                workRe[i] = pending[i] * window[i]
                workIm[i] = 0f
            }
            fft.run(workRe, workIm, inverse = false)
            System.arraycopy(workRe, 0, zRe, 0, bins)
            System.arraycopy(workIm, 0, zIm, 0, bins)
            for (j in 0 until bins) {
                val re = zRe[j]
                val im = zIm[j]
                mag[j] = kotlin.math.sqrt(re * re + im * im)
            }
        } else {
            // 좌우 실수 신호를 L + i·R 복소수 하나로 묶어 분석 FFT를 1회만 수행한다
            for (i in 0 until n) {
                val w = window[i]
                val p = i shl 1
                workRe[i] = pending[p] * w
                workIm[i] = pending[p + 1] * w
            }
            fft.run(workRe, workIm, inverse = false)
            System.arraycopy(workRe, 0, zRe, 0, n)
            System.arraycopy(workIm, 0, zIm, 0, n)
            val half = n shr 1
            if (needStats) {
                // DC·나이퀴스트: L, R 모두 실수이므로 Z = L + i·R
                val l0 = zRe[0]; val r0 = zIm[0]
                val pl0 = l0 * l0; val pr0 = r0 * r0
                rawL[0] = pl0; rawR[0] = pr0; rawC[0] = l0 * r0
                mag[0] = kotlin.math.sqrt(pl0 + pr0)
                // 켤레 대칭으로 L = (Z[j] + Z[n-j]*)/2, R = (Z[j] - Z[n-j]*)/(2i) 분리
                for (j in 1 until half) {
                    val a = zRe[j]; val b = zIm[j]
                    val nj = n - j
                    val c = zRe[nj]; val d = zIm[nj]
                    val lr = 0.5f * (a + c); val li = 0.5f * (b - d)
                    val rr = 0.5f * (b + d); val ri = 0.5f * (c - a)
                    val pl = lr * lr + li * li
                    val pr = rr * rr + ri * ri
                    rawL[j] = pl
                    rawR[j] = pr
                    rawC[j] = lr * rr + li * ri
                    mag[j] = kotlin.math.sqrt(pl + pr)
                }
                val lh = zRe[half]; val rh = zIm[half]
                val plh = lh * lh; val prh = rh * rh
                rawL[half] = plh; rawR[half] = prh; rawC[half] = lh * rh
                mag[half] = kotlin.math.sqrt(plh + prh)

                val statSlot = k % STAT_RING
                boxFreq(rawL, statL[statSlot])
                boxFreq(rawR, statR[statSlot])
                boxFreq(rawC, statC[statSlot])
            } else {
                // |L|² + |R|² = (|Z[j]|² + |Z[n-j]|²) / 2
                mag[0] = kotlin.math.sqrt(zRe[0] * zRe[0] + zIm[0] * zIm[0])
                for (j in 1 until half) {
                    val a = zRe[j]; val b = zIm[j]
                    val nj = n - j
                    val c = zRe[nj]; val d = zIm[nj]
                    mag[j] = kotlin.math.sqrt(0.5f * (a * a + b * b + c * c + d * d))
                }
                mag[half] = kotlin.math.sqrt(zRe[half] * zRe[half] + zIm[half] * zIm[half])
            }
        }
        frames = k + 1
    }

    /** 앞뒤 [STAT_HALF_F](=2)빈 합 (가장자리는 있는 빈만) */
    private fun boxFreq(src: FloatArray, dst: FloatArray) {
        dst[0] = src[0] + src[1] + src[2]
        dst[1] = src[0] + src[1] + src[2] + src[3]
        var j = 2
        val end = bins - 2
        while (j < end) {
            dst[j] = src[j - 2] + src[j - 1] + src[j] + src[j + 1] + src[j + 2]
            j++
        }
        dst[bins - 2] = src[bins - 4] + src[bins - 3] + src[bins - 2] + src[bins - 1]
        dst[bins - 1] = src[bins - 3] + src[bins - 2] + src[bins - 1]
    }

    /** 프레임 [c]의 게인을 구해 합성하고 한 홉을 내보낸다 */
    private fun processFrame(c: Int, drums: Boolean, bass: Boolean, vocal: Boolean, guitar: Boolean) {
        val hp = drums || bass || guitar
        if (hp) {
            medianTime(c)
            medianFreq(magRing[c % MAG_RING])
        }
        if (vocal || guitar) similarity(c)

        val s = vocalStrength.coerceIn(0f, 1f)
        val thr = (VOCAL_THR_SOFT + (VOCAL_THR_HARD - VOCAL_THR_SOFT) * s).toFloat()
        val invVocalSpan = 1f / (1f - thr)
        val depthDb = VOCAL_DEPTH_SOFT_DB + (VOCAL_DEPTH_HARD_DB - VOCAL_DEPTH_SOFT_DB) * s
        val maxSuppress = (1.0 - Math.pow(10.0, -depthDb / 20.0)).toFloat() // dB → 선형 배율
        val invGuitarSpan = 1f / (GUITAR_SIM_HI - GUITAR_SIM_LO)

        for (j in 0 until bins) {
            var g = 1f
            if (hp) {
                val mh = medH[j]
                val mp = medP[j]
                val h2 = mh * mh
                val p2 = mp * mp
                if (drums) g *= (h2 + EPS) / (h2 + drumBeta2[j] * p2 + EPS)
                if (bass) {
                    val bb = bassBand[j]
                    if (bb > 0f) g *= 1f - bb * h2 / (h2 + bassBeta2[j] * p2 + EPS)
                }
                if (guitar) {
                    val gb = guitarBand[j]
                    if (gb > 0f) {
                        val u = ((sim[j] - GUITAR_SIM_LO) * invGuitarSpan).coerceIn(0f, 1f)
                        val side = 1f - u * u * (3f - 2f * u)
                        g *= 1f - side * (h2 / (h2 + GUITAR_BETA2 * p2 + EPS)) * gb
                    }
                }
            }
            if (vocal) {
                val vb = vocalBand[j]
                if (vb > 0f) {
                    val rawT = (sim[j] - thr) * invVocalSpan
                    if (rawT > 0f) {
                        val t = if (rawT >= 1f) 1f else rawT
                        g *= 1f - maxSuppress * t * t * vb // 소프트 램프 (뮤지컬 노이즈 완화)
                    }
                }
            }
            gain[j] = g
        }
        synthesize(c)
    }

    /** 빈마다 프레임 c-h..c+h의 크기 중간값(지속 성분 추정) */
    private fun medianTime(c: Int) {
        // 음수 프레임은 아직 쓰지 않은 자리(0)를 가리킨다
        for (d in -LOOKAHEAD..LOOKAHEAD) around[d + LOOKAHEAD] = magRing[(c + d + MAG_RING) % MAG_RING]
        for (j in 0 until firstH4) {
            val h = halfT[j]
            var cnt = 0
            for (d in -h..h) {
                val v = around[d + LOOKAHEAD][j]
                var b = cnt - 1
                while (b >= 0 && sortT[b] > v) {
                    sortT[b + 1] = sortT[b]; b--
                }
                sortT[b + 1] = v
                cnt++
            }
            medH[j] = sortT[h]
        }
        // 나머지 97.7% 빈은 반폭 4(9개) 고정 — 분기 없는 19-비교 네트워크로 처리
        val r0 = around[LOOKAHEAD - 4]
        val r1 = around[LOOKAHEAD - 3]
        val r2 = around[LOOKAHEAD - 2]
        val r3 = around[LOOKAHEAD - 1]
        val r4 = around[LOOKAHEAD]
        val r5 = around[LOOKAHEAD + 1]
        val r6 = around[LOOKAHEAD + 2]
        val r7 = around[LOOKAHEAD + 3]
        val r8 = around[LOOKAHEAD + 4]
        for (j in firstH4 until bins) {
            var a0 = r0[j]; var a1 = r1[j]; var a2 = r2[j]
            var a3 = r3[j]; var a4 = r4[j]; var a5 = r5[j]
            var a6 = r6[j]; var a7 = r7[j]; var a8 = r8[j]
            var lo: Float; var hi: Float

            lo = if (a1 < a2) a1 else a2; hi = if (a1 < a2) a2 else a1; a1 = lo; a2 = hi
            lo = if (a0 < a2) a0 else a2; hi = if (a0 < a2) a2 else a0; a0 = lo; a2 = hi
            lo = if (a0 < a1) a0 else a1; hi = if (a0 < a1) a1 else a0; a0 = lo; a1 = hi

            lo = if (a4 < a5) a4 else a5; hi = if (a4 < a5) a5 else a4; a4 = lo; a5 = hi
            lo = if (a3 < a5) a3 else a5; hi = if (a3 < a5) a5 else a3; a3 = lo; a5 = hi
            lo = if (a3 < a4) a3 else a4; hi = if (a3 < a4) a4 else a3; a3 = lo; a4 = hi

            lo = if (a7 < a8) a7 else a8; hi = if (a7 < a8) a8 else a7; a7 = lo; a8 = hi
            lo = if (a6 < a8) a6 else a8; hi = if (a6 < a8) a8 else a6; a6 = lo; a8 = hi
            lo = if (a6 < a7) a6 else a7; hi = if (a6 < a7) a7 else a6; a6 = lo; a7 = hi

            // 세 최솟값의 최대, 세 최댓값의 최소, 세 중간값의 중간값 → 이 셋의 중간값이 9개 중간값
            val mMin = (if (a0 > a3) a0 else a3).let { if (it > a6) it else a6 }
            val mMax = (if (a2 < a5) a2 else a5).let { if (it < a8) it else a8 }
            lo = if (a1 < a4) a1 else a4; hi = if (a1 < a4) a4 else a1
            hi = if (hi < a7) hi else a7
            val mMed = if (lo > hi) lo else hi

            lo = if (mMin < mMed) mMin else mMed; hi = if (mMin < mMed) mMed else mMin
            hi = if (hi < mMax) hi else mMax
            medH[j] = if (lo > hi) lo else hi
        }
    }

    /**
     * 프레임 안에서 빈 j-h..j+h의 크기 중간값(타악 성분 추정). 가장자리는 있는 빈만 쓴다.
     * 창이 한 빈씩 밀리므로 정렬된 창에 넣고 빼기만 한다.
     */
    private fun medianFreq(mag: FloatArray) {
        val sf = sortF
        var lo = 0
        var hi = -1
        var cnt = 0
        for (j in 0 until bins) {
            val h = halfF[j]
            val wantHi = minOf(bins - 1, j + h)
            val wantLo = maxOf(0, j - h)
            if (wantLo == lo + 1 && wantHi == hi + 1) {
                // 한 빈씩 미는 일반 구간(95% 이상): 삭제와 삽입을 한 패스로 묶는다
                val oldV = mag[lo++]
                val newV = mag[++hi]
                if (newV != oldV) {
                    var l = 0
                    var r = cnt - 1
                    while (l < r) {
                        val m = (l + r) ushr 1
                        if (sf[m] < oldV) l = m + 1 else r = m
                    }
                    var b = l
                    if (newV > oldV) {
                        val last = cnt - 1
                        while (b < last && sf[b + 1] < newV) {
                            sf[b] = sf[b + 1]
                            b++
                        }
                        sf[b] = newV
                    } else {
                        while (b > 0 && sf[b - 1] > newV) {
                            sf[b] = sf[b - 1]
                            b--
                        }
                        sf[b] = newV
                    }
                }
            } else {
                // 빼기를 먼저 해야 창이 가득 찬 채로 밀릴 때 버퍼를 넘지 않는다
                while (lo < wantLo) {
                    val v = mag[lo++]
                    var l = 0
                    var r = cnt - 1
                    while (l < r) {
                        val m = (l + r) ushr 1
                        if (sf[m] < v) l = m + 1 else r = m
                    }
                    cnt--
                    while (l < cnt) {
                        sf[l] = sf[l + 1]
                        l++
                    }
                }
                while (hi < wantHi) {
                    val v = mag[++hi]
                    var b = cnt - 1
                    while (b >= 0 && sf[b] > v) {
                        sf[b + 1] = sf[b]; b--
                    }
                    sf[b + 1] = v
                    cnt++
                }
            }
            medP[j] = sf[cnt shr 1]
        }
    }

    /**
     * 좌우 유사도 sim = 2·Re(L·R*) / (|L|²+|R|²) ∈ [-1,1]. 세 프레임의 통계를 합쳐 구한다.
     * 1에 가까우면 진폭·위상이 같은 중앙, 0 근처는 한쪽으로 치우쳤거나 좌우가 무관한 성분이다.
     */
    private fun similarity(c: Int) {
        val a = (c - 1 + STAT_RING) % STAT_RING
        val b = c % STAT_RING
        val d = (c + 1) % STAT_RING
        val ca = statC[a]; val cb = statC[b]; val cd = statC[d]
        val la = statL[a]; val lb = statL[b]; val ld = statL[d]
        val ra = statR[a]; val rb = statR[b]; val rd = statR[d]
        for (j in 0 until bins) {
            val cross = ca[j] + cb[j] + cd[j]
            val power = la[j] + lb[j] + ld[j] + ra[j] + rb[j] + rd[j]
            sim[j] = 2f * cross / (power + EPS)
        }
    }

    private fun synthesize(c: Int) {
        val half = n shr 1
        val slot = c % SPEC_RING
        val zRe = specRe[slot]
        val zIm = specIm[slot]
        if (chCount == 1) {
            for (j in 0..half) {
                val g = gain[j]
                workRe[j] = zRe[j] * g
                workIm[j] = zIm[j] * g
            }
            // 실수 신호의 스펙트럼은 켤레 대칭
            for (j in 1 until half) {
                workRe[n - j] = workRe[j]
                workIm[n - j] = -workIm[j]
            }
            fft.run(workRe, workIm, inverse = true)
            val acc = ola[0]
            for (i in 0 until n) acc[i] += workRe[i] * window[i]
        } else {
            // 실수 게인을 좌우에 똑같이 걸므로 G·(L + i·R)을 역변환 1회로 합성한다(실수부=L, 허수부=R)
            val g0 = gain[0]
            workRe[0] = zRe[0] * g0
            workIm[0] = zIm[0] * g0
            for (j in 1 until half) {
                val g = gain[j]
                val nj = n - j
                workRe[j] = zRe[j] * g
                workIm[j] = zIm[j] * g
                workRe[nj] = zRe[nj] * g
                workIm[nj] = zIm[nj] * g
            }
            val gh = gain[half]
            workRe[half] = zRe[half] * gh
            workIm[half] = zIm[half] * gh
            fft.run(workRe, workIm, inverse = true)
            val olaL = ola[0]
            val olaR = ola[1]
            for (i in 0 until n) {
                val w = window[i]
                olaL[i] += workRe[i] * w
                olaR[i] += workIm[i] * w
            }
        }
        // 앞 세 홉은 스트림 시작 전의 0 구간이라 내보내지 않는다
        if (c >= BLOCK / HOP - 1) {
            if (chCount == 2) {
                val olaL = ola[0]
                val olaR = ola[1]
                for (i in 0 until hop) {
                    val p = i shl 1
                    ilace[p] = olaL[i] * OLA_SCALE
                    ilace[p + 1] = olaR[i] * OLA_SCALE
                }
            } else {
                val acc = ola[0]
                for (i in 0 until hop) ilace[i] = acc[i] * OLA_SCALE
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

    companion object {
        const val BLOCK = 4096
        const val HOP = 1024
        /** 시간축 중간값이 현재 프레임 뒤로 보는 프레임 수 */
        const val LOOKAHEAD = 12
        /**
         * 넣은 프레임 수보다 출력이 늦는 양. 선읽기 [LOOKAHEAD]홉에 한 블록을 더한 값이며,
         * 이만큼 넣은 뒤로는 넣은 만큼 항상 꺼낼 수 있다.
         */
        const val LATENCY_FRAMES = LOOKAHEAD * HOP + BLOCK
        /**
         * 스트림을 곡 중간에서 시작할 때 원하는 지점보다 이만큼 앞에서부터 넣으면, 그 지점의 출력이
         * 처음부터 이어서 처리한 것과 같아진다(시간 중간값과 OLA가 모두 실제 신호로 채워진다).
         * 시작점은 [HOP]의 배수로 맞출 것 — 프레임 격자가 달라지면 값도 달라진다.
         */
        const val PREROLL_FRAMES = (LOOKAHEAD + BLOCK / HOP - 1) * HOP

        private const val MAG_RING = 2 * LOOKAHEAD + 1
        private const val SPEC_RING = LOOKAHEAD + 1
        private const val STAT_RING = LOOKAHEAD + 2
        private const val MAX_HALF_F = 15
        private const val STAT_HALF_F = 2
        private const val OLA_SCALE = 0.5f
        private const val EPS = 1e-20f

        // (Hz, 값) 쌍. 로그 주파수축에서 선형 보간하고 양끝 바깥은 끝값을 쓴다
        private val HALF_T = doubleArrayOf(250.0, 12.0, 500.0, 4.0)
        private val HALF_F = doubleArrayOf(150.0, 3.0, 800.0, MAX_HALF_F.toDouble())
        private val DRUM_BETA = doubleArrayOf(100.0, 1.4, 180.0, 0.8, 500.0, 0.5, 1500.0, 0.4, 3000.0, 0.5, 6000.0, 1.2)
        private val BASS_BETA = doubleArrayOf(120.0, 0.6, 250.0, 1.0)
        private const val BASS_HZ = 200.0
        private const val VOCAL_LOW_HZ = 250.0
        private const val GUITAR_LOW_HZ = 150.0
        private const val GUITAR_HIGH_HZ = 8000.0

        /** 감쇠 램프 시작 유사도: 강도 0(부드럽게) ~ 1(강하게) */
        private const val VOCAL_THR_SOFT = 0.6
        private const val VOCAL_THR_HARD = -0.4
        /** 완전 중앙(sim=1)에서의 최대 감쇠 깊이(dB): 강도 0 ~ 1 */
        private const val VOCAL_DEPTH_SOFT_DB = 12.0
        private const val VOCAL_DEPTH_HARD_DB = 40.0

        /** 이 유사도 아래는 전부 사이드로 보고, 위쪽 값부터는 중앙으로 보고 남긴다 */
        private const val GUITAR_SIM_LO = 0.75f
        private const val GUITAR_SIM_HI = 0.98f
        private const val GUITAR_BETA2 = 0.36f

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
}
