package com.bandmr.app.data

import com.bandmr.app.Locator

/** 라이브러리 목록 과다 스크롤 방지용 표시명 상한 */
internal const val MAX_SONG_TITLE_LENGTH = 120

private val whitespaceRun = Regex("\\s+")

/** 입력한 곡 이름을 한 줄로 다듬는다. 글자가 남지 않으면 null. */
internal fun songTitleOrNull(input: String): String? =
    input.replace(whitespaceRun, " ").trim().take(MAX_SONG_TITLE_LENGTH).trim().ifEmpty { null }

/** 재생 중인 곡이면 알림·잠금화면 제목도 함께 바꾼다. 호출은 메인 스레드에서 한다. */
internal suspend fun renameSong(songId: Long, title: String) {
    Locator.songDao.updateTitle(songId, title)
    Locator.playerController.renameCurrent(songId, title)
}
