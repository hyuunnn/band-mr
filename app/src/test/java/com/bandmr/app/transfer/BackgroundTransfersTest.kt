package com.bandmr.app.transfer

import com.bandmr.app.chords.ChordModel
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.Tier
import com.bandmr.app.youtube.ImportState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundTransfersTest {

    @After
    fun tearDown() {
        BackgroundTransfers.onTaskStarted = null
    }

    @Test
    fun `작업마다 FGS 시작을 요청하고 끝나거나 실패하거나 취소되면 수를 되돌린다`() = runTest(UnconfinedTestDispatcher()) {
        var starts = 0
        BackgroundTransfers.onTaskStarted = { starts++ }
        val gate = CompletableDeferred<Unit>()

        val running = launch { BackgroundTransfers.keepAlive { gate.await() } }
        val cancelled = launch { BackgroundTransfers.keepAlive { CompletableDeferred<Unit>().await() } }
        assertEquals(2, BackgroundTransfers.active.value)
        assertEquals(2, starts)

        cancelled.cancel()
        assertEquals(1, BackgroundTransfers.active.value)
        val failure = runCatching { BackgroundTransfers.keepAlive { error("boom") } }
        assertTrue(failure.isFailure)
        assertEquals(1, BackgroundTransfers.active.value)

        gate.complete(Unit)
        running.join()
        assertEquals(0, BackgroundTransfers.active.value)
        assertEquals(3, starts)
    }

    @Test
    fun `FGS 시작이 거부돼도 작업은 진행하고 수를 되돌린다`() = runTest {
        BackgroundTransfers.onTaskStarted = { throw SecurityException("background") }
        assertEquals(7, BackgroundTransfers.keepAlive { 7 })
        assertEquals(0, BackgroundTransfers.active.value)
    }

    @Test
    fun `알림은 진행 중인 작업을 요약한다`() {
        val idle = Tier.entries.associateWith<Tier, ModelState> { ModelState.Ready }
        assertEquals(
            TransferNotice("유튜브 곡 추가", "곡 · 42%", 42),
            transferNotice(ImportState.Downloading("곡", 0.425f, 10), idle),
        )
        assertEquals(
            TransferNotice("유튜브 곡 추가", "곡 · 3 MB", null),
            transferNotice(ImportState.Downloading("곡", null, 3L * 1024 * 1024), idle),
        )

        val tier = Tier.entries.first()
        val downloading = idle + (tier to ModelState.Downloading(0.5f))
        assertEquals(
            TransferNotice("${tier.label} 모델 다운로드", "50%", 50),
            transferNotice(ImportState.Done, downloading),
        )
        val both = transferNotice(ImportState.Resolving, downloading)
        assertEquals("다운로드 2건 진행 중", both.title)
        assertNull(both.percent)
        assertEquals(
            TransferNotice("${BeatModel.FINAL.label} BPM 모델 다운로드", "75%", 75),
            transferNotice(ImportState.Idle, idle, beatModels = mapOf(BeatModel.FINAL to ModelState.Downloading(0.75f))),
        )
        assertEquals(
            TransferNotice("${ChordModel.BTC_LARGE.label} 코드 모델 다운로드", "60%", 60),
            transferNotice(ImportState.Idle, idle, chordModels = mapOf(ChordModel.BTC_LARGE to ModelState.Downloading(0.60f))),
        )
        val sepAndChord = transferNotice(
            ImportState.Idle,
            downloading,
            chordModels = mapOf(ChordModel.BTC_LARGE to ModelState.Downloading(0.30f)),
        )
        assertEquals("다운로드 2건 진행 중", sepAndChord.title)
        assertNull(sepAndChord.percent)
        val sepAndBeat = transferNotice(
            ImportState.Idle,
            downloading,
            beatModels = mapOf(BeatModel.SMALL to ModelState.Downloading(0.25f)),
        )
        assertEquals("다운로드 2건 진행 중", sepAndBeat.title)
        assertNull(sepAndBeat.percent)
        assertEquals(
            TransferNotice("WAV 내보내기", "파일을 저장하는 중…", null),
            transferNotice(ImportState.Idle, idle, exporting = true),
        )
        val mixed = transferNotice(ImportState.Idle, downloading, exporting = true)
        assertEquals("작업 2건 진행 중", mixed.title)
        assertNull(mixed.percent)
        assertEquals("작업 준비 중", transferNotice(ImportState.Idle, idle).title)
    }
}
