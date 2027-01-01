package com.bandmr.app.ui.player

import com.bandmr.app.chords.ChordCommit
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.data.SongChords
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
    fun `분석 결과 저장 중에는 취소 버튼 대신 완료 대기 동작을 고른다`() {
        assertEquals(
            ChordEntryAction.Completing,
            chordEntryAction(
                chordsLoaded = true,
                analyzing = false,
                checkingModel = false,
                downloadingModel = false,
                missingModel = false,
                hasError = false,
                analyzed = true,
                committing = true,
            ),
        )
        // 아직 분석 중이면 완료 대기보다 취소를 우선한다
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
                committing = true,
            ),
        )
    }

    @Test
    fun `분석 저장 후 Room 방출 전까지는 첫 분석과 재분석 모두 완료 대기로 본다`() {
        val blob = byteArrayOf(1, 2, 3)
        val commit = ChordCommit(
            segmentsBlob = blob,
            keyTonic = 0,
            keyIsMinor = false,
            analyzedModel = ChordModel.BTC_LARGE.id,
        )
        fun saved(
            segmentsBlob: ByteArray = blob.copyOf(),
            keyTonic: Int? = 0,
            keyIsMinor: Boolean = false,
            analyzedModel: String = ChordModel.BTC_LARGE.id,
            capo: Int = 0,
        ) = SongChords(
            songId = 1L,
            segmentsBlob = segmentsBlob,
            keyTonic = keyTonic,
            keyIsMinor = keyIsMinor,
            analyzedModel = analyzedModel,
            capo = capo,
        )

        // 커밋 전이거나 아직 코드 행을 불러오지 못한 상태는 로딩/기본 상태에 맡긴다
        assertFalse(isChordCommitPending(commit = null, chordsLoaded = true, saved = null))
        assertFalse(isChordCommitPending(commit = commit, chordsLoaded = false, saved = null))
        // 첫 분석: 저장 완료 후 새 행이 아직 관찰되지 않은 짧은 구간
        assertTrue(isChordCommitPending(commit = commit, chordsLoaded = true, saved = null))
        // 새 행이 도착하면 대기 해제(카포 값은 분석 결과와 무관)
        assertFalse(isChordCommitPending(commit = commit, chordsLoaded = true, saved = saved(capo = 4)))
        // 재분석: 기존 행과 새 커밋이 다르면 Room 방출 전까지 계속 대기
        val old = saved(segmentsBlob = byteArrayOf(9, 9), keyTonic = 2, keyIsMinor = true, analyzedModel = "old")
        assertTrue(isChordCommitPending(commit = commit, chordsLoaded = true, saved = old))
        assertFalse(isChordCommitPending(commit = commit, chordsLoaded = true, saved = saved()))
        // 코드·키·모델 중 하나라도 다르면 새 행이 아직 반영되지 않은 것으로 본다
        assertTrue(isChordCommitPending(commit, true, saved(segmentsBlob = byteArrayOf(9, 9))))
        assertTrue(isChordCommitPending(commit, true, saved(keyTonic = 5)))
        assertTrue(isChordCommitPending(commit, true, saved(keyTonic = null)))
        assertTrue(isChordCommitPending(commit, true, saved(keyIsMinor = true)))
        assertTrue(isChordCommitPending(commit, true, saved(analyzedModel = "other")))
    }
}
