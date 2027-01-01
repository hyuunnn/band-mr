package com.bandmr.app.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

class ChordEntryTest {

    @Test
    fun `코드 카드 동작은 로딩·분석·모델·오류 상태에 따라 하나만 고른다`() {
        assertEquals(
            ChordEntryAction.Cancel,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = true,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = true,
            ),
        )
        assertEquals(
            ChordEntryAction.None,
            chordEntryAction(
                chordsLoaded = false,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = false,
            ),
        )
        assertEquals(
            ChordEntryAction.None,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = true,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = false,
            ),
        )
        assertEquals(
            ChordEntryAction.Settings,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = true,
                missingModel = false,
                hasError = false,
                analyzed = true,
            ),
        )
        assertEquals(
            ChordEntryAction.Settings,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = true,
                hasError = false,
                analyzed = false,
            ),
        )
        assertEquals(
            ChordEntryAction.Retry,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = true,
                analyzed = true,
            ),
        )
        assertEquals(
            ChordEntryAction.Analyze,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = false,
            ),
        )
        assertEquals(
            ChordEntryAction.Reanalyze,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = true,
            ),
        )
    }
}
