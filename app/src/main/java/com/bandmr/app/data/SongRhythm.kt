package com.bandmr.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "song_rhythm",
    foreignKeys = [ForeignKey(
        entity = Song::class,
        parentColumns = ["id"],
        childColumns = ["songId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class SongRhythm(
    @PrimaryKey val songId: Long,
    val beatPositions: ByteArray?,
    val manualBpm: Double?,
    val anchorFrame: Long?,
    val clickEnabled: Boolean,
    val countInBeats: Int,
    val clickVolume: Int,
    val analyzedModel: String? = null,
)

@Dao
interface SongRhythmDao {
    @Query("SELECT * FROM song_rhythm WHERE songId = :songId")
    fun observe(songId: Long): Flow<SongRhythm?>

    @Query("SELECT beatPositions FROM song_rhythm WHERE songId = :songId")
    suspend fun beatPositions(songId: Long): ByteArray?

    @Query("SELECT analyzedModel FROM song_rhythm WHERE songId = :songId AND beatPositions IS NOT NULL")
    suspend fun analyzedModel(songId: Long): String?

    // 곡이 아직 있을 때만 만들고, 분석과 화면 조작이 겹쳐도 기존 설정을 보존한다.
    @Query("""
        INSERT OR IGNORE INTO song_rhythm (songId, clickEnabled, countInBeats, clickVolume)
        SELECT id, 0, 0, 60 FROM songs WHERE id = :songId
    """)
    suspend fun ensureSong(songId: Long)

    @Query(
        "UPDATE song_rhythm SET beatPositions = :positions, analyzedModel = :modelId, " +
            "manualBpm = NULL, anchorFrame = NULL WHERE songId = :songId",
    )
    suspend fun saveAnalysis(songId: Long, positions: ByteArray, modelId: String)

    @Query("UPDATE song_rhythm SET manualBpm = :bpm, anchorFrame = :anchor WHERE songId = :songId")
    suspend fun setManualTempo(songId: Long, bpm: Double?, anchor: Long?)

    @Query("UPDATE song_rhythm SET clickEnabled = :enabled WHERE songId = :songId")
    suspend fun setClickEnabled(songId: Long, enabled: Boolean)

    @Query("UPDATE song_rhythm SET countInBeats = :beats WHERE songId = :songId")
    suspend fun setCountIn(songId: Long, beats: Int)

    @Query("UPDATE song_rhythm SET clickVolume = :volume WHERE songId = :songId")
    suspend fun setClickVolume(songId: Long, volume: Int)
}
