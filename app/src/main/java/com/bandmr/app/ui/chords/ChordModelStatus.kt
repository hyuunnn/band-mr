package com.bandmr.app.ui.chords

import com.bandmr.app.chords.ChordModel
import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.separation.ModelState

/**
 * 선택 모델 상태나 모델 전환에 맞춰 이전 오류 상태를 지울지 판정한다.
 * - `ModelUnavailable`: 다른 모델로 바뀌거나 설치 완료(`Ready`)되면 지우고, 확인·다운로드 중에는 취소·실패 시 복원할 수 있게 보존한다.
 * - `Failed`(모델 특정): 다른 모델로 바뀌거나 해당 모델이 미설치·다운로드 중·다운로드 실패 상태가 되면 즉시 지운다.
 */
internal fun shouldClearChordError(
    status: ChordStatus?,
    selectedModel: ChordModel,
    modelState: ModelState?,
): Boolean = when (status) {
    is ChordStatus.ModelUnavailable -> status.model != selectedModel || modelState == ModelState.Ready
    is ChordStatus.Failed -> status.model != null && (
        status.model != selectedModel ||
            modelState == ModelState.NotDownloaded ||
            modelState is ModelState.Downloading ||
            modelState is ModelState.Failed
        )
    else -> false
}

/** 다른 모델에서 발생한 분석 실패 문구는 선택 모델 로딩 중이나 전환 직후 즉시 숨긴다. */
internal fun visibleChordFailureMessage(
    status: ChordStatus?,
    selectedModel: ChordModel?,
): String? {
    val failed = status as? ChordStatus.Failed ?: return null
    if (failed.model != null && failed.model != selectedModel) return null
    return failed.message
}

/** 확인·다운로드·설치 중에는 숨기고, 미설치·실패 상태에서는 현재 선택 모델의 미설치 오류 안내만 보여 준다. */
internal fun visibleChordModelError(
    status: ChordStatus?,
    selectedModel: ChordModel,
    modelState: ModelState?,
): ChordStatus.ModelUnavailable? =
    (status as? ChordStatus.ModelUnavailable)
        ?.takeIf { it.model == selectedModel }
        ?.takeUnless {
            modelState == ModelState.Ready ||
                modelState == ModelState.Checking ||
                modelState is ModelState.Downloading
        }
