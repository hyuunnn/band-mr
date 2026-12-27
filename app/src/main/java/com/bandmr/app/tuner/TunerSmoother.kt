package com.bandmr.app.tuner

import kotlin.math.abs

/**
 * 실시간 피치 검출 결과를 상용 튜너처럼 부드럽고 흔들림 없이 안정화한다.
 *
 * - 최근 5프레임 중앙값으로 단발성 옥타브 튐·어택 노이즈를 제거
 * - 음정이 연속될 때는 EMA로 바늘을 부드럽게 이동시키고, 다른 음으로 크게 넘어가면 즉시 점프
 * - 무음으로 돌아가도 [signalHoldMs] 동안 마지막 표시를 유지해 읽기 편하게 함
 * - 프리셋 모드에서 목표 줄 정음(±[TunerTheory.IN_TUNE_CENTS])이 [tunedHoldMs] 유지되면 완료 마킹
 */
class TunerSmoother(
    private val signalHoldMs: Long = 700L,
    private val tunedHoldMs: Long = 420L,
    private val emaAlpha: Double = 0.28,
) {
    private val history = DoubleArray(MEDIAN_WINDOW)
    private var historyCount = 0
    private var historyIndex = 0
    private val scratch = DoubleArray(MEDIAN_WINDOW)

    private var smoothedHz: Double? = null
    private var lastValidMs: Long = Long.MIN_VALUE

    private var inTuneStartMs: Long = Long.MIN_VALUE
    private var inTuneTargetStringNumber: Int? = null
    private var lastTriggeredStringNumber: Int? = null

    data class Target(
        val stringNumber: Int,
        val frequencyHz: Double,
    )

    data class Output(
        /** 현재 유효한 신호가 들어오고 있는지(홀드 중이면 false) */
        val active: Boolean,
        val frequencyHz: Double?,
        /** 프리셋 모드에서 이번에 정음 완료 조건을 충족한 줄 번호 */
        val newlyTunedStringNumber: Int?,
    )

    fun reset() {
        historyCount = 0
        historyIndex = 0
        smoothedHz = null
        lastValidMs = Long.MIN_VALUE
        resetInTuneHold()
    }

    fun resetInTuneHold() {
        inTuneStartMs = Long.MIN_VALUE
        inTuneTargetStringNumber = null
        lastTriggeredStringNumber = null
    }

    fun update(
        detectedHz: Double?,
        nowMs: Long,
        targetStringNumber: Int? = null,
        targetHz: Double? = null,
    ): Output = update(
        detectedHz = detectedHz,
        nowMs = nowMs,
        resolveTarget = if (targetStringNumber != null && targetHz != null) {
            { Target(targetStringNumber, targetHz) }
        } else {
            null
        },
    )

    /**
     * [resolveTarget]은 스무딩된 주파수(`smoothedHz`)를 받아 목표 줄과 기준 주파수를 결정한다.
     * 단발성 옥타브 스파이크가 들어와도 스무딩된 주파수 기준으로 목표 줄을 유지해 정음 홀드가 끊기지 않는다.
     */
    fun update(
        detectedHz: Double?,
        nowMs: Long,
        resolveTarget: ((smoothedHz: Double) -> Target?)?,
    ): Output {
        if (detectedHz == null) {
            inTuneStartMs = Long.MIN_VALUE
            inTuneTargetStringNumber = null
            val held = smoothedHz != null && lastValidMs != Long.MIN_VALUE && (nowMs - lastValidMs) <= signalHoldMs
            if (!held) {
                smoothedHz = null
                historyCount = 0
                historyIndex = 0
                lastTriggeredStringNumber = null
            }
            return Output(
                active = false,
                frequencyHz = if (held) smoothedHz else null,
                newlyTunedStringNumber = null,
            )
        }

        lastValidMs = nowMs

        // 급격한 음정 이동(> 85센트)이 두 프레임 연속 오면 새 음으로 간주하고 버퍼 초기화
        val prev = smoothedHz
        if (prev != null && abs(TunerTheory.centsBetween(detectedHz, prev)) > JUMP_RESET_CENTS) {
            // 직전 샘플도 이미 멀리 뛰었는지 확인 (1프레임짜리 옥타브 스파이크는 무시)
            val prevSample = if (historyCount > 0) history[(historyIndex + MEDIAN_WINDOW - 1) % MEDIAN_WINDOW] else null
            if (prevSample != null && abs(TunerTheory.centsBetween(detectedHz, prevSample)) < 60f) {
                historyCount = 0
                historyIndex = 0
                smoothedHz = null
                inTuneStartMs = Long.MIN_VALUE
                inTuneTargetStringNumber = null
            }
        }

        history[historyIndex] = detectedHz
        historyIndex = (historyIndex + 1) % MEDIAN_WINDOW
        if (historyCount < MEDIAN_WINDOW) historyCount++

        val median = computeMedian()
        val current = smoothedHz
        val next = if (current == null || abs(TunerTheory.centsBetween(median, current)) > JUMP_RESET_CENTS) {
            median
        } else {
            current + emaAlpha * (median - current)
        }
        smoothedHz = next

        var newlyTuned: Int? = null
        val target = resolveTarget?.invoke(next)
        if (target != null && target.frequencyHz > 0.0) {
            val centsFromTarget = TunerTheory.centsBetween(next, target.frequencyHz)
            if (abs(centsFromTarget) <= TunerTheory.IN_TUNE_CENTS) {
                if (inTuneTargetStringNumber != target.stringNumber) {
                    inTuneTargetStringNumber = target.stringNumber
                    inTuneStartMs = nowMs
                } else if (
                    inTuneStartMs != Long.MIN_VALUE &&
                    (nowMs - inTuneStartMs) >= tunedHoldMs &&
                    lastTriggeredStringNumber != target.stringNumber
                ) {
                    lastTriggeredStringNumber = target.stringNumber
                    newlyTuned = target.stringNumber
                }
            } else {
                inTuneStartMs = Long.MIN_VALUE
                inTuneTargetStringNumber = null
                if (lastTriggeredStringNumber == target.stringNumber && abs(centsFromTarget) > TunerTheory.IN_TUNE_CENTS * 2.5f) {
                    lastTriggeredStringNumber = null
                }
            }
        } else {
            inTuneStartMs = Long.MIN_VALUE
            inTuneTargetStringNumber = null
        }

        return Output(
            active = true,
            frequencyHz = next,
            newlyTunedStringNumber = newlyTuned,
        )
    }

    private fun computeMedian(): Double {
        for (i in 0 until historyCount) scratch[i] = history[i]
        scratch.sort(0, historyCount)
        return scratch[historyCount / 2]
    }

    companion object {
        private const val MEDIAN_WINDOW = 5
        private const val JUMP_RESET_CENTS = 85f
    }
}
