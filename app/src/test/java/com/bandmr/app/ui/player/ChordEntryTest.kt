package com.bandmr.app.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun `분석 저장 후 Room 방출 전까지는 완료 대기로 보고 중복 분석 시작을 막는다`() {
        // 저장 성공(에포크 증가)했지만 새 song_chords 행이 아직 관찰되지 않은 짧은 구간
        assertTrue(isChordCommitPending(completedEpoch = 1L, chordsLoaded = true, analyzed = false))
        // 아직 코드 행을 불러오지 못한 상태는 로딩 안내에 맡긴다
        assertFalse(isChordCommitPending(completedEpoch = 1L, chordsLoaded = false, analyzed = false))
        // 분석 전이거나 이미 새 행이 도착해 분석 완료가 관찰된 경우
        assertFalse(isChordCommitPending(completedEpoch = 0L, chordsLoaded = true, analyzed = false))
        assertFalse(isChordCommitPending(completedEpoch = 1L, chordsLoaded = true, analyzed = true))
    }
}
