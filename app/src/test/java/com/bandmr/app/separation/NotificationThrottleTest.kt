package com.bandmr.app.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationThrottleTest {

    @Test
    fun `첫 알림은 진행률과 무관하게 항상 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 50%", 50, 1_000L))
    }

    @Test
    fun `간격 안의 진행률 갱신은 버리고 경계에서는 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 10%", 10, 1_000L))
        assertFalse(throttle.shouldEmit("스템 분리 중", "분리 중… 11%", 11, 1_100L))
        assertFalse(throttle.shouldEmit("스템 분리 중", "분리 중… 12%", 12, 1_499L))
        // 버려진 갱신이 기준 시각을 미루지 않아야 1,500ms에 바로 게시된다.
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 13%", 13, 1_500L))
        assertFalse(throttle.shouldEmit("스템 분리 중", "분리 중… 14%", 14, 1_999L))
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 15%", 15, 2_000L))
    }

    @Test
    fun `제목이 바뀌면 간격 안이어도 즉시 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 10%", 10, 1_000L))
        assertTrue(throttle.shouldEmit("코드 분석 중", "분리 중… 10%", 10, 1_010L))
        assertFalse(throttle.shouldEmit("코드 분석 중", "분리 중… 11%", 11, 1_100L))
    }

    @Test
    fun `진행률 0퍼센트에서는 작업 시작 문구가 바뀔 때만 즉시 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "준비 중…", 0, 1_000L))
        assertTrue(throttle.shouldEmit("스템 분리 중", "입력 준비 중…", 0, 1_010L))
        assertFalse(throttle.shouldEmit("스템 분리 중", "입력 준비 중…", 0, 1_020L))
        assertFalse(throttle.shouldEmit("스템 분리 중", "분리 중… 1%", 1, 1_030L))
    }

    @Test
    fun `100퍼센트 도달은 즉시 한 번 게시하고 중복 100퍼센트는 간격을 따른다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 90%", 90, 1_000L))
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 100%", 100, 1_050L))
        assertFalse(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 100%", 100, 1_100L))
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 100%", 100, 1_550L))
    }

    @Test
    fun `진행률이 줄면 새 작업으로 보고 즉시 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 80%", 80, 1_000L))
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 10%", 10, 1_100L))
    }

    @Test
    fun `reset 후에는 같은 제목과 진행률이어도 간격을 기다리지 않고 게시한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 80%", 80, 10_000L))
        throttle.reset()
        assertTrue(throttle.shouldEmit("스템 분리 중", "분리 중… 80%", 80, 10_100L))
    }

    @Test
    fun `빠른 코드 분석 47청크는 세 번만 게시하고 마지막 100퍼센트를 포함한다`() {
        val throttle = NotificationThrottle(500L)
        val emitted = ArrayList<Pair<Long, Int>>()
        // 서비스의 초기 상태(0%, t=0)와 15ms 간격 47개 청크(~705ms)를 모사한다.
        if (throttle.shouldEmit("코드 분석 중", "코드 분석 중…", 0, 0L)) emitted += 0L to 0
        for (i in 1..47) {
            val now = i * 15L
            val pct = i * 100 / 47
            if (throttle.shouldEmit("코드 분석 중", "코드 분석 중… $pct%", pct, now)) {
                emitted += now to pct
            }
        }
        assertEquals(3, emitted.size)
        assertEquals(0, emitted.first().second)
        assertEquals(100, emitted.last().second)
    }

    @Test
    fun `긴 곡의 반복된 0퍼센트 청크는 같은 문구면 한 번만 게시한다`() {
        val throttle = NotificationThrottle(500L)
        val zeroPosts = ArrayList<Long>()
        if (throttle.shouldEmit("코드 분석 중", "코드 분석 중…", 0, 0L)) zeroPosts += 0L
        var finalPct = 0
        for (i in 1..250) {
            val now = i * 15L
            val pct = i * 100 / 250
            val text = "코드 분석 중… $pct%"
            if (throttle.shouldEmit("코드 분석 중", text, pct, now) && pct == 0) zeroPosts += now
            finalPct = pct
        }
        assertEquals(100, finalPct)
        assertEquals(listOf(0L, 15L), zeroPosts)
    }

    @Test
    fun `시계가 뒤로 가도 영구히 막히지 않고 새 기준 시각으로 다시 제한한다`() {
        val throttle = NotificationThrottle(500L)
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 10%", 10, 1_000L))
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 11%", 11, 900L))
        assertFalse(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 12%", 12, 950L))
        assertTrue(throttle.shouldEmit("코드 분석 중", "코드 분석 중… 13%", 13, 1_400L))
    }
}
