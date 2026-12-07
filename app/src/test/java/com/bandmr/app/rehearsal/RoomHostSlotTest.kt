package com.bandmr.app.rehearsal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomHostSlotTest {
    @Test
    fun `방을 준비 중이거나 열려 있거나 정리 중에는 다른 곡을 열 수 없다`() = runTest {
        val slot = RoomHostSlot()
        val finishOpening = CompletableDeferred<Unit>()
        val finishClosing = CompletableDeferred<Unit>()
        val firstRoom = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.withRoom("첫 번째 곡") { updatePhase ->
                try {
                    finishOpening.await()
                    updatePhase(RoomHostPhase.OPEN)
                    awaitCancellation()
                } finally {
                    updatePhase(RoomHostPhase.CLOSING)
                    withContext(NonCancellable) { finishClosing.await() }
                }
            }
        }
        try {
            assertEquals(RoomHostStatus("첫 번째 곡", RoomHostPhase.OPENING), slot.status.value)
            assertSecondRoomRejected(slot)

            finishOpening.complete(Unit)
            assertEquals("첫 번째 곡", slot.status.first { it?.phase == RoomHostPhase.OPEN }?.songTitle)
            assertSecondRoomRejected(slot)

            firstRoom.cancel()
            assertEquals("첫 번째 곡", slot.status.first { it?.phase == RoomHostPhase.CLOSING }?.songTitle)
            assertSecondRoomRejected(slot)
        } finally {
            finishClosing.complete(Unit)
            firstRoom.cancelAndJoin()
        }
        assertNull(slot.status.value)
        slot.withRoom("두 번째 곡") { assertEquals("두 번째 곡", slot.status.value?.songTitle) }
        assertNull(slot.status.value)
    }

    @Test
    fun `방 열기에 실패하면 다음 곡을 열 수 있다`() = runTest {
        val slot = RoomHostSlot()
        val failure = RoomNetworkException("핫스팟 연결 실패")
        assertSame(failure, runCatching { slot.withRoom("첫 번째 곡") { throw failure } }.exceptionOrNull())
        assertNull(slot.status.value)
        slot.withRoom("두 번째 곡") { assertEquals(RoomHostPhase.OPENING, slot.status.value?.phase) }
    }

    private suspend fun assertSecondRoomRejected(slot: RoomHostSlot) {
        val result = runCatching { slot.withRoom("두 번째 곡") { error("다른 곡을 열어서는 안 된다") } }
        assertTrue(result.exceptionOrNull() is RoomNetworkException)
    }
}
