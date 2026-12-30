package com.bandmr.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.bandmr.app.rhythm.BeatModel
import kotlinx.coroutines.flow.Flow

@Dao
interface SongDao {
    @Query("SELECT * FROM songs ORDER BY addedAt DESC, id DESC")
    fun observeAll(): Flow<List<Song>>

    @Query("SELECT * FROM songs ORDER BY addedAt DESC, id DESC")
    suspend fun getAllOnce(): List<Song>

    @Query("SELECT * FROM songs WHERE id = :id")
    fun observe(id: Long): Flow<Song?>

    @Query("SELECT * FROM songs WHERE id = :id")
    suspend fun get(id: Long): Song?

    /** 가장 최근에 등록한 곡. id는 AUTOINCREMENT라 다시 쓰이지 않는다. */
    @Query("SELECT MAX(id) FROM songs")
    suspend fun newestId(): Long?

    @Insert
    suspend fun insert(song: Song): Long

    @Delete
    suspend fun delete(song: Song)

    // 컬럼별 UPDATE — get→update(copy) 방식 대비. 여러 설정을 겹쳐 저장할 때
    // 먼저 쓴 필드가 날아가는 lost-update를 원천 차단한다
    @Query("UPDATE songs SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: Long, title: String)

    @Query("UPDATE songs SET stemGainsPacked = :packed WHERE id = :id")
    suspend fun updateStemLevels(id: Long, packed: Long)

    @Query("UPDATE songs SET semitones = :semitones WHERE id = :id")
    suspend fun updateSemitones(id: Long, semitones: Int)

    @Query("UPDATE songs SET speed = :speed WHERE id = :id")
    suspend fun updateSpeed(id: Long, speed: Float)

    @Query("UPDATE songs SET loopStartMs = :startMs, loopEndMs = :endMs WHERE id = :id")
    suspend fun updateLoop(id: Long, startMs: Long?, endMs: Long?)

    @Query("UPDATE songs SET separatedTier = :tier, stemsDir = :dir WHERE id = :id")
    suspend fun updateSeparation(id: Long, tier: String, dir: String)

    /**
     * 모든 곡의 분리 표시를 내린다(스템 전체 삭제 시). 한 문장으로 끝내므로 곡 수만큼
     * UPDATE를 돌리지 않는다. [updateSeparation]은 non-null만 받아 해제에 쓸 수 없다.
     */
    @Query("UPDATE songs SET separatedTier = NULL, stemsDir = NULL WHERE separatedTier IS NOT NULL")
    suspend fun clearAllSeparation()
}

@Database(entities = [Song::class, SongRhythm::class, SongChords::class], version = 9, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun songDao(): SongDao
    abstract fun songRhythmDao(): SongRhythmDao
    abstract fun songChordsDao(): SongChordsDao

    companion object {
        private val migration4To5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE song_rhythm (
                        songId INTEGER NOT NULL PRIMARY KEY,
                        beatPositions BLOB,
                        manualBpm REAL,
                        anchorFrame INTEGER,
                        clickEnabled INTEGER NOT NULL,
                        countInBeats INTEGER NOT NULL,
                        clickVolume INTEGER NOT NULL,
                        FOREIGN KEY(songId) REFERENCES songs(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
            }
        }

        private val migration5To6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE song_rhythm ADD COLUMN analyzedModel TEXT")
                db.execSQL(
                    "UPDATE song_rhythm SET analyzedModel = ? WHERE beatPositions IS NOT NULL",
                    arrayOf(BeatModel.SMALL.id),
                )
            }
        }

        private val migration6To7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE song_rhythm ADD COLUMN downbeatPositions BLOB")
            }
        }

        private val migration7To8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE song_rhythm ADD COLUMN subdivision INTEGER NOT NULL DEFAULT 1")
            }
        }

        private val migration8To9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE song_chords (
                        songId INTEGER NOT NULL PRIMARY KEY,
                        segmentsBlob BLOB NOT NULL,
                        keyTonic INTEGER,
                        keyIsMinor INTEGER NOT NULL,
                        analyzedModel TEXT NOT NULL,
                        capo INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(songId) REFERENCES songs(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "bandmr.db")
                .addMigrations(migration4To5, migration5To6, migration6To7, migration7To8, migration8To9)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
