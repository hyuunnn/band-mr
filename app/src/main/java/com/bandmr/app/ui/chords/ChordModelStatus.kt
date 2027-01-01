package com.bandmr.app.ui.chords

import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.separation.ModelState

/** 미설치 오류는 모델 설치가 실제로 끝난 뒤에만 지운다. 확인·다운로드 중에는 취소·실패 시 복원할 수 있게 보존한다. */
internal fun shouldClearModelUnavailableError(modelState: ModelState?): Boolean =
    modelState == ModelState.Ready

/** 확인·다운로드·설치 중에는 숨기고, 미설치·실패 상태에서는 남아 있는 미설치 오류 안내를 보여 준다. */
internal fun visibleChordModelError(
    status: ChordStatus?,
    modelState: ModelState?,
): ChordStatus.ModelUnavailable? =
    (status as? ChordStatus.ModelUnavailable)?.takeUnless {
        modelState == ModelState.Ready ||
            modelState == ModelState.Checking ||
            modelState is ModelState.Downloading
    }
