package com.bandmr.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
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
 * 포맷: `[version: 1B = 1|2][count: 4B Int][count × (startFrame: 8B, endFrame: 8B, chordId: 2B)]`
 * - v1: 170종 BTC ID(`0..169`)만 저장
 * - v2: 슬래시 베이스 비트가 포함된 인코딩 ID([ChordSymbol.encodeId])까지 저장
 */
object ChordSegmentsCodec {
    private const val VERSION_V1: Byte = 1
    private const val VERSION_V2: Byte = 2
    private const val HEADER_BYTES = 1 + Int.SIZE_BYTES
    private const val RECORD_BYTES = Long.SIZE_BYTES * 2 + Short.SIZE_BYTES
    /** 44.1 kHz 스테레오 PCM16 WAV(32비트 RIFF 크기 한계 ≈ 6.7시간)를 감안한 세그먼트 최대 프레임(8시간). */
    internal const val MAX_SEGMENT_FRAMES = 8L * 3600L * PIPELINE_SAMPLE_RATE

    fun encode(segments: List<ChordSegment>): ByteArray {
        val hasSlash = segments.any { it.chordId >= ChordSymbol.NUM_CLASSES }
        val version = if (hasSlash) VERSION_V2 else VERSION_V1
        val buf = ByteBuffer.allocate(HEADER_BYTES + segments.size * RECORD_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.put(version)
        buf.putInt(segments.size)
        for (seg in segments) {
            buf.putLong(seg.startFrame)
            buf.putLong(seg.endFrame)
            val safeId = if (ChordSymbol.isValidEncodedId(seg.chordId)) {
                seg.chordId
            } else {
                ChordSymbol.NO_CHORD_ID
            }
            buf.putShort(safeId.toShort())
        }
        return buf.array()
    }

    fun decode(bytes: ByteArray): List<ChordSegment> {
        if (bytes.size < HEADER_BYTES) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.get()
        if (version != VERSION_V1 && version != VERSION_V2) return emptyList()
        val count = buf.int
        val payloadBytes = bytes.size - HEADER_BYTES
        if (count <= 0 || payloadBytes % RECORD_BYTES != 0 || payloadBytes / RECORD_BYTES != count) {
            return emptyList()
        }
        val out = ArrayList<ChordSegment>(count)
        var prevEnd = 0L
        for (i in 0 until count) {
            val start = buf.long
            val end = buf.long
            val id = buf.short.toInt() and 0xFFFF
            val validId = if (version == VERSION_V1) {
                id < ChordSymbol.NUM_CLASSES
            } else {
                ChordSymbol.isValidEncodedId(id)
            }
            if (start < prevEnd || end <= start || end > MAX_SEGMENT_FRAMES || !validId) {
                return emptyList()
            }
            out.add(ChordSegment(start, end, id))
            prevEnd = end
        }
        return out
    }
}

@Dao
interface SongChordsDao {
    @Query("SELECT * FROM song_chords WHERE songId = :songId")
    fun observe(songId: Long): Flow<SongChords?>

    @Query(
        """
        INSERT INTO song_chords (songId, segmentsBlob, keyTonic, keyIsMinor, analyzedModel, capo)
        SELECT id, :segmentsBlob, :keyTonic, :keyIsMinor, :analyzedModel, 0 FROM songs WHERE id = :songId
        ON CONFLICT(songId) DO UPDATE SET
            segmentsBlob = excluded.segmentsBlob,
            keyTonic = excluded.keyTonic,
            keyIsMinor = excluded.keyIsMinor,
            analyzedModel = excluded.analyzedModel
        """,
    )
    suspend fun upsertAnalysis(
        songId: Long,
        segmentsBlob: ByteArray,
        keyTonic: Int?,
        keyIsMinor: Boolean,
        analyzedModel: String,
    )

    @Query("UPDATE song_chords SET capo = :capo WHERE songId = :songId")
    suspend fun setCapo(songId: Long, capo: Int)
}
