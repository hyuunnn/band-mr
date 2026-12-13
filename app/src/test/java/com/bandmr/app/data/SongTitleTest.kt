package com.bandmr.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SongTitleTest {
    @Test
    fun `곡 이름은 앞뒤 공백을 떼고 줄바꿈을 한 칸으로 줄인다`() {
        assertEquals("여름 연습곡 (+2키)", songTitleOrNull("  여름 연습곡\n(+2키) "))
        assertEquals("Monday Kiz", songTitleOrNull("Monday \t Kiz"))
    }

    @Test
    fun `글자가 남지 않는 이름은 받지 않는다`() {
        assertNull(songTitleOrNull(""))
        assertNull(songTitleOrNull(" \n\t "))
    }

    @Test
    fun `긴 이름은 상한에서 자른다`() {
        val title = songTitleOrNull("가".repeat(MAX_SONG_TITLE_LENGTH - 1) + " 나다")
        assertEquals("가".repeat(MAX_SONG_TITLE_LENGTH - 1), title)
    }
}
