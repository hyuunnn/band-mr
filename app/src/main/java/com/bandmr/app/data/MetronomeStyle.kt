package com.bandmr.app.data

/** 플레이어 메트로놈 시각화 스타일. */
enum class MetronomeStyle(val id: String, val label: String, val description: String) {
    PENDULUM("pendulum", "진자", "클래식 메트로놈처럼 추가 좌우로 흔들려요"),
    TIMELINE("timeline", "타임라인 바", "커서가 왼쪽에서 오른쪽으로 이동하며 4박 눈금을 타격해요"),
    LAMP("lamp", "비트 램프", "4박 램프가 박마다 번쩍이며 멀리서도 또렷하게 보여요"),
    BOUNCE("bounce", "바운스 볼", "공이 4박 지점을 포물선으로 튀며 착지 타이밍을 알려줘요");

    companion object {
        fun fromId(id: String?): MetronomeStyle = entries.firstOrNull { it.id == id } ?: PENDULUM
    }
}
