package com.bandmr.app.data

import com.bandmr.app.separation.Tier
import com.bandmr.app.separation.withStemMutation
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SongDeletionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 10_000)
    fun `스템 삭제 후 취소되어도 캐시와 DB 행까지 삭제한다`() = runBlocking {
        val stems = temp.newFolder("stems")
        File(stems, "vocals.wav").writeBytes(byteArrayOf(1, 2))
        val cache = temp.newFile("mix.wav")
        val song = song(stems)
        val dao = RecordingSongDao(song)
        val deletingRow = CompletableDeferred<Unit>()
        val finishDelete = CompletableDeferred<Unit>()
        dao.beforeDelete = {
            deletingRow.complete(Unit)
            finishDelete.await()
        }
        val task = launch(Dispatchers.Default) {
            withContext(Dispatchers.IO) {
                deleteSong(song, dao, temp.root) { cache.delete() }
            }
        }
        try {
            deletingRow.await()
            assertFalse(stems.exists())
            assertFalse(cache.exists())
            assertNotNull(dao.row)
            task.cancel()
            finishDelete.complete(Unit)
            task.join()
            assertTrue(task.isCancelled)
            assertNull(dao.row)
        } finally {
            finishDelete.complete(Unit)
            task.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `스템 변경 락 대기 중 취소되면 파일과 DB 행을 보존한다`() = runBlocking {
        val stems = temp.newFolder("stems")
        val vocal = File(stems, "vocals.wav").apply { writeBytes(byteArrayOf(1, 2)) }
        val cache = temp.newFile("mix.wav")
        val song = song(stems)
        val dao = RecordingSongDao(song)
        val locked = CompletableDeferred<Unit>()
        val unlock = CompletableDeferred<Unit>()
        val mutation = launch(Dispatchers.IO) {
            withStemMutation {
                locked.complete(Unit)
                unlock.await()
            }
        }
        try {
            locked.await()
            // UNDISPATCHED로 시작해 삭제 요청이 락에서 대기한 뒤에 취소한다.
            val deletion = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                deleteSong(song, dao, temp.root) { cache.delete() }
            }
            deletion.cancelAndJoin()
            assertArrayEquals(byteArrayOf(1, 2), vocal.readBytes())
            assertTrue(cache.exists())
            assertEquals(song, dao.row)
        } finally {
            unlock.complete(Unit)
            mutation.join()
        }
    }

    @Test(timeout = 10_000)
    fun `미분리 곡도 캐시와 DB 행을 삭제한다`() = runBlocking {
        val song = song(null)
        val dao = RecordingSongDao(song)
        val cache = temp.newFile("mix.wav")
        withContext(Dispatchers.IO) {
            deleteSong(song, dao, temp.root) { cache.delete() }
        }
        assertFalse(cache.exists())
        assertNull(dao.row)
    }

    @Test
    fun `임포트 롤백은 다운로드 원본을 남기고 캐시와 등록을 삭제한다`() = runBlocking {
        val sources = temp.newFolder("sources")
        val source = File(sources, "video.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val song = song(null).copy(uri = "file://${source.absolutePath}")
        val dao = RecordingSongDao(song)
        val cache = temp.newFile("mix.wav")
        withContext(Dispatchers.IO) {
            deleteSong(song, dao, sources, keepSource = true) { cache.delete() }
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), source.readBytes())
        assertFalse(cache.exists())
        assertNull(dao.row)
    }

    @Test
    fun `등록 당시 미분리여도 삭제 시점에 완료된 스템까지 정리한다`() = runBlocking {
        val original = song(null)
        val stems = temp.newFolder("completed-stems")
        File(stems, "vocals.wav").writeBytes(byteArrayOf(1, 2))
        val dao = RecordingSongDao(original.copy(stemsDir = stems.absolutePath, separatedTier = Tier.DEMUCS_6.id))
        val cache = temp.newFile("mix.wav")
        withContext(Dispatchers.IO) {
            deleteSong(original, dao, temp.root) { cache.delete() }
        }
        assertFalse(stems.exists())
        assertFalse(cache.exists())
        assertNull(dao.row)
    }

    @Test
    fun `다른 곡이 쓰지 않는 로컬 파일은 읽기 권한을 반납한다`() = runBlocking {
        val song = song(null)
        val released = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            deleteSong(song, RecordingSongDao(song), temp.root, releaseSourceAccess = { released += it }) {}
        }
        assertEquals(listOf("content://test/song"), released)
    }

    @Test
    fun `같은 파일을 쓰는 곡이 남아 있으면 읽기 권한을 유지한다`() = runBlocking {
        val song = song(null)
        val dao = RecordingSongDao(song).apply { others = listOf(song.copy(id = 2L)) }
        val released = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            deleteSong(song, dao, temp.root, releaseSourceAccess = { released += it }) {}
        }
        assertTrue(released.isEmpty())
        assertNull(dao.row)
    }

    @Test
    fun `유튜브 원본은 권한 반납 대상이 아니다`() = runBlocking {
        val sources = temp.newFolder("sources")
        val source = File(sources, "video.m4a").apply { writeBytes(byteArrayOf(1)) }
        val song = song(null).copy(uri = "file://${source.absolutePath}")
        val released = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            deleteSong(song, RecordingSongDao(song), sources, keepSource = true, releaseSourceAccess = { released += it }) {}
        }
        assertTrue(released.isEmpty())
    }

    private fun song(stems: File?) = Song(
        id = 1L,
        title = "test",
        uri = "content://test/song",
        durationMs = 1_000L,
        separatedTier = if (stems != null) Tier.DEMUCS_6.id else null,
        stemsDir = stems?.absolutePath,
    )

    private class RecordingSongDao(var row: Song?) : SongDao {
        var beforeDelete: suspend () -> Unit = {}
        var others: List<Song> = emptyList()

        override fun observeAll() = flowOf(listOfNotNull(row))
        override fun observe(id: Long) = flowOf(row?.takeIf { it.id == id })
        override suspend fun getAllOnce() = listOfNotNull(row) + others
        override suspend fun get(id: Long) = row?.takeIf { it.id == id }
        override suspend fun delete(song: Song) {
            beforeDelete()
            if (row?.id == song.id) row = null
        }

        override suspend fun insert(song: Song): Long = error("unused")
        override suspend fun newestId(): Long? = error("unused")
        override suspend fun updateTitle(id: Long, title: String): Unit = error("unused")
        override suspend fun updateStemLevels(id: Long, packed: Long): Unit = error("unused")
        override suspend fun updateSemitones(id: Long, semitones: Int): Unit = error("unused")
        override suspend fun updateSpeed(id: Long, speed: Float): Unit = error("unused")
        override suspend fun updateLoop(id: Long, startMs: Long?, endMs: Long?): Unit = error("unused")
        override suspend fun updateSeparation(id: Long, tier: String, dir: String): Unit = error("unused")
        override suspend fun clearAllSeparation(): Unit = error("unused")
    }
}
