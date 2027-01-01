package com.bandmr.app.data

import androidx.room.ColumnInfo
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
    val downbeatPositions: ByteArray? = null,
    @ColumnInfo(defaultValue = "1")
    val subdivision: Int = DEFAULT_SUBDIVISION,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SongRhythm) return false
        return songId == other.songId &&
            beatPositions.contentEquals(other.beatPositions) &&
            manualBpm == other.manualBpm &&
            anchorFrame == other.anchorFrame &&
            clickEnabled == other.clickEnabled &&
            countInBeats == other.countInBeats &&
            clickVolume == other.clickVolume &&
            analyzedModel == other.analyzedModel &&
            downbeatPositions.contentEquals(other.downbeatPositions) &&
            subdivision == other.subdivision
    }

    override fun hashCode(): Int {
        var result = songId.hashCode()
        result = 31 * result + (beatPositions?.contentHashCode() ?: 0)
        result = 31 * result + (manualBpm?.hashCode() ?: 0)
        result = 31 * result + (anchorFrame?.hashCode() ?: 0)
        result = 31 * result + clickEnabled.hashCode()
        result = 31 * result + countInBeats
        result = 31 * result + clickVolume
        result = 31 * result + (analyzedModel?.hashCode() ?: 0)
        result = 31 * result + (downbeatPositions?.contentHashCode() ?: 0)
        result = 31 * result + subdivision
        return result
    }

    companion object {
        const val DEFAULT_CLICK_VOLUME = 60
        const val DEFAULT_SUBDIVISION = 1
    }
}

@Dao
interface SongRhythmDao {
    @Query("SELECT * FROM song_rhythm WHERE songId = :songId")
    fun observe(songId: Long): Flow<SongRhythm?>

    @Query("SELECT * FROM song_rhythm WHERE songId = :songId")
    suspend fun get(songId: Long): SongRhythm?

    // 곡이 아직 있을 때만 만들고, 분석과 화면 조작이 겹쳐도 기존 설정을 보존한다.
    @Query("""
        INSERT OR IGNORE INTO song_rhythm (songId, clickEnabled, countInBeats, clickVolume, subdivision)
        SELECT id, 0, 0, ${SongRhythm.DEFAULT_CLICK_VOLUME}, ${SongRhythm.DEFAULT_SUBDIVISION} FROM songs WHERE id = :songId
    """)
    suspend fun ensureSong(songId: Long)

    @Query(
        "UPDATE song_rhythm SET beatPositions = :positions, downbeatPositions = :downbeats, " +
            "analyzedModel = :modelId, manualBpm = NULL, anchorFrame = NULL WHERE songId = :songId",
    )
    suspend fun saveAnalysis(songId: Long, positions: ByteArray, downbeats: ByteArray, modelId: String)

    @Query("UPDATE song_rhythm SET manualBpm = :bpm, anchorFrame = :anchor WHERE songId = :songId")
    suspend fun setManualTempo(songId: Long, bpm: Double?, anchor: Long?)

    @Query("UPDATE song_rhythm SET clickEnabled = :enabled WHERE songId = :songId")
    suspend fun setClickEnabled(songId: Long, enabled: Boolean)

    @Query("UPDATE song_rhythm SET countInBeats = :beats WHERE songId = :songId")
    suspend fun setCountIn(songId: Long, beats: Int)

    @Query("UPDATE song_rhythm SET clickVolume = :volume WHERE songId = :songId")
    suspend fun setClickVolume(songId: Long, volume: Int)

    @Query("UPDATE song_rhythm SET subdivision = :subdivision WHERE songId = :songId")
    suspend fun setSubdivision(songId: Long, subdivision: Int)
}
