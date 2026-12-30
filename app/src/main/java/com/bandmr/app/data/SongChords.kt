package com.bandmr.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import com.bandmr.app.chords.ChordSegment
import com.bandmr.app.chords.ChordSymbol
import com.bandmr.app.chords.MusicalKey
import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.nio.ByteOrder

@Entity(
    tableName = "song_chords",
    foreignKeys = [ForeignKey(
        entity = Song::class,
        parentColumns = ["id"],
        childColumns = ["songId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class SongChords(
    @PrimaryKey val songId: Long,
    val segmentsBlob: ByteArray,
    val keyTonic: Int?,
    val keyIsMinor: Boolean,
    val analyzedModel: String,
    @ColumnInfo(defaultValue = "0")
    val capo: Int = 0,
) {
    fun musicalKey(): MusicalKey? = keyTonic?.takeIf { it in 0..11 }?.let { MusicalKey(it, keyIsMinor) }

    fun decodedSegments(): List<ChordSegment> = ChordSegmentsCodec.decode(segmentsBlob)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SongChords) return false
        return songId == other.songId &&
            segmentsBlob.contentEquals(other.segmentsBlob) &&
            keyTonic == other.keyTonic &&
            keyIsMinor == other.keyIsMinor &&
            analyzedModel == other.analyzedModel &&
            capo == other.capo
    }

    override fun hashCode(): Int {
        var result = songId.hashCode()
        result = 31 * result + segmentsBlob.contentHashCode()
        result = 31 * result + (keyTonic ?: 0)
        result = 31 * result + keyIsMinor.hashCode()
        result = 31 * result + analyzedModel.hashCode()
        result = 31 * result + capo
        return result
    }
}

/**
 * [ChordSegment] 목록의 컴팩트 little-endian 바이너리 직렬화.
 * 포맷: `[version: 1B = 1][count: 4B Int][count × (startFrame: 8B, endFrame: 8B, chordId: 2B)]`
 */
object ChordSegmentsCodec {
    private const val VERSION: Byte = 1
    private const val HEADER_BYTES = 1 + Int.SIZE_BYTES
    private const val RECORD_BYTES = Long.SIZE_BYTES * 2 + Short.SIZE_BYTES

    fun encode(segments: List<ChordSegment>): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES + segments.size * RECORD_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.put(VERSION)
        buf.putInt(segments.size)
        for (seg in segments) {
            buf.putLong(seg.startFrame)
            buf.putLong(seg.endFrame)
            buf.putShort(seg.chordId.coerceIn(0, ChordSymbol.NO_CHORD_ID).toShort())
        }
        return buf.array()
    }

    fun decode(bytes: ByteArray): List<ChordSegment> {
        if (bytes.size < HEADER_BYTES) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.get() != VERSION) return emptyList()
        val count = buf.int
        val payloadBytes = bytes.size - HEADER_BYTES
        if (count <= 0 || payloadBytes % RECORD_BYTES != 0 || payloadBytes / RECORD_BYTES != count) {
            return emptyList()
        }
        return List(count) {
            val start = buf.long
            val end = buf.long
            val id = buf.short.toInt() and 0xFFFF
            ChordSegment(start, end, id)
        }
    }
}

@Dao
interface SongChordsDao {
    @Query("SELECT * FROM song_chords WHERE songId = :songId")
    fun observe(songId: Long): Flow<SongChords?>

    @Query("SELECT * FROM song_chords WHERE songId = :songId")
    suspend fun get(songId: Long): SongChords?

    @Query(
        """
        INSERT OR IGNORE INTO song_chords (songId, segmentsBlob, keyTonic, keyIsMinor, analyzedModel, capo)
        SELECT id, :segmentsBlob, :keyTonic, :keyIsMinor, :analyzedModel, 0 FROM songs WHERE id = :songId
        """,
    )
    suspend fun insertIfAbsent(
        songId: Long,
        segmentsBlob: ByteArray,
        keyTonic: Int?,
        keyIsMinor: Boolean,
        analyzedModel: String,
    )

    @Query(
        """
        UPDATE song_chords
        SET segmentsBlob = :segmentsBlob, keyTonic = :keyTonic, keyIsMinor = :keyIsMinor, analyzedModel = :analyzedModel
        WHERE songId = :songId
        """,
    )
    suspend fun updateAnalysis(
        songId: Long,
        segmentsBlob: ByteArray,
        keyTonic: Int?,
        keyIsMinor: Boolean,
        analyzedModel: String,
    )

    @Query("UPDATE song_chords SET capo = :capo WHERE songId = :songId")
    suspend fun setCapo(songId: Long, capo: Int)
}
