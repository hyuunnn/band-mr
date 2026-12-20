package com.bandmr.app.data

import com.bandmr.app.transfer.BackgroundTransfers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LocalImportTasksTest {
    @Test
    fun `요청한 화면이 사라져도 곡 추가를 끝내고 재진입에서 완료 상태를 읽는다`() = runTest {
        val tasks = LocalImportTasks(this)
        val screen = CoroutineScope(coroutineContext + Job())
        val decoding = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var added = false
        screen.launch {
            assertTrue(tasks.start {
                decoding.complete(Unit)
                finish.await()
                added = true
            })
        }
        decoding.await()
        screen.cancel()
        assertEquals(LocalImportState.Running, tasks.state.value)
        assertEquals(1, BackgroundTransfers.active.value)
        assertFalse(tasks.start { error("진행 중 중복 추가 금지") })

        finish.complete(Unit)
        runCurrent()
        assertTrue(added)
        assertEquals(LocalImportState.Done, tasks.state.value)
        assertEquals(0, BackgroundTransfers.active.value)

        tasks.consume(LocalImportState.Done)
        assertEquals(LocalImportState.Idle, tasks.state.value)
    }

    @Test
    fun `실패 상태는 오류를 전달하고 소비하면 비워지며 진행 중 상태는 건드리지 않는다`() = runTest {
        val errors = mutableListOf<Exception>()
        val tasks = LocalImportTasks(this) { errors += it }
        assertTrue(tasks.start { throw IOException("corrupt audio") })
        runCurrent()
        assertEquals(LocalImportState.Failed, tasks.state.value)
        assertEquals(1, errors.size)

        tasks.consume(LocalImportState.Done)
        assertEquals(LocalImportState.Failed, tasks.state.value)
        tasks.consume(LocalImportState.Failed)
        assertEquals(LocalImportState.Idle, tasks.state.value)

        val hold = CompletableDeferred<Unit>()
        assertTrue(tasks.start { hold.await() })
        assertEquals(LocalImportState.Running, tasks.state.value)
        tasks.consume(LocalImportState.Running)
        assertEquals(LocalImportState.Running, tasks.state.value)
        hold.complete(Unit)
        runCurrent()
        assertEquals(LocalImportState.Done, tasks.state.value)
    }
}
