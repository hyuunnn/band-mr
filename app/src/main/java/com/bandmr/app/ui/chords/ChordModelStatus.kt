package com.bandmr.app.ui.chords

import com.bandmr.app.chords.ChordModel
import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.separation.ModelState

/** 미설치 오류는 선택 모델이 설치 완료되거나 다른 모델로 바뀌었을 때 지운다. 확인·다운로드 중에는 취소·실패 시 복원할 수 있게 보존한다. */
internal fun shouldClearModelUnavailableError(
    status: ChordStatus?,
    selectedModel: ChordModel,
    modelState: ModelState?,
): Boolean {
    val unavailable = status as? ChordStatus.ModelUnavailable ?: return false
    return unavailable.model != selectedModel || modelState == ModelState.Ready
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
