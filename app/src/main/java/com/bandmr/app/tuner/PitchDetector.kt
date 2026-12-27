package com.bandmr.app.tuner

import com.bandmr.app.audio.Fft
import kotlin.math.sqrt

/**
 * FFT 가속 MPM(McLeod Pitch Method / NSDF) 기반 단음 피치 검출기.
 *
 * 4096샘플 창(8192 제로패딩 FFT)으로 선형 자기상관을 O(N log N)에 계산한다.
 * 48kHz에서도 최대 lag 2048(~23.4Hz)까지 커버하므로 5현 베이스 B0(30.87Hz)·Drop A0(27.5Hz)부터
 * 기타 하이 프렛(2000Hz 이상)까지 옥타브 오판정 없이 검출할 수 있다.
 *
 * 단일 스레드(오디오 캡처 스레드)에서 재사용할 수 있도록 내부 버퍼를 미리 할당한다.
 */
class PitchDetector(
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val windowSize: Int = DEFAULT_WINDOW_SIZE,
    val minFrequencyHz: Double = MIN_FREQUENCY_HZ,
    val maxFrequencyHz: Double = MAX_FREQUENCY_HZ,
    val rmsThreshold: Float = DEFAULT_RMS_THRESHOLD,
    val clarityThreshold: Float = DEFAULT_CLARITY_THRESHOLD,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(windowSize >= 512 && (windowSize and (windowSize - 1)) == 0) {
            "windowSize must be a power of two >= 512"
        }
    }

    private val fftSize = windowSize * 2
    private val fft = Fft(fftSize)
    private val centered = FloatArray(windowSize)
    private val fftRe = FloatArray(fftSize)
    private val fftIm = FloatArray(fftSize)
    private val prefixSq = DoubleArray(windowSize + 1)
    private val nsdf = FloatArray(windowSize / 2 + 1)
    private val peakLags = IntArray(windowSize / 4 + 1)
    private val peakVals = FloatArray(windowSize / 4 + 1)

    private val minLag: Int = (sampleRate / maxFrequencyHz).toInt().coerceAtLeast(2)
    private val maxLag: Int = (sampleRate / minFrequencyHz).toInt().coerceAtMost(windowSize / 2 - 2)

    data class Detection(
        val frequencyHz: Double?,
        val clarity: Float,
        val rms: Float,
    )

    /**
     * 정규화(-1f..1f)된 모노 PCM 창에서 기본 주파수(Hz), 신뢰도(0..1), 입력 RMS를 계산한다.
     * 입력 길이는 [windowSize] 이상이어야 한다.
     */
    fun detect(samples: FloatArray, offset: Int = 0): Detection {
        require(offset >= 0 && offset + windowSize <= samples.size) {
            "samples length insufficient for windowSize=$windowSize at offset=$offset"
        }

        // 1) DC 오프셋 제거 + RMS 계산
        var sum = 0.0
        for (i in 0 until windowSize) {
            sum += samples[offset + i]
        }
        val mean = (sum / windowSize).toFloat()

        var energySum = 0.0
        prefixSq[0] = 0.0
        for (i in 0 until windowSize) {
            val v = samples[offset + i] - mean
            centered[i] = v
            energySum += v * v
            prefixSq[i + 1] = energySum
        }
        val rms = sqrt(energySum / windowSize).toFloat()
        if (rms < rmsThreshold || energySum <= 1e-12) {
            return Detection(frequencyHz = null, clarity = 0f, rms = rms)
        }

        // 2) 제로패딩 FFT로 선형 자기상관 r(tau) 계산
        for (i in 0 until windowSize) {
            fftRe[i] = centered[i]
            fftIm[i] = 0f
        }
        for (i in windowSize until fftSize) {
            fftRe[i] = 0f
            fftIm[i] = 0f
        }
        fft.run(fftRe, fftIm, inverse = false)
        for (i in 0 until fftSize) {
            val r = fftRe[i]
            val im = fftIm[i]
            fftRe[i] = r * r + im * im
            fftIm[i] = 0f
        }
        fft.run(fftRe, fftIm, inverse = true)

        // 3) NSDF(tau) = 2 * r(tau) / m(tau)
        // m(tau) = sum_{j=0}^{W-1-tau} x[j]^2 + sum_{j=tau}^{W-1} x[j]^2
        val totalSq = prefixSq[windowSize]
        val nsdfLimit = (maxLag + 1).coerceAtMost(nsdf.size - 1)
        nsdf[0] = 1f
        for (tau in 1..nsdfLimit) {
            val m = prefixSq[windowSize - tau] + (totalSq - prefixSq[tau])
            nsdf[tau] = if (m > 1e-12) ((2.0 * fftRe[tau]) / m).toFloat().coerceIn(-1f, 1f) else 0f
        }

        // 4) MPM 키 피크 탐색: 첫 음수 교차 이후 각 양의 로브에서 최대값을 수집
        var tau = 1
        while (tau < nsdfLimit && nsdf[tau] > 0f) {
            tau++
        }
        while (tau < nsdfLimit && nsdf[tau] <= 0f) {
            tau++
        }

        var maxPeakVal = 0f
        var peakCount = 0

        while (tau < nsdfLimit) {
            var bestLag = tau
            var bestVal = nsdf[tau]
            while (tau < nsdfLimit && nsdf[tau] > 0f) {
                if (nsdf[tau] > bestVal) {
                    bestVal = nsdf[tau]
                    bestLag = tau
                }
                tau++
            }
            if (
                bestLag in minLag..maxLag &&
                bestVal > 0f &&
                nsdf[bestLag] >= nsdf[bestLag - 1] &&
                nsdf[bestLag] >= nsdf[bestLag + 1] &&
                peakCount < peakLags.size
            ) {
                peakLags[peakCount] = bestLag
                peakVals[peakCount] = bestVal
                peakCount++
                if (bestVal > maxPeakVal) maxPeakVal = bestVal
            }
            while (tau < nsdfLimit && nsdf[tau] <= 0f) {
                tau++
            }
        }

        if (peakCount == 0 || maxPeakVal < clarityThreshold) {
            return Detection(frequencyHz = null, clarity = maxPeakVal, rms = rms)
        }

        // 전체 최고 피크의 K배 이상인 첫 피크를 기본 주기로 선택 (배음/서브하모닉 오판정 방지)
        val cutoff = maxPeakVal * PEAK_CUTOFF_RATIO
        var chosenLag = -1
        var chosenClarity = 0f
        for (i in 0 until peakCount) {
            if (peakVals[i] >= cutoff) {
                chosenLag = peakLags[i]
                chosenClarity = peakVals[i]
                break
            }
        }
        if (chosenLag <= 0 || chosenClarity < clarityThreshold) {
            return Detection(frequencyHz = null, clarity = chosenClarity, rms = rms)
        }

        // 5) 포물선 보간으로 서브샘플 정밀도 확보
        val refinedLag = parabolicInterpolate(nsdf, chosenLag)
        if (refinedLag <= 0.0) {
            return Detection(frequencyHz = null, clarity = chosenClarity, rms = rms)
        }
        val freq = sampleRate / refinedLag
        if (freq < minFrequencyHz || freq > maxFrequencyHz) {
            return Detection(frequencyHz = null, clarity = chosenClarity, rms = rms)
        }
        return Detection(frequencyHz = freq, clarity = chosenClarity, rms = rms)
    }

    private fun parabolicInterpolate(array: FloatArray, index: Int): Double {
        if (index <= 0 || index >= array.lastIndex) return index.toDouble()
        val y0 = array[index - 1].toDouble()
        val y1 = array[index].toDouble()
        val y2 = array[index + 1].toDouble()
        val denom = y0 - 2.0 * y1 + y2
        if (denom >= -1e-12) return index.toDouble()
        val shift = (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5)
        return index + shift
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_WINDOW_SIZE = 4096
        const val MIN_FREQUENCY_HZ = 24.0
        const val MAX_FREQUENCY_HZ = 2_200.0
        const val DEFAULT_RMS_THRESHOLD = 0.008f
        const val DEFAULT_CLARITY_THRESHOLD = 0.72f

        /** MPM 피크 선택 비율. 0.90~0.93이 저음 배음과 옥타브 안정성 균형이 좋다. */
        private const val PEAK_CUTOFF_RATIO = 0.90f
    }
}
