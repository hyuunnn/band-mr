package com.bandmr.app.rehearsal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal val roomHostSlot = RoomHostSlot()

internal enum class RoomHostPhase { OPENING, OPEN, CLOSING }

internal data class RoomHostStatus(val songTitle: String, val phase: RoomHostPhase)

/** 이 폰에서 방을 여는 작업부터 소켓과 핫스팟 정리가 끝날 때까지 한 곡만 호스트한다. */
internal class RoomHostSlot {
    private val current = MutableStateFlow<RoomHostStatus?>(null)
    val status = current.asStateFlow()

    suspend fun withRoom(songTitle: String, block: suspend (updatePhase: (RoomHostPhase) -> Unit) -> Unit) {
        val opening = RoomHostStatus(songTitle, RoomHostPhase.OPENING)
        if (!current.compareAndSet(null, opening)) {
            throw RoomNetworkException("이 폰의 합주방을 닫은 뒤 다시 시도해 주세요.")
        }
        try {
            block { phase -> current.value = opening.copy(phase = phase) }
        } finally {
            current.value = null
        }
    }
}
