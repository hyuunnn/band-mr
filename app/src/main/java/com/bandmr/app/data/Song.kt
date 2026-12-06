package com.bandmr.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "songs")
data class Song(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val uri: String,
    val durationMs: Long,
    val addedAt: Long = System.currentTimeMillis(),
    /**
     * 체크된(제거할) 스템 비트마스크. 0.1.17까지는 볼륨 저장 때 함께 썼고, 지금은 읽거나 쓰지 않는다.
     * 재생·내보내기는 [stemGainsPacked]에서 마스크를 만든다.
     * 사용자 DB(v4)에 컬럼이 있어 스키마를 맞추려고 남겨 둔다. 지우려면 DB 버전을 올리고
     * 테이블을 다시 만드는 마이그레이션이 필요하다.
     */
    val muteMask: Int = 0,
    /**
     * 스템별 유지 퍼센트(0..100) 패킹. 하위 바이트부터 Stem.entries 순서.
     * AI ON 믹서·AI OFF 체크의 단일 기준값. 기본은 전부 100.
     */
    val stemGainsPacked: Long = Stem.DEFAULT_PACKED,
    /** -12 ~ +12 반음 */
    val semitones: Int = 0,
    /** 재생 속도. 0.25 ~ 2.0 (0.05 단위), 기본 1.0 (원곡) */
    val speed: Float = 1f,
    /** A-B 반복 시작(ms). null이면 미지정 */
    val loopStartMs: Long? = null,
    /** A-B 반복 끝(ms). 둘 다 있고 0.5초 이상이면 반복 */
    val loopEndMs: Long? = null,
    /** 분리 완료 모델 ID. null이면 미분리 */
    val separatedTier: String? = null,
    /** 분리된 스템 wav가 있는 디렉터리 */
    val stemsDir: String? = null,
) {
    /** AI 분리 결과가 존재하여 스템 믹싱이 가능한 상태 */
    val isSeparated: Boolean
        get() = separatedTier != null && stemsDir != null
}
