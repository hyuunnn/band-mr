package com.bandmr.app.separation

/**
 * 포그라운드 서비스 진행 알림의 게시 빈도를 제한한다.
 *
 * 코드 분석은 짧은 시간에 많은 추론 청크를 처리하며 청크마다 알림을 갱신하면
 * Android의 패키지당 알림 게시 한도(5회/초)에 걸려 일부 갱신이 버려지고 바인더 호출·로그가 낭비된다.
 * UI 진행률(`SepBus`·`ChordStatus`)과 웨이크락 갱신은 이 제한을 거치지 않고 그대로 매 청크 반영한다.
 *
 * 규칙:
 * - 첫 알림, 작업 제목 변경, 진행률 감소(새 작업), 100% 도달은 즉시 게시
 * - 진행률 0%에서는 작업 시작 단계의 [text]가 바뀔 때만 즉시 게시하고, 같은 문구의 0% 청크는 간격을 따른다
 * - 그 외에는 [minIntervalMs] 간격으로만 게시하며, 버려진 호출은 다음 기준 시각을 미루지 않는다
 * - 알림 제거·취소·서비스 종료는 이 클래스를 거치지 않는다
 *
 * 호출자는 모든 메서드를 같은 잠금 안에서 호출해야 한다.
 */
internal class NotificationThrottle(private val minIntervalMs: Long) {
    private var lastEmitMs = 0L
    private var lastTitle: String? = null
    private var lastText: String? = null
    private var lastPct = -1

    fun reset() {
        lastEmitMs = 0L
        lastTitle = null
        lastText = null
        lastPct = -1
    }

    fun shouldEmit(title: String, text: String, pct: Int, nowMs: Long): Boolean {
        val clamped = pct.coerceIn(0, 100)
        val zeroStageChanged = clamped == 0 && lastText != text
        val force = lastTitle == null ||
            lastTitle != title ||
            clamped < lastPct ||
            zeroStageChanged ||
            (clamped >= 100 && lastPct < 100) ||
            nowMs < lastEmitMs
        if (!force && nowMs - lastEmitMs < minIntervalMs) return false
        lastEmitMs = nowMs
        lastTitle = title
        lastText = text
        lastPct = clamped
        return true
    }
}
