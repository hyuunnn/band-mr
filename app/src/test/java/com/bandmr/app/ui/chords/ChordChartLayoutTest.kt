package com.bandmr.app.ui.chords

import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.chords.ChordAlignment
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.chords.ChordQuality
import com.bandmr.app.chords.ChordSegment
import com.bandmr.app.chords.ChordStatus
import com.bandmr.app.chords.ChordSymbol
import com.bandmr.app.chords.pruneModelErrors
import com.bandmr.app.separation.ModelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChordChartLayoutTest {

    @Test
    fun `그리드 열 수는 좁은 폭이나 큰 글꼴 배율에서 1열로 전환하고 일반 화면은 2열을 유지한다`() {
        // 일반 360dp 세로 (그리드 328dp)
        assertEquals(2, chordGridColumns(gridWidthDp = 328f, fontScale = 1.0f))
        assertEquals(2, chordGridColumns(gridWidthDp = 328f, fontScale = 1.15f))
        assertEquals(1, chordGridColumns(gridWidthDp = 328f, fontScale = 1.5f))

        // 좁은 320dp 세로 (그리드 288dp)
        assertEquals(2, chordGridColumns(gridWidthDp = 288f, fontScale = 1.0f))
        assertEquals(1, chordGridColumns(gridWidthDp = 288f, fontScale = 1.2f))

        // 520dp 가로 분할 (우측 그리드 ~252dp) -> 1열
        assertEquals(1, chordGridColumns(gridWidthDp = 252f, fontScale = 1.0f))

        // 780dp 와이드 가로 분할 (우측 그리드 ~387dp) -> 기본 2열, 1.5x에서 1열
        assertEquals(2, chordGridColumns(gridWidthDp = 387f, fontScale = 1.0f))
        assertEquals(1, chordGridColumns(gridWidthDp = 387f, fontScale = 1.5f))
    }

    @Test
    fun `충분한 뷰포트에서는 직전 행을 문맥으로 두고 좁은 뷰포트에서는 활성 마디 행을 최상단에 맞춘다`() {
        val rowH = 62
        val gap = 8
        val margin = 16

        // 여유 있는 세로 뷰포트(350px >= 2*62 + 8 + 16 = 148px): 5번 마디(3행) -> 2행 시작(2번)으로 정렬
        assertEquals(2, chordAutoScrollTarget(5, columns = 2, viewportEndPx = 350, rowHeightPx = rowH, rowSpacingPx = gap, bottomMarginPx = margin))
        // 정렬 후 5번 마디 위치: offset = 62 + 8 = 70, bottom = 132 <= 350 - 16
        assertTrue(isMeasureComfortablyVisible(itemTopPx = 70, itemHeightPx = rowH, viewportEndPx = 350, bottomMarginPx = margin))

        // 분할화면 좁은 뷰포트(135px < 148px): 5번 마디 -> 자기 행 시작(4번)으로 정렬
        assertEquals(4, chordAutoScrollTarget(5, columns = 2, viewportEndPx = 135, rowHeightPx = rowH, rowSpacingPx = gap, bottomMarginPx = margin))
        // 정렬 후 같은 행의 4번·5번 마디 모두 offset = 0, bottom = 62 <= 135 - 16 -> 재스크롤 반복 없음
        assertTrue(isMeasureComfortablyVisible(itemTopPx = 0, itemHeightPx = rowH, viewportEndPx = 135, bottomMarginPx = margin))
        // 다음 행(6번 마디)은 offset = 70, bottom = 132 > 135 - 16(119) -> 스크롤 트리거
        assertFalse(isMeasureComfortablyVisible(itemTopPx = 70, itemHeightPx = rowH, viewportEndPx = 135, bottomMarginPx = margin))

        // 1열 모드에서도 동일하게 동작
        assertEquals(4, chordAutoScrollTarget(5, columns = 1, viewportEndPx = 350, rowHeightPx = rowH, rowSpacingPx = gap, bottomMarginPx = margin))
        assertEquals(5, chordAutoScrollTarget(5, columns = 1, viewportEndPx = 135, rowHeightPx = rowH, rowSpacingPx = gap, bottomMarginPx = margin))
    }

    @Test
    fun `셀 하나보다 작은 극단 뷰포트에서도 최상단 정렬된 마디는 반복 스크롤하지 않는다`() {
        assertTrue(isMeasureComfortablyVisible(itemTopPx = 0, itemHeightPx = 62, viewportEndPx = 50, bottomMarginPx = 16))
        assertFalse(isMeasureComfortablyVisible(itemTopPx = 10, itemHeightPx = 62, viewportEndPx = 50, bottomMarginPx = 16))
        assertFalse(isMeasureComfortablyVisible(itemTopPx = -4, itemHeightPx = 62, viewportEndPx = 300, bottomMarginPx = 16))
    }

    @Test
    fun `상단 키 표기는 추천 카포를 버튼 없이 키 뒤 글자로 덧붙인다`() {
        assertEquals("키 F♯ Major · 추천 카포 6", keyHeaderLabel("F♯ Major", 6))
        assertEquals("키 C Major", keyHeaderLabel("C Major", null))
        assertEquals("추천 카포 5", keyHeaderLabel(null, 5))
        assertNull(keyHeaderLabel(null, null))
    }

    @Test
    fun `상단 실음 코드 표기는 카포 적용 중에만 코드만 보여주고 카포 값을 반복하지 않는다`() {
        assertEquals("실음 G♯m7", soundingChordLabel(capo = 6, soundingChordName = "G♯m7"))
        assertEquals("실음 F♯sus4", soundingChordLabel(capo = 1, soundingChordName = "F♯sus4"))
        // 카포 0이면 모양 코드 = 실음 코드라서 생략한다.
        assertNull(soundingChordLabel(capo = 0, soundingChordName = "G♯m7"))
        // 코드 없음(N.C.) 구간이나 미입력이면 표기하지 않는다.
        assertNull(soundingChordLabel(capo = 6, soundingChordName = null))
        assertNull(soundingChordLabel(capo = 0, soundingChordName = null))
    }

    @Test
    fun `하단 컨트롤은 360dp 이상에서 스텝과 가운데 리셋 48dp를 지키고 좁은 화면에서는 스텝만 줄인다`() {
        assertEquals(48f, chordControlStepWidthDp(360f, hasBack = false), 0.01f)
        assertEquals(48f, chordControlStepWidthDp(520f, hasBack = true), 0.01f)
        assertEquals(38f, chordControlStepWidthDp(320f, hasBack = false), 0.01f)

        val pillWidth360 = (360f - 16f - 8f - 48f) / 2f
        assertEquals(48f, pillWidth360 - 2f * chordControlStepWidthDp(360f, hasBack = false), 0.01f)
        val pillWidth320 = (320f - 16f - 8f - 48f) / 2f
        assertEquals(48f, pillWidth320 - 2f * chordControlStepWidthDp(320f, hasBack = false), 0.01f)
    }

    @Test
    fun `BPM 안내는 측정 중이면 측정 중 상태를, 로딩 후 미분석이면 미분석 안내를 보여 준다`() {
        assertEquals(ChordBpmNotice.None, chordBpmNotice(hasBpmAnalysis = true, rhythmLoaded = true, measuring = false))
        assertEquals(ChordBpmNotice.None, chordBpmNotice(hasBpmAnalysis = false, rhythmLoaded = false, measuring = false))
        assertEquals(ChordBpmNotice.Missing, chordBpmNotice(hasBpmAnalysis = false, rhythmLoaded = true, measuring = false))
        assertEquals(ChordBpmNotice.Measuring, chordBpmNotice(hasBpmAnalysis = false, rhythmLoaded = true, measuring = true))
        assertEquals(ChordBpmNotice.Measuring, chordBpmNotice(hasBpmAnalysis = true, rhythmLoaded = true, measuring = true))
        assertEquals(ChordBpmNotice.Measuring, chordBpmNotice(hasBpmAnalysis = false, rhythmLoaded = false, measuring = true))
    }

    @Test
    fun `코드 모델 오류는 선택 모델 설치 완료 또는 다른 모델 전환 시 지우고 확인·다운로드 중에는 보존한다`() {
        val missingBtc = ChordStatus.ModelUnavailable(ChordModel.BTC_LARGE)
        val missingEnsemble = ChordStatus.ModelUnavailable(ChordModel.ENSEMBLE)
        val failedEnsemble = ChordStatus.Failed("분석 실패", ChordModel.ENSEMBLE)
        val failedGeneric = ChordStatus.Failed("공통 오류")
        assertTrue(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, ModelState.Ready))
        assertTrue(shouldClearChordError(missingEnsemble, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertTrue(shouldClearChordError(failedEnsemble, ChordModel.BTC_LARGE, ModelState.Ready))
        assertFalse(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, ModelState.Ready))
        assertFalse(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, ModelState.Checking))
        assertFalse(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, null))
        assertTrue(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, ModelState.NotDownloaded))
        assertTrue(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, ModelState.Downloading(0.3f)))
        assertTrue(shouldClearChordError(failedEnsemble, ChordModel.ENSEMBLE, ModelState.Failed("다운로드 실패")))
        assertFalse(shouldClearChordError(failedGeneric, ChordModel.BTC_LARGE, ModelState.Ready))
        assertFalse(shouldClearChordError(failedGeneric, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertFalse(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, ModelState.Checking))
        assertFalse(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, ModelState.Downloading(0.4f)))
        assertFalse(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertFalse(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, ModelState.Failed("다운로드 실패")))
        assertFalse(shouldClearChordError(missingBtc, ChordModel.BTC_LARGE, null))
        assertFalse(shouldClearChordError(null, ChordModel.BTC_LARGE, ModelState.Ready))

        assertNull(visibleChordFailureMessage(failedEnsemble, ChordModel.BTC_LARGE))
        assertNull(visibleChordFailureMessage(failedEnsemble, null))
        assertEquals("분석 실패", visibleChordFailureMessage(failedEnsemble, ChordModel.ENSEMBLE))
        assertEquals("공통 오류", visibleChordFailureMessage(failedGeneric, ChordModel.BTC_LARGE))
        assertEquals("공통 오류", visibleChordFailureMessage(failedGeneric, null))

        // 모델 삭제·재설치 시 해당 모델의 Failed·ModelUnavailable만 제거하고 Analyzing·타 모델·공통 오류는 보존한다
        val statusMap: Map<Long, ChordStatus> = mapOf(
            1L to failedEnsemble,
            2L to missingEnsemble,
            3L to ChordStatus.Failed("BTC 오류", ChordModel.BTC_LARGE),
            4L to failedGeneric,
            5L to ChordStatus.Analyzing(ChordModel.ENSEMBLE, 0.5f),
        )
        val pruned = pruneModelErrors(statusMap, setOf(ChordModel.ENSEMBLE))
        assertEquals(setOf(3L, 4L, 5L), pruned.keys)
    }

    @Test
    fun `코드 모델 미설치 배너는 현재 선택 모델의 미설치·실패 상태에서만 보이고 다른 모델 오류는 숨긴다`() {
        val missingBtc = ChordStatus.ModelUnavailable(ChordModel.BTC_LARGE)
        val missingEnsemble = ChordStatus.ModelUnavailable(ChordModel.ENSEMBLE)
        assertEquals(missingBtc, visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertEquals(missingBtc, visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, ModelState.Failed("네트워크 오류")))
        assertEquals(missingBtc, visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, null))
        assertNull(visibleChordModelError(missingEnsemble, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertNull(visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, ModelState.Checking))
        assertNull(visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, ModelState.Downloading(0.4f)))
        assertNull(visibleChordModelError(missingBtc, ChordModel.BTC_LARGE, ModelState.Ready))
        assertNull(visibleChordModelError(ChordStatus.Failed("분석 실패"), ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertNull(visibleChordModelError(ChordStatus.Analyzing(ChordModel.BTC_LARGE, 0.5f), ChordModel.BTC_LARGE, ModelState.NotDownloaded))
        assertNull(visibleChordModelError(null, ChordModel.BTC_LARGE, ModelState.NotDownloaded))
    }

    @Test
    fun `buildMeasureChordRuns는 다중 코드 마디의 각 블럭 시작 프레임과 박 번호를 정확히 묶는다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 120 BPM, 0.5s/beat
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        val gOverBId = ChordSymbol(7, ChordQuality.MAJ, bass = 11).id
        val am7Id = ChordSymbol(9, ChordQuality.MIN7).btcId
        val total = beat * 8L
        val segments = listOf(
            ChordSegment(0L, beat * 2L, cId),
            ChordSegment(beat * 2L, beat * 3L, gOverBId),
            ChordSegment(beat * 3L, beat * 4L, am7Id),
            ChordSegment(beat * 4L, total, cId),
        )
        val measures = ChordAlignment.buildMeasures(segments, total, BeatGrid.manual(120.0, 0L))
        val runs = buildMeasureChordRuns(measures[0], semitones = 0, capo = 0, preferFlats = false)

        assertEquals(
            listOf(
                MeasureChordRun(startIdx = 0, span = 2, startFrame = 0L, firstBeat = 1, lastBeat = 2, label = "C"),
                MeasureChordRun(startIdx = 2, span = 1, startFrame = beat * 2L, firstBeat = 3, lastBeat = 3, label = "G/B"),
                MeasureChordRun(startIdx = 3, span = 1, startFrame = beat * 3L, firstBeat = 4, lastBeat = 4, label = "Am7"),
            ),
            runs,
        )
        for (run in runs) {
            val packed = ChordAlignment.locateSlotPacked(measures, run.startFrame)
            assertEquals(0, (packed ushr 32).toInt())
            assertEquals(run.startIdx, packed.toInt())
        }
    }

    @Test
    fun `buildMeasureChordRuns는 픽업 마디에서 슬롯 인덱스가 아닌 실제 beatInBar 기준 박 번호를 사용한다`() {
        val beat = PIPELINE_SAMPLE_RATE / 2L // 120 BPM, 0.5s/beat
        val gId = ChordSymbol(7, ChordQuality.MAJ).btcId
        val dId = ChordSymbol(2, ChordQuality.MAJ).btcId
        val cId = ChordSymbol(0, ChordQuality.MAJ).btcId
        // 4/4박자에서 첫 다운비트가 2박(1.0s) 뒤에 오는 2박 픽업(3박·4박)
        val pickupAnchor = beat * 2L
        val total = pickupAnchor + beat * 4L
        val segments = listOf(
            ChordSegment(0L, beat, gId),
            ChordSegment(beat, pickupAnchor, dId),
            ChordSegment(pickupAnchor, total, cId),
        )
        val measures = ChordAlignment.buildMeasures(segments, total, BeatGrid.manual(120.0, pickupAnchor))
        val pickupRuns = buildMeasureChordRuns(measures[0], semitones = 0, capo = 0, preferFlats = false)

        assertEquals(
            listOf(
                MeasureChordRun(startIdx = 0, span = 1, startFrame = 0L, firstBeat = 3, lastBeat = 3, label = "G"),
                MeasureChordRun(startIdx = 1, span = 1, startFrame = beat, firstBeat = 4, lastBeat = 4, label = "D"),
            ),
            pickupRuns,
        )
    }
}
