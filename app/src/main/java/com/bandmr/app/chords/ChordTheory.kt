package com.bandmr.app.chords

/**
 * BTC-ISMIR19 170종 어휘와 동일한 코드 품질 정의.
 * 순서는 BTC 체크포인트의 `quality_list` 인덱스(0..13)와 정확히 일치해야 한다.
 */
enum class ChordQuality(
    val btcIndex: Int,
    val displaySuffix: String,
    val intervals: IntArray,
    val isMinorLike: Boolean,
) {
    MIN(0, "m", intArrayOf(0, 3, 7), true),
    MAJ(1, "", intArrayOf(0, 4, 7), false),
    DIM(2, "dim", intArrayOf(0, 3, 6), true),
    AUG(3, "aug", intArrayOf(0, 4, 8), false),
    MIN6(4, "m6", intArrayOf(0, 3, 7, 9), true),
    MAJ6(5, "6", intArrayOf(0, 4, 7, 9), false),
    MIN7(6, "m7", intArrayOf(0, 3, 7, 10), true),
    MINMAJ7(7, "mMaj7", intArrayOf(0, 3, 7, 11), true),
    MAJ7(8, "maj7", intArrayOf(0, 4, 7, 11), false),
    DOM7(9, "7", intArrayOf(0, 4, 7, 10), false),
    DIM7(10, "dim7", intArrayOf(0, 3, 6, 9), true),
    HDIM7(11, "m7♭5", intArrayOf(0, 3, 6, 10), true),
    SUS2(12, "sus2", intArrayOf(0, 2, 7), false),
    SUS4(13, "sus4", intArrayOf(0, 5, 7), false);

    companion object {
        private val byIndex = entries.associateBy { it.btcIndex }
        fun fromBtcIndex(index: Int): ChordQuality? = byIndex[index]
    }
}

/** 12반음 음이름·이명동음 표기 유틸리티. */
object PitchNames {
    private val SHARP = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
    private val FLAT = arrayOf("C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B")

    fun normalize(pc: Int): Int = Math.floorMod(pc, 12)

    fun name(pc: Int, preferFlats: Boolean): String {
        val n = normalize(pc)
        return if (preferFlats) FLAT[n] else SHARP[n]
    }
}

/**
 * 곡의 조성(Key).
 * 이명동음 표기(♯/♭)는 조성의 조표 규칙을 따른다.
 * - 장조 ♭ 계열: F(5), B♭(10), E♭(3), A♭(8), D♭(1)
 * - 단조 ♭ 계열: Dm(2), Gm(7), Cm(0), Fm(5), B♭m(10), E♭m(3)
 */
data class MusicalKey(
    val tonic: Int,
    val isMinor: Boolean,
) {
    init {
        require(tonic in 0..11) { "tonic must be 0..11: $tonic" }
    }

    val preferFlats: Boolean
        get() = if (isMinor) {
            tonic in FLAT_MINOR_TONICS
        } else {
            tonic in FLAT_MAJOR_TONICS
        }

    fun transpose(semitones: Int): MusicalKey =
        MusicalKey(PitchNames.normalize(tonic + semitones), isMinor)

    fun label(): String {
        val root = PitchNames.name(tonic, preferFlats)
        return if (isMinor) "$root minor" else "$root Major"
    }

    /** 플레이어 키 조절(반음)을 반영한 표시 문자열 (예: `G Major → F Major (-2)`). */
    fun displayWithTranspose(semitones: Int): String {
        if (semitones == 0) return label()
        val shifted = transpose(semitones)
        val sign = if (semitones > 0) "+$semitones" else "$semitones"
        return "${label()} → ${shifted.label()} ($sign)"
    }

    companion object {
        private val FLAT_MAJOR_TONICS = setOf(5, 10, 3, 8, 1) // F, Bb, Eb, Ab, Db
        private val FLAT_MINOR_TONICS = setOf(2, 7, 0, 5, 10, 3) // Dm, Gm, Cm, Fm, Bbm, Ebm
    }
}

/**
 * 파싱된 단일 코드 기호.
 * - [bass]가 null이면 기본 위치(루트 베이스), `0..11`(루트와 다름)이면 슬래시 코드(예: `G/B`, `D/F♯`).
 * - `chordId == NO_CHORD_ID(169)` 또는 `UNKNOWN_CHORD_ID(168)`는 null [ChordSymbol]로 다룬다.
 */
data class ChordSymbol(
    val root: Int,
    val quality: ChordQuality,
    val bass: Int? = null,
) {
    init {
        require(root in 0..11) { "root must be 0..11: $root" }
        require(bass == null || (bass in 0..11 && bass != root)) {
            "bass must be null or 0..11 != root: root=$root, bass=$bass"
        }
    }

    /** 슬래시 베이스를 제외한 170종 BTC 기본 ID (`0..167`). */
    val btcId: Int get() = root * QUALITY_COUNT + quality.btcIndex

    /** 슬래시 베이스까지 패킹한 고유 ID (`bass == null`이면 [btcId]와 동일). */
    val id: Int get() = encodeId(root, quality, bass)

    fun withoutBass(): ChordSymbol = if (bass == null) this else ChordSymbol(root, quality)

    fun transpose(semitones: Int): ChordSymbol = ChordSymbol(
        root = PitchNames.normalize(root + semitones),
        quality = quality,
        bass = bass?.let { PitchNames.normalize(it + semitones) },
    )

    /** 기타 카포 프렛 적용 시 실제로 잡는 코드 모양(예: `E♭/G` + Capo 1 → `D/F♯` 모양). */
    fun capoShape(capo: Int): ChordSymbol = transpose(-capo)

    fun format(preferFlats: Boolean): String {
        val base = PitchNames.name(root, preferFlats) + quality.displaySuffix
        return if (bass != null) "$base/${PitchNames.name(bass, preferFlats)}" else base
    }

    companion object {
        const val QUALITY_COUNT = 14
        const val VALID_CHORD_COUNT = 12 * QUALITY_COUNT // 168
        const val UNKNOWN_CHORD_ID = 168
        const val NO_CHORD_ID = 169
        const val NUM_CLASSES = 170
        private const val BASS_SHIFT = 8
        private const val BASE_MASK = 0xFF

        /**
         * `(root, quality, bass)`를 16비트 부호 없는 정수 범위로 패킹한다.
         * - 하위 8비트: BTC 기본 ID (`0..167`)
         * - 상위 4비트(bit 8..11): `0`이면 루트 베이스, `1..12`이면 슬래시 베이스 `(bass + 1)`
         */
        fun encodeId(root: Int, quality: ChordQuality, bass: Int? = null): Int {
            val baseId = root * QUALITY_COUNT + quality.btcIndex
            return if (bass == null || bass == root) {
                baseId
            } else {
                ((bass + 1) shl BASS_SHIFT) or baseId
            }
        }

        fun encodeId(baseId: Int, bass: Int?): Int {
            if (baseId !in 0 until VALID_CHORD_COUNT || bass == null) return baseId
            val root = baseId / QUALITY_COUNT
            return if (bass !in 0..11 || bass == root) baseId else ((bass + 1) shl BASS_SHIFT) or baseId
        }

        fun fromBtcId(id: Int): ChordSymbol? {
            val baseId = id and BASE_MASK
            val bassCode = id ushr BASS_SHIFT
            if (baseId !in 0 until VALID_CHORD_COUNT || bassCode !in 0..12) return null
            val root = baseId / QUALITY_COUNT
            val quality = ChordQuality.fromBtcIndex(baseId % QUALITY_COUNT) ?: return null
            val bass = if (bassCode == 0) null else (bassCode - 1)
            if (bass == root) return null
            return ChordSymbol(root, quality, bass)
        }

        fun isValidEncodedId(id: Int): Boolean {
            if (id == NO_CHORD_ID || id == UNKNOWN_CHORD_ID) return true
            return fromBtcId(id) != null
        }
    }
}

/** 44.1 kHz 원곡 프레임 좌표계의 단일 코드 구간. */
data class ChordSegment(
    val startFrame: Long,
    val endFrame: Long,
    val chordId: Int,
) {
    val durationFrames: Long get() = (endFrame - startFrame).coerceAtLeast(0L)
    val symbol: ChordSymbol? get() = ChordSymbol.fromBtcId(chordId)
}
