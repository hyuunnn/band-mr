package com.bandmr.app.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackChangesTest {
    @Test
    fun `재생 중 제목부터 비워도 마지막 재생 상태 변경으로 해제를 관찰한다`() = runTest {
        val playing = MutableStateFlow(true)
        val title = MutableStateFlow<String?>("song")
        val observed = mutableListOf<Pair<String?, Boolean>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            collectPlaybackChanges(playing, title, MutableStateFlow(false), MutableStateFlow(0)) { observed += title.value to playing.value }
        }
        runCurrent()
        title.value = null
        runCurrent()
        assertEquals(null to true, observed.last())
        playing.value = false
        runCurrent()
        assertEquals(null to false, observed.last())
    }

    @Test
    fun `재생부터 멈추거나 두 값을 연달아 비워도 최종 해제를 관찰한다`() = runTest {
        for (separateUpdates in listOf(true, false)) {
            val playing = MutableStateFlow(true)
            val title = MutableStateFlow<String?>("song")
            val observed = mutableListOf<Pair<String?, Boolean>>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                collectPlaybackChanges(playing, title, MutableStateFlow(false), MutableStateFlow(0)) { observed += title.value to playing.value }
            }
            runCurrent()
            playing.value = false
            if (separateUpdates) runCurrent()
            title.value = null
            runCurrent()
            assertEquals(null to false, observed.last())
            observer.cancel()
        }
    }

    @Test
    fun `대기 중인 재생 의도가 해제되면 종료 타이머를 시작할 수 있다`() = runTest {
        val playing = MutableStateFlow(false)
        val title = MutableStateFlow<String?>("song")
        val pending = MutableStateFlow(true)
        val observed = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            collectPlaybackChanges(playing, title, pending, MutableStateFlow(0)) { observed += playing.value || pending.value }
        }
        runCurrent()
        pending.value = false
        runCurrent()
        assertEquals(listOf(true, false), observed)
    }

    @Test
    fun `제목과 재생 상태가 같아도 loadEpoch가 오르면 세션을 다시 갱신한다`() = runTest {
        val playing = MutableStateFlow(false)
        val title = MutableStateFlow<String?>("같은 제목")
        val pending = MutableStateFlow(false)
        val loadEpoch = MutableStateFlow(0)
        var updates = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            collectPlaybackChanges(playing, title, pending, loadEpoch) { updates++ }
        }
        runCurrent()
        assertEquals(1, updates)
        loadEpoch.value = 1
        runCurrent()
        assertEquals(2, updates)
    }
}
