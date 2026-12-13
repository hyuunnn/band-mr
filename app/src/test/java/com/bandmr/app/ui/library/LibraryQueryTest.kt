package com.bandmr.app.ui.library

import com.bandmr.app.data.LibrarySort
import com.bandmr.app.data.Song
import com.bandmr.app.separation.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.Collator
import java.util.Locale

class LibraryQueryTest {

    @Test
    fun blankQueryKeepsEverySong() {
        val songs = listOf(song(1, "가"), song(2, "나"))
        assertEquals(songs, songsMatchingQuery(songs, "  "))
    }

    @Test
    fun queryMatchesTitleIgnoringCaseAndSurroundingSpace() {
        val songs = listOf(
            song(1, "Monday Kiz"),
            song(2, "박재정"),
            song(3, "monday night"),
        )
        assertEquals(listOf(1L, 3L), songsMatchingQuery(songs, "  monday ").map { it.id })
    }

    @Test
    fun separatedCountIsAmongMatchesOnly() {
        val songs = listOf(
            song(1, "Monday", separated = true),
            song(2, "Monday live", separated = false),
            song(3, "다른 곡", separated = true),
        )
        val matched = songsMatchingQuery(songs, "monday")
        assertEquals(2, matched.size)
        assertEquals(1, matched.count { it.isSeparated })
    }

    @Test
    fun `최신순은 받은 순서를 그대로 두고 오래된순은 뒤집는다`() {
        // 목록은 최근 추가순으로 들어온다.
        val songs = listOf(song(3, "다"), song(2, "가"), song(1, "나"))
        assertEquals(listOf(3L, 2L, 1L), sortedSongs(songs, LibrarySort.RECENT).map { it.id })
        assertEquals(listOf(1L, 2L, 3L), sortedSongs(songs, LibrarySort.OLDEST).map { it.id })
    }

    @Test
    fun `이름순은 대소문자를 가리지 않고 같은 이름은 최근 추가순을 유지한다`() {
        val korean = Collator.getInstance(Locale.KOREAN)
        val songs = listOf(song(5, "banana"), song(4, "Zebra"), song(3, "나비"), song(2, "apple"), song(1, "가을"))
        val titles = sortedSongs(songs, LibrarySort.TITLE, korean).map { it.title }
        // 글자 코드순이면 Zebra가 apple보다 앞에 온다.
        assertEquals(listOf("apple", "banana", "Zebra"), titles.filter { it[0] < '가' })
        assertEquals(listOf("가을", "나비"), titles.filter { it[0] >= '가' })

        // 같은 영상을 다시 추가한 곡처럼 이름이 같으면 받은 순서(최근 추가순)대로 둔다.
        val sameName = listOf(song(9, "곡"), song(8, "곡"), song(7, "곡"))
        assertEquals(listOf(9L, 8L, 7L), sortedSongs(sameName, LibrarySort.TITLE, korean).map { it.id })
    }

    @Test
    fun `추가한 곡은 목록에 나타난 뒤 그 자리로 옮기고 가려졌으면 옮기지 않는다`() {
        val before = listOf(song(2, "나"), song(1, "가"))
        val after = listOf(song(3, "다")) + before
        val added = Reveal(3)
        assertNull(revealIndex(added, before, before))
        assertEquals(2, revealIndex(added, after, sortedSongs(after, LibrarySort.OLDEST)))
        // 그 사이 검색어를 넣어 새 곡이 가려졌으면 요청을 버린다.
        assertEquals(-1, revealIndex(added, after, songsMatchingQuery(after, "가")))
    }

    @Test
    fun `이름을 바꾼 곡은 새 이름이 반영된 뒤 자리가 바뀌었을 때만 옮긴다`() {
        val korean = Collator.getInstance(Locale.KOREAN)
        val before = listOf(song(3, "다"), song(2, "나"), song(1, "가"))
        val after = listOf(song(3, "다"), song(2, "나"), song(1, "라"))
        val renamed = Reveal(1, "라", fromIndex = 0)
        // 이전 이름으로 보이는 동안에는 기다린다. 바로 옮기면 옛 자리로 간다.
        assertNull(revealIndex(renamed, before, sortedSongs(before, LibrarySort.TITLE, korean)))
        assertEquals(2, revealIndex(renamed, after, sortedSongs(after, LibrarySort.TITLE, korean)))
        // 최신순처럼 자리가 그대로면 옮기지 않는다.
        assertEquals(-1, revealIndex(Reveal(1, "라", fromIndex = 2), after, after))
        // 새 이름이 검색어에 걸리지 않아 가려지면 따라가지 않는다.
        assertEquals(-1, revealIndex(renamed, after, songsMatchingQuery(after, "가")))
    }

    private fun song(id: Long, title: String, separated: Boolean = false) = Song(
        id = id,
        title = title,
        uri = "file://x",
        durationMs = 1_000,
        separatedTier = if (separated) Tier.DEMUCS_4.id else null,
        stemsDir = if (separated) "/stems/$id" else null,
    )
}
